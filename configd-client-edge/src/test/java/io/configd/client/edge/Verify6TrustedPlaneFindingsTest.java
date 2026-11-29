package io.configd.client.edge;

import io.configd.client.ChainVerificationException;
import io.configd.client.ConfigdException;
import io.configd.client.GapUnrecoverableException;
import io.configd.client.InMemoryCursorStore;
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
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 6 findings on the subscribe plane, each an exact honest sequence replayed on the test thread
 * over real connections ({@link Loopback}). These fail on purpose against b3cb9f1. The trusted-edge watch findings
 * of this round are fixed and live on in {@code TrustedWatchRehydrationTest}.
 */
@Tag("verify6-finding")
@Timeout(60)
class Verify6TrustedPlaneFindingsTest {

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
