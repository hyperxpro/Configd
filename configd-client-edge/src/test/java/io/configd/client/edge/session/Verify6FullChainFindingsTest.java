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
import io.configd.store.HamtMap;
import io.configd.store.VersionedValue;
import org.junit.jupiter.api.Tag;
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
 * Verification round 6, property 3 (topology epoch change) on full_chain_verify, played on the manual-executor
 * harness by an honest serving node only. Fails on purpose against b3cb9f1.
 */
@Tag("verify6-finding")
@Timeout(60)
class Verify6FullChainFindingsTest {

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
