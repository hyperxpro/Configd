package io.configd.client.edge.session;

import io.configd.client.Carrier;
import io.configd.client.ConfigdException;
import io.configd.client.ErrorClassifier;
import io.configd.client.HostileServerLimits;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.InMemoryEpochStore;
import io.configd.client.Reaction;
import io.configd.client.edge.ConfigChange;
import io.configd.client.edge.WatchEvent;
import io.configd.client.edge.WatchTarget;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.ErrorCode;
import io.configd.distribution.wire.WatchCursor;
import io.configd.store.HamtMap;
import io.configd.store.VersionedValue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A full_chain_verify watch replaces every shard the application holds whenever it re-hydrates: after a reshard,
 * the shards of the old topology the new one drops get an empty base, and a shard that holds no data gets its empty
 * base from the first verifying proof of that (a delta from version 0, or a signed progress statement at 0), but
 * never when its floor says the watch held it further. Played on the manual-executor harness.
 */
@Timeout(60)
class FullChainWatchReshardTest {

    /**
     * W8-4d "Topology changes" ("drops the old epoch's cursor, floors and covered set, takes the signed set as its new
     * covered set, and owes every shard of it a base"), W5-10a: epoch 1 covers {0, 1}; the application holds /w/g0 and
     * /w/g1. The deployment is resharded to epoch 2 covering {0} only, where /w/g1 no longer exists. The watch follows
     * the signed coverage and re-hydrates shard 0, but nothing ever replaces what the application holds from shard 1
     * of epoch 1, so the deleted /w/g1 stays in the application.
     */
    @Test
    void aShardTheNewEpochDropsLeavesNoStaleKeyInTheApplication() throws Exception {
        assertNoStaleKeyAfterReshard(false);
    }

    /**
     * The same, where epoch 2 still has a shard 1 but it is empty (served TAIL, never written yet): a full_chain_verify
     * watch delivers a shard's empty base only with its first delta from 0 (W5-10a), so until shard 1 of epoch 2 is
     * first written - possibly never - the application keeps /w/g1, although a verified signed progress statement at
     * latestSeq 0 already proves the shard empty.
     */
    @Test
    void anEmptyShardOfTheNewEpochReplacesWhatTheApplicationHeldThere() throws Exception {
        assertNoStaleKeyAfterReshard(true);
    }

    private void assertNoStaleKeyAfterReshard(boolean newEpochKeepsAnEmptyShardOne) throws Exception {
        KeyPair key = FcvHarness.ed25519();
        FcvHistory e1 = new FcvHistory(key);
        FcvHistory e2 = new FcvHistory(key, 2L);
        FcvHarness h = new FcvHarness(key, "w", new InMemoryCursorStore(), new InMemoryEpochStore(),
                HostileServerLimits.defaults(), WatchTarget.prefix(FcvHistory.PREFIX)
                .with(WatchTarget.Flag.FULL_CHAIN_VERIFY), null, Long.MAX_VALUE);
        FcvHarness.FakeLink l1 = new FcvHarness.FakeLink("epoch-1");
        h.post(new FullChainWatch.ReaderStarting(l1));
        h.post(new FullChainWatch.ConnectionUp(l1));
        long w1 = l1.watchId();
        h.post(new FullChainWatch.Frame(l1, FcvHarness.created(w1, EdgeFrame.Mode.TAIL, 0, 1)));
        h.post(new FullChainWatch.Frame(l1, e1.coverage(w1, 0, 1)));
        h.post(new FullChainWatch.Frame(l1, FcvHistory.notifyOf(e1.delta(0, 1))));
        h.post(new FullChainWatch.Frame(l1, FcvHistory.notifyOf(e1.delta(1, 1))));
        assertEquals(Map.of(FcvHistory.keyOf(0), "g0s1", FcvHistory.keyOf(1), "g1s1"), apply(h.events));

        // The resharded node refuses the epoch-1 cursor, naming epoch 2 (W5-9).
        Reaction r = ErrorClassifier.classify(ErrorCode.STALE_TOPOLOGY, Carrier.WATCH_CANCELED, "stale", 2L);
        ConfigdException stale = ((Reaction.PerWatch) r).exception();
        h.post(new FullChainWatch.PerWatchEnded(l1, stale));
        h.post(new FullChainWatch.ConnectionDown(l1, stale));
        h.post(new FullChainWatch.BackoffStarted());
        h.post(new FullChainWatch.BackoffExpired());

        FcvHarness.FakeLink l2 = new FcvHarness.FakeLink("epoch-2");
        h.post(new FullChainWatch.ReaderStarting(l2));
        h.post(new FullChainWatch.ConnectionUp(l2));
        EdgeFrame.WatchCreate create = l2.lastCreate();
        assertEquals(2L, create.cursor().topologyEpoch());
        assertTrue(create.cursor().isFromNow() && create.withInitialSnapshot());
        long w2 = create.watchId();
        int[] gids = newEpochKeepsAnEmptyShardOne ? new int[]{0, 1} : new int[]{0};
        List<EdgeFrame.ShardMode> modes = newEpochKeepsAnEmptyShardOne
                ? List.of(new EdgeFrame.ShardMode(0, 5, EdgeFrame.Mode.SNAPSHOT_FIRST),
                new EdgeFrame.ShardMode(1, 0, EdgeFrame.Mode.TAIL))
                : List.of(new EdgeFrame.ShardMode(0, 5, EdgeFrame.Mode.SNAPSHOT_FIRST));
        h.post(new FullChainWatch.Frame(l2, new EdgeFrame.WatchCreated(w2, modes)));
        h.post(new FullChainWatch.Frame(l2, e2.coverage(w2, gids)));
        HamtMap<String, VersionedValue> shard0 = HamtMap.<String, VersionedValue>empty()
                .put(FcvHistory.keyOf(0), new VersionedValue("g0s1".getBytes(StandardCharsets.UTF_8), 5, 0L));
        for (EdgeFrame f : e2.attestedBase(w2, 0, 5, 5, shard0, 64)) {
            h.post(new FullChainWatch.Frame(l2, f));
        }
        for (int g : gids) {
            h.post(new FullChainWatch.Frame(l2, e2.progress(w2, g, g == 0 ? 5 : 0, FcvHarness.T0 + 1)));
        }
        assertFalse(h.watch.isEnded(), "an honest reshard ended the watch: " + h.errors);
        assertEquals(2L, h.watch.topologyEpoch(), "the watch moved to the signed epoch");
        Map<String, String> app = apply(h.events);
        assertEquals(Map.of(FcvHistory.keyOf(0), "g0s1"), app, "the application, applying every event as WatchEvent "
                + "documents, still holds " + app + " after re-hydrating at epoch 2: /w/g1 no longer exists, but no "
                + "base ever replaces shard 1 of epoch 1" + (newEpochKeepsAnEmptyShardOne
                ? " (shard 1 of epoch 2 is empty and signed at latestSeq 0, but owes its base until a first delta)"
                : " (epoch 2 has no shard 1)") + ". Events: " + h.events);
    }

    /**
     * The dropped shard's empty base reaches the application before any position of the new epoch is persisted: with
     * a subscriber that has taken nothing yet, the store still holds the epoch-1 cursor, so a restart re-hydrates
     * from epoch 1 and is told again.
     */
    @Test
    void aDroppedShardIsReplacedBeforeAnyPositionOfTheNewEpochIsPersisted() throws Exception {
        KeyPair key = FcvHarness.ed25519();
        FcvHistory e1 = new FcvHistory(key);
        FcvHistory e2 = new FcvHistory(key, 2L);
        InMemoryCursorStore store = new InMemoryCursorStore();
        FcvHarness h = new FcvHarness(key, "w", store, new InMemoryEpochStore(), HostileServerLimits.defaults(),
                WatchTarget.prefix(FcvHistory.PREFIX).with(WatchTarget.Flag.FULL_CHAIN_VERIFY), null, 0L);
        FcvHarness.FakeLink l1 = new FcvHarness.FakeLink("epoch-1");
        h.post(new FullChainWatch.ReaderStarting(l1));
        h.post(new FullChainWatch.ConnectionUp(l1));
        h.post(new FullChainWatch.Frame(l1, FcvHarness.created(l1.watchId(), EdgeFrame.Mode.TAIL, 0, 1)));
        h.post(new FullChainWatch.Frame(l1, e1.coverage(l1.watchId(), 0, 1)));
        h.post(new FullChainWatch.Frame(l1, FcvHistory.notifyOf(e1.delta(0, 1))));
        h.post(new FullChainWatch.Frame(l1, FcvHistory.notifyOf(e1.delta(1, 1))));
        h.subscription.request(2);
        h.pump();
        assertEquals(new WatchCursor(1L, List.of(new WatchCursor.Component(0, 1), new WatchCursor.Component(1, 1))),
                store.load("w").orElseThrow());

        ConfigdException stale = ((Reaction.PerWatch) ErrorClassifier.classify(ErrorCode.STALE_TOPOLOGY,
                Carrier.WATCH_CANCELED, "stale", 2L)).exception();
        h.post(new FullChainWatch.PerWatchEnded(l1, stale));
        h.post(new FullChainWatch.ConnectionDown(l1, stale));
        h.post(new FullChainWatch.BackoffExpired());
        FcvHarness.FakeLink l2 = new FcvHarness.FakeLink("epoch-2");
        h.post(new FullChainWatch.ReaderStarting(l2));
        h.post(new FullChainWatch.ConnectionUp(l2));
        long w2 = l2.watchId();
        h.post(new FullChainWatch.Frame(l2, FcvHarness.created(w2, EdgeFrame.Mode.SNAPSHOT_FIRST, 0)));
        h.post(new FullChainWatch.Frame(l2, e2.coverage(w2, 0)));
        assertEquals(2L, h.watch.topologyEpoch());
        assertEquals(1L, store.load("w").orElseThrow().topologyEpoch(), "the application has not taken the "
                + "empty base of shard 1 yet, so no epoch-2 position is persisted");

        h.subscription.request(1);
        h.pump();
        assertEquals("WatchEvent[gid=1, s=0, base, topologyEpoch=2, changes=0]", h.events.get(2).toString(),
                "the empty base of a shard the new epoch drops is at the new epoch, so an application that ignores "
                + "a base below what it holds still applies it");
        assertEquals(2L, store.load("w").orElseThrow().topologyEpoch(), "and once it has, the epoch-2 one is");
        assertEquals(List.of(new WatchCursor.Component(0, 0)), store.load("w").orElseThrow().components(),
                "shard 0 owes its base and is persisted at 0, which a resume re-hydrates (W3-4a)");
    }

    /**
     * W5-10a for the application's own initial-state request: a shard that holds no data is served TAIL with no
     * snapshot, and a signed progress statement at latestSeq 0 for this connection's nonce proves it empty, so the
     * application gets its empty base and the watch streams.
     */
    @Test
    void anEmptyShardOfAnInitialStateRequestGetsItsEmptyBaseFromSignedProgress() throws Exception {
        KeyPair key = FcvHarness.ed25519();
        FcvHistory e1 = new FcvHistory(key);
        FcvHarness h = initialStateWatch(key);
        FcvHarness.FakeLink l1 = openInitialState(h, e1);
        h.post(new FullChainWatch.Frame(l1, e1.progress(l1.watchId(), 1, 0, FcvHarness.T0 + 1)));
        assertEquals(FullChainWatch.Phase.S3_STREAMING, h.phase());
        assertEquals(List.of("WatchEvent[gid=0, s=4, base, changes=1]", "WatchEvent[gid=1, s=0, base, changes=0]"),
                h.events.stream().map(WatchEvent::toString).toList());
        assertEquals(Map.of(FcvHistory.keyOf(0), "g0s3"), apply(h.events));
    }

    /** The same proof from the shard's first verified delta, which starts at version 0. */
    @Test
    void anEmptyShardOfAnInitialStateRequestGetsItsEmptyBaseFromItsFirstDelta() throws Exception {
        KeyPair key = FcvHarness.ed25519();
        FcvHistory e1 = new FcvHistory(key);
        FcvHarness h = initialStateWatch(key);
        FcvHarness.FakeLink l1 = openInitialState(h, e1);
        h.post(new FullChainWatch.Frame(l1, FcvHistory.notifyOf(e1.delta(1, 1))));
        assertEquals(FullChainWatch.Phase.S3_STREAMING, h.phase());
        assertEquals(List.of("WatchEvent[gid=0, s=4, base, changes=1]", "WatchEvent[gid=1, s=0, base, changes=0]",
                "WatchEvent[gid=1, s=1, changes=1]"), h.events.stream().map(WatchEvent::toString).toList());
    }

    /**
     * A shard whose floor is above 0 (the watch held it at 5 before a re-bootstrap) is never emptied by a signed
     * statement at 0: that serving node is behind the watch, and the base stays owed.
     */
    @Test
    void aSignedProgressAtZeroNeverEmptiesAShardTheWatchHeldFurther() throws Exception {
        KeyPair key = FcvHarness.ed25519();
        FcvHistory e1 = new FcvHistory(key);
        FcvHarness h = new FcvHarness(key, "w", new InMemoryCursorStore(), new InMemoryEpochStore(),
                HostileServerLimits.defaults(), WatchTarget.prefix(FcvHistory.PREFIX)
                .with(WatchTarget.Flag.FULL_CHAIN_VERIFY), null, Long.MAX_VALUE);
        FcvHarness.FakeLink l1 = new FcvHarness.FakeLink("l1");
        h.post(new FullChainWatch.ReaderStarting(l1));
        h.post(new FullChainWatch.ConnectionUp(l1));
        h.post(new FullChainWatch.Frame(l1, FcvHarness.created(l1.watchId(), EdgeFrame.Mode.TAIL, 0)));
        h.post(new FullChainWatch.Frame(l1, e1.coverage(l1.watchId(), 0)));
        for (long s = 1; s <= 5; s++) {
            h.post(new FullChainWatch.Frame(l1, FcvHistory.notifyOf(e1.delta(0, s))));
        }
        ConfigdException gap = new io.configd.client.GapUnrecoverableException("gap", ErrorCode.GAP_UNRECOVERABLE, "");
        h.post(new FullChainWatch.PerWatchEnded(l1, gap));
        h.post(new FullChainWatch.ConnectionDown(l1, gap));
        h.post(new FullChainWatch.BackoffExpired());
        FcvHarness.FakeLink l2 = new FcvHarness.FakeLink("l2");
        h.post(new FullChainWatch.ReaderStarting(l2));
        h.post(new FullChainWatch.ConnectionUp(l2));
        h.post(new FullChainWatch.Frame(l2, FcvHarness.created(l2.watchId(), EdgeFrame.Mode.TAIL, 0)));
        h.post(new FullChainWatch.Frame(l2, e1.coverage(l2.watchId(), 0)));
        int before = h.events.size();
        h.post(new FullChainWatch.Frame(l2, e1.progress(l2.watchId(), 0, 0, FcvHarness.T0 + 1)));
        assertEquals(FullChainWatch.Phase.S2_AWAIT_BASE, h.phase(), "the base is still owed");
        assertEquals(before, h.events.size(), "nothing replaces what the application holds of shard 0");
        assertTrue(h.watch.floorPending());
        assertEquals(5L, h.watch.cursorVector().components().get(0).s(), "Watch.cursor() keeps the floor");
    }

    private static FcvHarness initialStateWatch(KeyPair key) {
        return new FcvHarness(key, null, new InMemoryCursorStore(), new InMemoryEpochStore(),
                HostileServerLimits.defaults(), WatchTarget.prefix(FcvHistory.PREFIX)
                .with(WatchTarget.Flag.FULL_CHAIN_VERIFY).with(WatchTarget.Flag.WITH_INITIAL_SNAPSHOT), null,
                Long.MAX_VALUE);
    }

    /** A fresh initial-state watch: shard 0 holds data (base at 4), shard 1 none (TAIL); both owe their base. */
    private static FcvHarness.FakeLink openInitialState(FcvHarness h, FcvHistory e1) throws Exception {
        FcvHarness.FakeLink l1 = new FcvHarness.FakeLink("l1");
        h.post(new FullChainWatch.ReaderStarting(l1));
        h.post(new FullChainWatch.ConnectionUp(l1));
        long w = l1.watchId();
        assertTrue(l1.lastCreate().withInitialSnapshot());
        h.post(new FullChainWatch.Frame(l1, new EdgeFrame.WatchCreated(w, List.of(
                new EdgeFrame.ShardMode(0, 4, EdgeFrame.Mode.SNAPSHOT_FIRST),
                new EdgeFrame.ShardMode(1, 0, EdgeFrame.Mode.TAIL)))));
        h.post(new FullChainWatch.Frame(l1, e1.coverage(w, 0, 1)));
        assertEquals(FullChainWatch.Phase.S2_AWAIT_BASE, h.phase(), "every shard of an initial-state request owes "
                + "its base, the empty one included");
        HamtMap<String, VersionedValue> shard0 = HamtMap.<String, VersionedValue>empty()
                .put(FcvHistory.keyOf(0), new VersionedValue("g0s3".getBytes(StandardCharsets.UTF_8), 4, 0L));
        for (EdgeFrame f : e1.attestedBase(w, 0, 4, 4, shard0, 64)) {
            h.post(new FullChainWatch.Frame(l1, f));
        }
        assertEquals(FullChainWatch.Phase.S2_AWAIT_BASE, h.phase(), "shard 1 still owes its empty base");
        return l1;
    }

    /** The documented rule: per gid, a BASE replaces what the application holds from that gid. */
    static Map<String, String> apply(List<WatchEvent> events) {
        Map<Integer, Map<String, String>> byShard = new TreeMap<>();
        for (WatchEvent e : events) {
            Map<String, String> st = byShard.computeIfAbsent(e.gid(), g -> new TreeMap<>());
            if (e.isBase()) {
                st.clear();
            }
            for (ConfigChange c : e.changes()) {
                if (c.isDelete()) {
                    st.remove(c.key());
                } else {
                    st.put(c.key(), new String(c.value(), StandardCharsets.UTF_8));
                }
            }
        }
        Map<String, String> all = new TreeMap<>();
        byShard.values().forEach(all::putAll);
        return all;
    }
}
