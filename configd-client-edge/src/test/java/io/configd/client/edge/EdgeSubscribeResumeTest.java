package io.configd.client.edge;

import io.configd.client.ConfigdClientConfig;
import io.configd.client.CursorStore;
import io.configd.client.HostileServerLimits;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.RetryPolicy;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.WatchCursor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The view is not persisted, so a subscription in a new process hydrates from a snapshot whatever cursor it
 * persisted, and the persisted cursor only serves as a floor (RFC 06 F10-1f). Each case starts with a cursor left
 * behind by a previous process and an empty view.
 */
@Timeout(60)
class EdgeSubscribeResumeTest {

    private static final byte V1 = EdgeFrameCodec.EDGE_WIRE_VERSION;
    private static final byte V3 = EdgeFrameCodec.EDGE_WIRE_VERSION_V3;

    @Test
    void aRestartedClassicSubscriptionHydratesFromASnapshotNotFromItsPersistedCursor() throws Exception {
        KeyPair leader = StreamFixtures.ed25519();
        Map<String, String> state = StreamFixtures.entries("a", "1", "b", "2", "c", "3");
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            EdgeFrame.Subscribe subscribe = (EdgeFrame.Subscribe) conn.readFrame();
            if (subscribe.resumeCursor() == 5) {
                // What a real server answers for a cursor inside its buffer, with nothing committed since.
                conn.send(new EdgeFrame.SubscribeOk(7L, EdgeFrame.Mode.TAIL));
                conn.send(StreamFixtures.notify(6, 100, StreamFixtures.signedPut(leader, 5, 6, 6, "c", "3")));
            } else {
                conn.send(new EdgeFrame.SubscribeOk(7L, EdgeFrame.Mode.SNAPSHOT_FIRST));
                sendSnapshot(conn, 7, state, V1);
            }
            conn.parkUntilClosed();
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port(), leader, floor("sub:full", 5)))) {
                Subscription sub = client.subscribeFullStore(SubscribeOptions.defaults());
                assertEquals(7L, sub.awaitHydrated(Duration.ofSeconds(10)));
                assertViewHolds(sub, state);
                assertEquals(0L, firstResumeCursor(server), "an empty view asks for a snapshot, not its old cursor");
            }
        }
    }

    @Test
    void aRestartedFilteredSubscriptionHydratesFromASnapshotNotFromItsPersistedCursor() throws Exception {
        KeyPair leader = StreamFixtures.ed25519();
        Map<String, String> state = StreamFixtures.entries("app/a", "1", "app/b", "2", "app/c", "3");
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            EdgeFrame.Subscribe subscribe = (EdgeFrame.Subscribe) conn.readFrame();
            if (subscribe.resumeCursor() == 5) {
                // Filtered: the next in-prefix delta jumps forward, which a filtered session accepts.
                conn.send(new EdgeFrame.SubscribeOk(7L, EdgeFrame.Mode.TAIL, true), V3);
                conn.send(StreamFixtures.notify(7, 100, StreamFixtures.signedPut(leader, 6, 7, 7, "app/c", "3")), V3);
            } else {
                conn.send(new EdgeFrame.SubscribeOk(7L, EdgeFrame.Mode.SNAPSHOT_FIRST, true), V3);
                sendSnapshot(conn, 7, state, V3);
            }
            conn.parkUntilClosed();
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port(), leader, floor("sub:app/", 5)))) {
                Subscription sub = client.subscribePrefixes(List.of("app/"),
                        SubscribeOptions.defaults().withAcceptFiltered(true));
                assertEquals(7L, sub.awaitHydrated(Duration.ofSeconds(10)));
                assertViewHolds(sub, state);
                assertEquals(0L, firstResumeCursor(server), "an empty view asks for a snapshot, not its old cursor");
            }
        }
    }

    @Test
    void aSnapshotBelowTheFloorIsNeverExposedAndNoDeltaIsAppliedWithoutABase() throws Exception {
        KeyPair leader = StreamFixtures.ed25519();
        Map<String, String> current = StreamFixtures.entries("app/a", "new", "app/b", "2");
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            conn.readFrame();
            if (conn.index == 1) {
                // A lagging server: its snapshot is older than what this client applied before it restarted.
                conn.send(new EdgeFrame.SubscribeOk(4L, EdgeFrame.Mode.SNAPSHOT_FIRST, true), V3);
                sendSnapshot(conn, 3, StreamFixtures.entries("app/a", "old"), V3);
                conn.send(StreamFixtures.notify(4, 100, StreamFixtures.signedPut(leader, 3, 4, 4, "app/z", "z")), V3);
            } else {
                conn.send(new EdgeFrame.SubscribeOk(8L, EdgeFrame.Mode.SNAPSHOT_FIRST, true), V3);
                sendSnapshot(conn, 8, current, V3);
            }
            conn.parkUntilClosed();
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port(), leader, floor("sub:app/", 5)))) {
                Subscription sub = client.subscribePrefixes(List.of("app/"),
                        SubscribeOptions.defaults().withAcceptFiltered(true));
                assertEquals(8L, sub.awaitHydrated(Duration.ofSeconds(10)), "hydrated only at or above the floor");
                assertViewHolds(sub, current);
                assertTrue(server.connectionCount() >= 2, "the stale server was left for another attempt");
            }
        }
    }

    @Test
    void aTailAnswerToAnEmptyViewIsRefusedWhileTheFloorIsAboveZero() throws Exception {
        KeyPair leader = StreamFixtures.ed25519();
        Map<String, String> current = StreamFixtures.entries("a", "1");
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            conn.readFrame();
            if (conn.index == 1) {
                // A server that holds nothing answers TAIL; this client applied up to 5 before it restarted.
                conn.send(new EdgeFrame.SubscribeOk(0L, EdgeFrame.Mode.TAIL));
            } else {
                conn.send(new EdgeFrame.SubscribeOk(6L, EdgeFrame.Mode.SNAPSHOT_FIRST));
                sendSnapshot(conn, 6, current, V1);
            }
            conn.parkUntilClosed();
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port(), leader, floor("sub:full", 5)))) {
                Subscription sub = client.subscribeFullStore(SubscribeOptions.defaults());
                assertEquals(6L, sub.awaitHydrated(Duration.ofSeconds(10)), "an empty server is not a hydration");
                assertViewHolds(sub, current);
            }
        }
    }

    @Test
    void aTailFromZeroIsHydratedOnlyOnceTheViewReachesTheReportedFrontier() throws Exception {
        KeyPair leader = StreamFixtures.ed25519();
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            conn.readFrame();
            conn.send(new EdgeFrame.SubscribeOk(2L, EdgeFrame.Mode.TAIL));
            conn.send(StreamFixtures.notify(1, 100, StreamFixtures.signedPut(leader, 0, 1, 1, "a", "1")));
            release.await(10, java.util.concurrent.TimeUnit.SECONDS);
            conn.send(StreamFixtures.notify(2, 100, StreamFixtures.signedPut(leader, 1, 2, 2, "b", "2")));
            conn.parkUntilClosed();
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port(), leader, new InMemoryCursorStore()))) {
                Subscription sub = client.subscribeFullStore(SubscribeOptions.defaults());
                assertTrue(hydrationIsPending(sub), "the view holds only part of the frontier the server reported");
                release.countDown();
                assertEquals(2L, sub.awaitHydrated(Duration.ofSeconds(10)));
                assertViewHolds(sub, StreamFixtures.entries("a", "1", "b", "2"));
            }
        }
    }

    // ---- harness -----------------------------------------------------------------------------------------------

    private static boolean hydrationIsPending(Subscription sub) throws InterruptedException {
        try {
            sub.awaitHydrated(Duration.ofMillis(300));
            return false;
        } catch (java.util.concurrent.TimeoutException expected) {
            return true;
        }
    }

    private static CursorStore floor(String key, long seq) {
        InMemoryCursorStore store = new InMemoryCursorStore();
        store.save(key, WatchCursor.of(0, seq));
        return store;
    }

    private static void assertViewHolds(Subscription sub, Map<String, String> expected) {
        assertEquals(expected.size(), sub.view().size(), "view size right after awaitHydrated");
        expected.forEach((k, v) -> assertArrayEquals(v.getBytes(StandardCharsets.UTF_8),
                sub.view().get(k).orElseThrow(() -> new AssertionError("missing " + k + " right after awaitHydrated"))));
    }

    private static long firstResumeCursor(MockEdgeServer server) {
        return server.received().stream()
                .filter(f -> f instanceof EdgeFrame.Subscribe)
                .map(f -> ((EdgeFrame.Subscribe) f).resumeCursor())
                .findFirst().orElse(-1L);
    }

    private static void sendSnapshot(MockEdgeServer.Conn conn, long seq, Map<String, String> entries, byte version)
            throws Exception {
        for (EdgeFrame f : StreamFixtures.snapshotFrames(seq, entries, 16)) {
            conn.send(f, version);
        }
    }

    private static ConfigdClientConfig config(int port, KeyPair leader, CursorStore cursors) {
        HostileServerLimits d = HostileServerLimits.defaults();
        return ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", port)
                .allowPlaintext(true)
                .verifyWith(leader.getPublic())
                .cursorStore(cursors)
                .retryPolicy(new RetryPolicy(Duration.ofMillis(5), Duration.ofMillis(50), 20))
                .limits(new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                        30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks()))
                .build();
    }
}
