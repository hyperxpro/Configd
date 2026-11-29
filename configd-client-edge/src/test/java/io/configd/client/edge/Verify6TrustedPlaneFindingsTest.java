package io.configd.client.edge;

import io.configd.client.Carrier;
import io.configd.client.ChainVerificationException;
import io.configd.client.ConfigdException;
import io.configd.client.ErrorClassifier;
import io.configd.client.GapUnrecoverableException;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.Reaction;
import io.configd.client.UnavailableException;
import io.configd.client.edge.session.SignedChainVerifier;
import io.configd.client.edge.session.SnapshotReassembler;
import io.configd.client.edge.session.WatchSession;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.ErrorCode;
import io.configd.distribution.wire.WatchCursor;
import io.configd.store.ConfigDelta;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 6 findings on the trusted-edge watch and the subscribe plane, each an exact honest sequence
 * replayed on the test thread over real connections ({@link Loopback}). These fail on purpose against b3cb9f1.
 */
@Tag("verify6-finding")
@Timeout(60)
class Verify6TrustedPlaneFindingsTest {

    /**
     * W3-6 / W6-5 ("a driver MUST NOT regress any component"), W3-4a: a two-shard prefix watch whose shard 1 has never
     * been written holds shard 0 at 10. The connection resets; because shard 1 is at position 0, the reconnect asks
     * for every shard's base (W3-4a). It lands on a second endpoint, an honest replica that lags at 7 (replication
     * lag, W5-7's "lagging replica"). Its base of shard 0 is at 7. The driver hands it to the application as a BASE,
     * so the application replaces v10 with the older v7, and Watch.cursor() goes from 10 back to 7. The trusted path
     * keeps no floor across a re-bootstrap (only full_chain_verify does, W8-4a rule 10).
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
     * W5-10a, last sentence: "On a trusted-edge watch a shard that with_initial_snapshot asked a base for is served
     * TAIL only when it holds no data, so the driver delivers an empty base at 0 for it when WATCH_CREATED names it."
     * A watch whose target asks for the existing state gets SNAPSHOT_FIRST for shard 0 and TAIL for empty shard 1.
     * The driver emits the BASE of shard 0 only: it delivers the empty base only on a re-bootstrap it decided itself
     * (owedFrom != null), never when the application asked for the existing state.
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

    /**
     * RFC 06 F10-1f ("In each refused case the driver re-subscribes later ... rather than expose a view older than one
     * it already applied") and RFC 02 W6-1 (a redelivery is deduplicated, never a verification failure): a hydrated
     * subscription at 10 hits ERROR_CLOSE(GAP_UNRECOVERABLE) and re-subscribes from 0. The next endpoint, an honest
     * replica lagging at 7, answers SNAPSHOT_FIRST at 7, which the driver refuses (below the floor) without leaving the
     * connection, and then streams its catch-up deltas 8, 9, 10, 11. The driver verifies a delta before it checks
     * whether it is a redelivery, so the genuine delta 8 fails the epoch replay check and the subscription ends
     * terminally with ChainVerificationException.
     */
    @Test
    void aSubscriptionSurvivesALaggingReplicaAfterAGap() throws Exception {
        KeyPair leader = StreamFixtures.ed25519();
        Verify6SubscriptionModelTest.LongEpochStore epochs = new Verify6SubscriptionModelTest.LongEpochStore(0L);
        Subscription sub = Subscription.create(SubscribeOptions.defaults(), true, List.of(),
                SignedChainVerifier.verifying(leader.getPublic(), epochs), new SnapshotReassembler(Loopback.LIMITS),
                new LocalConfigView(), new InMemoryCursorStore());
        List<ConfigDelta> chain = new ArrayList<>();
        for (long s = 1; s <= 11; s++) {
            chain.add(StreamFixtures.signedPut(leader, s - 1, s, s, "/k", "v" + s));
        }
        List<ConfigdException> terminals = new CopyOnWriteArrayList<>();
        try (Loopback loop = new Loopback()) {
            Loopback.Link a = loop.open(e -> {
                terminals.add(e);
                sub.onTerminal(e);
            });
            sub.onConnected(a.conn);
            a.next(EdgeFrame.Subscribe.class);
            sub.onFrame(new EdgeFrame.SubscribeOk(5, EdgeFrame.Mode.SNAPSHOT_FIRST));
            for (EdgeFrame f : StreamFixtures.snapshotFrames(5, Map.of("/k", "v5"), 64)) {
                sub.onFrame(f);
            }
            for (long s = 6; s <= 10; s++) {
                sub.onFrame(StreamFixtures.notify(s, 1L, chain.get((int) s - 1)));
            }
            assertEquals(10L, sub.cursor());
            a.conn.fail(new GapUnrecoverableException("gap", ErrorCode.GAP_UNRECOVERABLE, "gap"));

            Loopback.Link b = loop.open(e -> {
                terminals.add(e);
                sub.onTerminal(e);
            });
            sub.onConnected(b.conn);
            assertEquals(0L, b.next(EdgeFrame.Subscribe.class).resumeCursor(), "a gap re-subscribes from 0");
            sub.onFrame(new EdgeFrame.SubscribeOk(7, EdgeFrame.Mode.SNAPSHOT_FIRST));
            for (EdgeFrame f : StreamFixtures.snapshotFrames(7, Map.of("/k", "v7"), 64)) {
                sub.onFrame(f);
            }
            for (long s = 8; s <= 11 && b.ended == null; s++) {
                sub.onFrame(StreamFixtures.notify(s, 1L, chain.get((int) s - 1)));
            }
            ConfigdException last = terminals.isEmpty() ? null : terminals.get(terminals.size() - 1);
            assertFalse(last instanceof ChainVerificationException, "an honest replica's catch-up deltas ended the "
                    + "subscription terminally (EdgeSession does not reconnect a ChainVerificationException): " + last);
            assertEquals("v11", sub.get("/k").map(v -> new String(v, StandardCharsets.UTF_8)).orElse(null),
                    "the subscription never reached commit 11; connection end: " + b.ended);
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
        return Verify6TrustedWatchModelTest.component(c, gid);
    }
}
