package io.configd.client.edge;

import io.configd.client.Carrier;
import io.configd.client.ErrorClassifier;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.Reaction;
import io.configd.client.UnavailableException;
import io.configd.client.edge.session.SignedChainVerifier;
import io.configd.client.edge.session.WatchSession;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.ErrorCode;
import io.configd.distribution.wire.WatchCursor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A trusted-edge watch that asks for its bases again: it never moves the application back onto a lagging serving
 * node (W3-6 / W6-5), it delivers the empty base of a shard that holds no data whenever it asked for the bases, and
 * after a reshard it replaces every shard of the old topology, including the ones the new topology does not have
 * (W5-10a). Each case is an exact honest sequence replayed on the test thread over real connections
 * ({@link Loopback}); the application model applies every event as {@link WatchEvent} documents it.
 */
@Timeout(60)
class TrustedWatchRehydrationTest {

    /**
     * W3-6 / W6-5 ("a driver MUST NOT regress any component"), W3-4a: a two-shard prefix watch whose shard 1 has never
     * been written holds shard 0 at 10. The connection resets; because shard 1 is at position 0, the reconnect asks
     * for every shard's base (W3-4a). It lands on a second endpoint, an honest replica that lags at 7 (replication
     * lag, W5-7's "lagging replica"). Its base of shard 0 is at 7, below the position the watch held, so it is never
     * handed to the application, and Watch.cursor() stays at 10.
     */
    @Test
    void aReBootstrapOntoALaggingReplicaNeverRollsTheApplicationBack() throws Exception {
        try (Loopback loop = new Loopback()) {
            WatchSession ws = new WatchSession(WatchTarget.prefix("/w/"), SignedChainVerifier.trustUnverified(),
                    Loopback.LIMITS, new InMemoryCursorStore(), "w", Optional.empty());
            List<WatchEvent> got = collect(ws);
            Loopback.Link a = connect(loop, ws);
            long wid = a.next(EdgeFrame.WatchCreate.class).watchId();
            ws.onFrame(a.conn, new EdgeFrame.WatchCreated(wid, List.of(
                    new EdgeFrame.ShardMode(0, 7, EdgeFrame.Mode.TAIL), new EdgeFrame.ShardMode(1, 0, EdgeFrame.Mode.TAIL))));
            for (long s = 8; s <= 10; s++) {
                ws.onFrame(a.conn, event(wid, 0, s, "/w/a", "v" + s));
            }
            assertEquals(10L, component(ws.cursorVector(), 0));
            a.conn.fail(new UnavailableException("edge connection closed by server"));

            Loopback.Link b = connect(loop, ws); // the next endpoint: a replica 3 commits behind
            EdgeFrame.WatchCreate create = b.next(EdgeFrame.WatchCreate.class);
            assertTrue(create.withInitialSnapshot(), "shard 1 is at 0, so the reconnect asks for the bases (W3-4a)");
            ws.onFrame(b.conn, new EdgeFrame.WatchCreated(create.watchId(), List.of(
                    new EdgeFrame.ShardMode(0, 7, EdgeFrame.Mode.SNAPSHOT_FIRST),
                    new EdgeFrame.ShardMode(1, 0, EdgeFrame.Mode.TAIL))));
            for (EdgeFrame f : StreamFixtures.watchSnapshotFrames(create.watchId(), 0, 7, Map.of("/w/a", "v7"), 64)) {
                ws.onFrame(b.conn, f);
            }
            List<String> applied = new ArrayList<>();
            Map<String, String> app = new TreeMap<>();
            for (WatchEvent e : got) {
                if (e.isBase() && e.gid() == 0) {
                    app.clear();
                }
                for (ConfigChange c : e.changes()) {
                    app.put(c.key(), new String(c.value(), StandardCharsets.UTF_8));
                }
                applied.add(e + "=" + app);
            }
            assertEquals("v10", app.get("/w/a"), "after holding /w/a=v10 at S=10 the application was handed an "
                    + "older base and now holds " + app + " (W3-6 / W6-5: never regress a component). Events: "
                    + applied);
            assertTrue(component(ws.cursorVector(), 0) >= 10L, "Watch.cursor() regressed from 10 to "
                    + ws.cursorVector());
        }
    }

    /**
     * The refusal is a reconnect, never a terminal: the lagging connection is failed retryably, the next one asks
     * for the bases again with the floor kept, and a caught-up endpoint's base lands.
     */
    @Test
    void aRefusedLaggingBaseReconnectsUntilACaughtUpEndpointServesTheWatch() throws Exception {
        try (Loopback loop = new Loopback()) {
            WatchSession ws = new WatchSession(WatchTarget.prefix("/w/"), SignedChainVerifier.trustUnverified(),
                    Loopback.LIMITS, new InMemoryCursorStore(), "w", Optional.empty());
            List<WatchEvent> got = collect(ws);
            Loopback.Link a = connect(loop, ws);
            long wid = a.next(EdgeFrame.WatchCreate.class).watchId();
            ws.onFrame(a.conn, new EdgeFrame.WatchCreated(wid, List.of(new EdgeFrame.ShardMode(0, 9,
                    EdgeFrame.Mode.TAIL))));
            ws.onFrame(a.conn, event(wid, 0, 10, "/w/a", "v10"));
            ws.onTerminal(null, new io.configd.client.GapUnrecoverableException("gap", ErrorCode.GAP_UNRECOVERABLE,
                    "gap"));
            a.conn.fail(new UnavailableException("gap"));

            Loopback.Link b = connect(loop, ws);
            EdgeFrame.WatchCreate c1 = b.next(EdgeFrame.WatchCreate.class);
            assertTrue(c1.withInitialSnapshot());
            ws.onFrame(b.conn, new EdgeFrame.WatchCreated(c1.watchId(), List.of(new EdgeFrame.ShardMode(0, 8,
                    EdgeFrame.Mode.SNAPSHOT_FIRST))));
            for (EdgeFrame f : StreamFixtures.watchSnapshotFrames(c1.watchId(), 0, 8, Map.of("/w/a", "v8"), 64)) {
                ws.onFrame(b.conn, f);
            }
            assertInstanceOf(UnavailableException.class, b.ended, "a lagging endpoint is retried, never terminal");
            assertFalse(ws.watchTerminal().isDone(), "the watch lives on");
            ws.onFrame(b.conn, event(c1.watchId(), 0, 9, "/w/a", "v9")); // still in the dead reader's buffer

            Loopback.Link c = connect(loop, ws);
            EdgeFrame.WatchCreate c2 = c.next(EdgeFrame.WatchCreate.class);
            assertTrue(c2.withInitialSnapshot() && c2.cursor().isFromNow(), "the base is still owed");
            ws.onFrame(c.conn, new EdgeFrame.WatchCreated(c2.watchId(), List.of(new EdgeFrame.ShardMode(0, 11,
                    EdgeFrame.Mode.SNAPSHOT_FIRST))));
            for (EdgeFrame f : StreamFixtures.watchSnapshotFrames(c2.watchId(), 0, 11, Map.of("/w/a", "v11"), 64)) {
                ws.onFrame(c.conn, f);
            }
            assertNull(c.ended);
            assertEquals(Map.of("/w/a", "v11"), applyByShard(got), "events: " + got);
            assertEquals(List.of(10L, 11L), got.stream().map(WatchEvent::s).toList(),
                    "nothing below 10 ever reached the application: " + got);
            assertEquals(11L, component(ws.cursorVector(), 0));
        }
    }

    /**
     * A lagging replica that has not replicated the shard at all serves it TAIL at 0, which on a request for the
     * bases would read as "empty". The watch held the shard at 10, so that is a node behind it, not an empty shard.
     */
    @Test
    void aReplicaThatHasNotReplicatedTheShardNeverEmptiesTheApplication() throws Exception {
        InMemoryCursorStore store = new InMemoryCursorStore();
        store.save("w", new WatchCursor(1L, List.of(new WatchCursor.Component(0, 10), new WatchCursor.Component(1, 0))));
        try (Loopback loop = new Loopback()) {
            // A restart from a persisted cursor whose shard 1 is at 0: the first connection already asks for bases.
            WatchSession ws = new WatchSession(WatchTarget.prefix("/w/"), SignedChainVerifier.trustUnverified(),
                    Loopback.LIMITS, store, "w", Optional.empty());
            List<WatchEvent> got = collect(ws);
            Loopback.Link a = connect(loop, ws);
            EdgeFrame.WatchCreate create = a.next(EdgeFrame.WatchCreate.class);
            assertTrue(create.withInitialSnapshot());
            ws.onFrame(a.conn, new EdgeFrame.WatchCreated(create.watchId(), List.of(
                    new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL), new EdgeFrame.ShardMode(1, 0, EdgeFrame.Mode.TAIL))));
            assertTrue(got.stream().noneMatch(e -> e.gid() == 0), "shard 0 was held at 10; an empty base for it "
                    + "from a replica at 0 would delete what the application holds: " + got);
            assertInstanceOf(UnavailableException.class, a.ended, "the replica is behind: reconnect");
            assertEquals(10L, component(ws.cursorVector(), 0));
            assertEquals(10L, component(store.load("w").orElseThrow(), 0), "the persisted floor is kept");
        }
    }

    /**
     * W5-10a, last sentence: "On a trusted-edge watch a shard that with_initial_snapshot asked a base for is served
     * TAIL only when it holds no data, so the driver delivers an empty base at 0 for it when WATCH_CREATED names it."
     * A watch whose target asks for the existing state gets SNAPSHOT_FIRST for shard 0 and TAIL for empty shard 1,
     * and the application is told shard 1 is empty.
     */
    @Test
    void anEmptyShardOfAnInitialStateRequestGetsItsEmptyBase() throws Exception {
        try (Loopback loop = new Loopback()) {
            WatchSession ws = new WatchSession(WatchTarget.prefix("/w/").with(WatchTarget.Flag.WITH_INITIAL_SNAPSHOT),
                    SignedChainVerifier.trustUnverified(), Loopback.LIMITS, new InMemoryCursorStore(), null,
                    Optional.empty());
            List<WatchEvent> got = collect(ws);
            Loopback.Link a = connect(loop, ws);
            EdgeFrame.WatchCreate create = a.next(EdgeFrame.WatchCreate.class);
            assertTrue(create.withInitialSnapshot());
            ws.onFrame(a.conn, new EdgeFrame.WatchCreated(create.watchId(), List.of(
                    new EdgeFrame.ShardMode(0, 4, EdgeFrame.Mode.SNAPSHOT_FIRST),
                    new EdgeFrame.ShardMode(1, 0, EdgeFrame.Mode.TAIL))));
            for (EdgeFrame f : StreamFixtures.watchSnapshotFrames(create.watchId(), 0, 4, Map.of("/w/a", "v4"), 64)) {
                ws.onFrame(a.conn, f);
            }
            List<Integer> basedShards = got.stream().filter(WatchEvent::isBase).map(WatchEvent::gid).toList();
            assertTrue(basedShards.contains(1), "the application asked for the existing state; shard 1 holds none "
                    + "and was served TAIL, but no empty BASE for it was delivered (W5-10a). BASE events: " + got);
        }
    }

    /**
     * A shard served TAIL at a later position (a drain another watch positioned) has data the watch was not sent:
     * an empty base for it would delete what the application holds, so none is delivered.
     */
    @Test
    void aShardServedTailAtALaterPositionIsNeverTakenForEmpty() throws Exception {
        try (Loopback loop = new Loopback()) {
            WatchSession ws = new WatchSession(WatchTarget.prefix("/w/").with(WatchTarget.Flag.WITH_INITIAL_SNAPSHOT),
                    SignedChainVerifier.trustUnverified(), Loopback.LIMITS, new InMemoryCursorStore(), null,
                    Optional.empty());
            List<WatchEvent> got = collect(ws);
            Loopback.Link a = connect(loop, ws);
            EdgeFrame.WatchCreate create = a.next(EdgeFrame.WatchCreate.class);
            ws.onFrame(a.conn, new EdgeFrame.WatchCreated(create.watchId(), List.of(
                    new EdgeFrame.ShardMode(0, 5, EdgeFrame.Mode.TAIL))));
            assertTrue(got.isEmpty(), "no base can be claimed for a shard at 5 that sent no snapshot: " + got);
        }
    }

    /**
     * W8-4d "Topology changes" / W5-10a / RFC 07 E3-1 (STALE_TOPOLOGY: "drop the cursor entirely and fully
     * re-hydrate"): epoch 1 has shards {0, 1}; the application holds /w/a from shard 0 and /w/b from shard 1. The
     * deployment is resharded to epoch 2 with one shard, 0, which holds /w/a only (/w/b was deleted meanwhile). The
     * driver follows the refusal and re-hydrates at epoch 2, but the application is told only "shard 0 is now {a}":
     * nothing ever replaces shard 1, which no longer exists, so /w/b lives on in the application forever.
     */
    @Test
    void aTopologyChangeThatRemovesAShardLeavesNoStaleKeyInTheApplication() throws Exception {
        try (Loopback loop = new Loopback()) {
            WatchSession ws = new WatchSession(WatchTarget.prefix("/w/"), SignedChainVerifier.trustUnverified(),
                    Loopback.LIMITS, new InMemoryCursorStore(), "w", Optional.empty());
            List<WatchEvent> got = collect(ws);
            Loopback.Link a = connect(loop, ws);
            long wid = a.next(EdgeFrame.WatchCreate.class).watchId();
            ws.onFrame(a.conn, new EdgeFrame.WatchCreated(wid, List.of(
                    new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL), new EdgeFrame.ShardMode(1, 0, EdgeFrame.Mode.TAIL))));
            ws.onFrame(a.conn, event(wid, 0, 1, "/w/a", "a1"));
            ws.onFrame(a.conn, event(wid, 1, 1, "/w/b", "b1"));
            a.conn.fail(new UnavailableException("server restarting"));

            Loopback.Link b = connect(loop, ws); // the resharded deployment at topology epoch 2
            EdgeFrame.WatchCreate stale = b.next(EdgeFrame.WatchCreate.class);
            assertEquals(1L, stale.cursor().topologyEpoch());
            Reaction r = ErrorClassifier.classify(ErrorCode.STALE_TOPOLOGY, Carrier.WATCH_CANCELED, "stale", 2L);
            ws.onPerWatch(b.conn, ((Reaction.PerWatch) r).exception());

            Loopback.Link c = connect(loop, ws);
            EdgeFrame.WatchCreate create = c.next(EdgeFrame.WatchCreate.class);
            assertEquals(2L, create.cursor().topologyEpoch(), "follows the named epoch");
            assertTrue(create.cursor().isFromNow() && create.withInitialSnapshot());
            ws.onFrame(c.conn, new EdgeFrame.WatchCreated(create.watchId(), List.of(
                    new EdgeFrame.ShardMode(0, 3, EdgeFrame.Mode.SNAPSHOT_FIRST))));
            for (EdgeFrame f : StreamFixtures.watchSnapshotFrames(create.watchId(), 0, 3, Map.of("/w/a", "a1"), 64)) {
                ws.onFrame(c.conn, f);
            }
            Map<String, String> app = applyByShard(got);
            assertEquals(Map.of("/w/a", "a1"), app, "after re-hydrating at topology epoch 2 the application, applying "
                    + "every event as WatchEvent documents (a BASE replaces the keys it holds from that gid), still "
                    + "holds " + app + ": /w/b was deleted, but it came from shard 1 of epoch 1, which epoch 2 does not"
                    + " have, so no base ever replaces it. Events: " + got);
        }
    }

    /** The same where epoch 2 keeps a shard 1 that is empty: it is served TAIL at 0, and that is its base. */
    @Test
    void aTopologyChangeThatEmptiesAShardLeavesNoStaleKeyInTheApplication() throws Exception {
        assertNoStaleKeyAfterReshard(true);
    }

    /** As the test above, also for an epoch 2 that keeps an empty shard 1, and checking the cursor it ends at. */
    @Test
    void aTopologyChangeEndsAtTheNewEpochsPositionsOnly() throws Exception {
        assertNoStaleKeyAfterReshard(false);
    }

    private static void assertNoStaleKeyAfterReshard(boolean epochTwoKeepsAnEmptyShardOne) throws Exception {
        try (Loopback loop = new Loopback()) {
            WatchSession ws = new WatchSession(WatchTarget.prefix("/w/"), SignedChainVerifier.trustUnverified(),
                    Loopback.LIMITS, new InMemoryCursorStore(), "w", Optional.empty());
            List<WatchEvent> got = collect(ws);
            Loopback.Link a = connect(loop, ws);
            long wid = a.next(EdgeFrame.WatchCreate.class).watchId();
            ws.onFrame(a.conn, new EdgeFrame.WatchCreated(wid, List.of(
                    new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL), new EdgeFrame.ShardMode(1, 0, EdgeFrame.Mode.TAIL))));
            ws.onFrame(a.conn, event(wid, 0, 1, "/w/a", "a1"));
            ws.onFrame(a.conn, event(wid, 1, 1, "/w/b", "b1"));
            a.conn.fail(new UnavailableException("server restarting"));

            Loopback.Link b = connect(loop, ws); // the resharded deployment at topology epoch 2
            EdgeFrame.WatchCreate stale = b.next(EdgeFrame.WatchCreate.class);
            assertEquals(1L, stale.cursor().topologyEpoch());
            Reaction r = ErrorClassifier.classify(ErrorCode.STALE_TOPOLOGY, Carrier.WATCH_CANCELED, "stale", 2L);
            ws.onPerWatch(b.conn, ((Reaction.PerWatch) r).exception());

            Loopback.Link c = connect(loop, ws);
            EdgeFrame.WatchCreate create = c.next(EdgeFrame.WatchCreate.class);
            assertEquals(2L, create.cursor().topologyEpoch(), "follows the named epoch");
            assertTrue(create.cursor().isFromNow() && create.withInitialSnapshot());
            List<EdgeFrame.ShardMode> modes = epochTwoKeepsAnEmptyShardOne
                    ? List.of(new EdgeFrame.ShardMode(0, 3, EdgeFrame.Mode.SNAPSHOT_FIRST),
                    new EdgeFrame.ShardMode(1, 0, EdgeFrame.Mode.TAIL))
                    : List.of(new EdgeFrame.ShardMode(0, 3, EdgeFrame.Mode.SNAPSHOT_FIRST));
            ws.onFrame(c.conn, new EdgeFrame.WatchCreated(create.watchId(), modes));
            for (EdgeFrame f : StreamFixtures.watchSnapshotFrames(create.watchId(), 0, 3, Map.of("/w/a", "a1"), 64)) {
                ws.onFrame(c.conn, f);
            }
            Map<String, String> app = applyByShard(got);
            assertEquals(Map.of("/w/a", "a1"), app, "after re-hydrating at topology epoch 2 the application, applying "
                    + "every event as WatchEvent documents (a BASE replaces the keys it holds from that gid), still "
                    + "holds " + app + ": /w/b was deleted, but it came from shard 1 of epoch 1 and no base ever "
                    + "replaced it. Events: " + got);
            assertEquals(new WatchCursor(2L, epochTwoKeepsAnEmptyShardOne
                    ? List.of(new WatchCursor.Component(0, 3), new WatchCursor.Component(1, 0))
                    : List.of(new WatchCursor.Component(0, 3))), ws.cursorVector());
        }
    }

    /**
     * The empty base of a dropped shard reaches the application before any position of the new epoch is persisted:
     * a process that restarts in between resumes at epoch 1, is refused again, and is told again.
     */
    @Test
    void aDroppedShardIsReplacedBeforeAnyPositionOfTheNewEpochIsPersisted() throws Exception {
        InMemoryCursorStore store = new InMemoryCursorStore();
        store.save("w", new WatchCursor(1L, List.of(new WatchCursor.Component(0, 4), new WatchCursor.Component(1, 6))));
        try (Loopback loop = new Loopback()) {
            WatchSession ws = new WatchSession(WatchTarget.prefix("/w/"), SignedChainVerifier.trustUnverified(),
                    Loopback.LIMITS, store, "w", Optional.empty());
            List<WatchEvent> got = collect(ws);
            Loopback.Link a = connect(loop, ws);
            assertEquals(1L, a.next(EdgeFrame.WatchCreate.class).cursor().topologyEpoch());
            Reaction r = ErrorClassifier.classify(ErrorCode.STALE_TOPOLOGY, Carrier.WATCH_CANCELED, "stale", 2L);
            ws.onPerWatch(a.conn, ((Reaction.PerWatch) r).exception());

            Loopback.Link b = connect(loop, ws);
            EdgeFrame.WatchCreate create = b.next(EdgeFrame.WatchCreate.class);
            ws.onFrame(b.conn, new EdgeFrame.WatchCreated(create.watchId(), List.of(
                    new EdgeFrame.ShardMode(0, 9, EdgeFrame.Mode.SNAPSHOT_FIRST))));
            assertEquals(List.of("WatchEvent[gid=1, s=0, base, topologyEpoch=2, changes=0]"),
                    got.stream().map(WatchEvent::toString).toList(), "shard 1 of epoch 1 is replaced first");
            assertEquals(1L, store.load("w").orElseThrow().topologyEpoch(),
                    "until epoch 2's bases land, the epoch-1 position stays persisted");
            for (EdgeFrame f : StreamFixtures.watchSnapshotFrames(create.watchId(), 0, 9, Map.of("/w/a", "a9"), 64)) {
                ws.onFrame(b.conn, f);
            }
            assertEquals(new WatchCursor(2L, List.of(new WatchCursor.Component(0, 9))), store.load("w").orElseThrow());
        }
    }

    // ---------------------------------------------------------------------------------------------------

    static Loopback.Link connect(Loopback loop, WatchSession ws) throws Exception {
        Loopback.Link link = loop.open(e -> ws.onTerminal(null, e));
        ws.onConnected(link.conn);
        return link;
    }

    static EdgeFrame.WatchEvent event(long wid, int gid, long s, String key, String value) {
        return new EdgeFrame.WatchEvent(wid, gid, s, 1L,
                List.of(EdgeFrame.WatchChange.put(key, value.getBytes(StandardCharsets.UTF_8))));
    }

    static List<WatchEvent> collect(WatchSession ws) {
        List<WatchEvent> got = new CopyOnWriteArrayList<>();
        ws.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(WatchEvent item) {
                got.add(item);
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onComplete() {
            }
        });
        return got;
    }

    /** The documented apply rule: per gid, a BASE replaces what the application holds from that gid. */
    static Map<String, String> applyByShard(List<WatchEvent> events) {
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

    static long component(WatchCursor c, int gid) {
        return c.components().stream().filter(x -> x.gid() == gid).mapToLong(WatchCursor.Component::s)
                .findFirst().orElse(0L);
    }
}
