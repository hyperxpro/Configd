package io.configd.client.edge;

import io.configd.client.ConfigdClientConfig;
import io.configd.client.HostileServerLimits;
import io.configd.client.RetryPolicy;
import io.configd.client.StaleStreamException;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.KeyPair;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Red-team PoC: a {@code WATCH_CANCELED(SERVER_SHUTDOWN)} the client never asked for.
 *
 * <p>{@code ErrorClassifier} maps {@code SERVER_SHUTDOWN} on a {@code WATCH_CANCELED} to {@code CancelAck}: "the
 * expected acknowledgement of our own WATCH_CANCEL". The client accepted one whether or not it had sent a
 * {@code WATCH_CANCEL}, and {@code WatchSession.onCancelAck} then set {@code closed}. That flag (a) makes the
 * W8-4c freshness check return early, (b) since 0d68254 makes {@code onConnected} refuse to re-create the watch,
 * and (c) completes neither {@code watchTerminal} nor the subscriber. The watch therefore stops silently.
 *
 * <ul>
 *   <li><b>Relay (full_chain_verify):</b> the frame is unsigned, so a keyless relay forges one and then
 *       heartbeats forever. W8-4c says the watch MUST fail closed with {@link StaleStreamException}; it never
 *       did.</li>
 *   <li><b>Honest server:</b> {@code WatchMultiplexSink.close(SERVER_SHUTDOWN)} sends exactly this frame, then
 *       {@code ERROR_CLOSE}. It does so when the serving node refuses to re-sign a delta for a full_chain_verify
 *       watch (RealServerFullChainVerifyTest#aReSigningRefusalByTheRealServerEndsTheWatchVisibly). The client
 *       then abandoned the watch: it was never re-created, and only the server's pre-SUBSCRIBE deadline ended
 *       it, as a misleading PROTOCOL_VIOLATION. A plain (trusted-edge) watch that gets the frame is abandoned the
 *       same way.</li>
 * </ul>
 *
 * <p>Vulnerable build (0d68254): the two {@code regression_} tests fail, with no terminal within 6 s at a 1 s
 * staleness bound and with 1 create where 2 were expected. The {@code control_} and {@code held_} tests pass
 * there too.
 */
@Timeout(120)
class WatchCancelAckPocTest {

    private static final String KEY = "/watched";

    @Test
    void regression_anUnsolicitedCancelAckCannotDisableW84cStaleness() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        List<EdgeFrame.WatchCreate> creates = new CopyOnWriteArrayList<>();
        Throwable terminal = runFullChain(key, (conn, wid, index) -> {
            w(conn, created(wid));
            w(conn, StreamFixtures.coverage(key, wid, 0));
            if (index == 1) {
                Thread.sleep(40);
                // Forged by a keyless relay: WATCH_CANCELED carries no signature.
                w(conn, new EdgeFrame.WatchCanceled(wid, ErrorCode.SERVER_SHUTDOWN, null, "canceled"));
            }
            // This connection and any reconnect: kept alive with heartbeats, no data, no signed progress.
            heartbeatForever(conn);
        }, creates);
        assertTrue(creates.size() >= 1, "the forged frame landed on a live, created watch");
        assertInstanceOf(StaleStreamException.class, terminal,
                "an unsolicited cancel-ack MUST NOT switch off W8-4c: the frozen watch fails closed on staleness");
        assertTrue(terminal.getMessage().contains("shard 0 "), "stale on the created shard: " + terminal);
    }

    @Test
    void control_aHeartbeatOnlyStreamFailsClosed() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        List<EdgeFrame.WatchCreate> creates = new CopyOnWriteArrayList<>();
        Throwable terminal = runFullChain(key, (conn, wid, index) -> {
            w(conn, created(wid));
            w(conn, StreamFixtures.coverage(key, wid, 0));
            heartbeatForever(conn);
        }, creates);
        assertInstanceOf(StaleStreamException.class, terminal,
                "control: the same frozen stream without the forged frame fails closed (the regression can fail)");
        assertTrue(terminal.getMessage().contains("shard 0 "), "stale on the created shard: " + terminal);
    }

    @Test
    void regression_anUnsolicitedCancelAckDoesNotSilentlyAbandonAPlainWatch() throws Exception {
        List<EdgeFrame.WatchCreate> creates = new CopyOnWriteArrayList<>();
        List<WatchEvent> events = new CopyOnWriteArrayList<>();
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            EdgeFrame.WatchCreate create = awaitCreate(conn);
            if (create == null) {
                return;
            }
            creates.add(create);
            long wid = create.watchId();
            w(conn, created(wid));
            if (conn.index == 1) {
                // Exactly what WatchMultiplexSink.close(SERVER_SHUTDOWN) emits for each of its live watches.
                w(conn, new EdgeFrame.WatchCanceled(wid, ErrorCode.SERVER_SHUTDOWN, null, "server shutdown"));
                w(conn, new EdgeFrame.ErrorClose(ErrorCode.SERVER_SHUTDOWN, "server shutdown"));
                return;
            }
            // The next connection: the re-created watch streams a change.
            w(conn, new EdgeFrame.WatchEvent(wid, 0, 1L, 1L,
                    List.of(EdgeFrame.WatchChange.put(KEY, new byte[]{1}))));
            conn.parkUntilClosed();
        }); ConfigdEdgeClient client = ConfigdEdgeClient.open(ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", server.port()).allowPlaintext(true).trustUnverified()
                .retryPolicy(new RetryPolicy(Duration.ofMillis(5), Duration.ofMillis(50), 5))
                .limits(longIdle()).build())) {
            Watch watch = client.watch(WatchTarget.key(KEY), WatchOptions.defaults());
            subscribe(watch, events);
            long deadline = System.nanoTime() + Duration.ofSeconds(4).toNanos();
            while (System.nanoTime() < deadline && events.stream().allMatch(WatchEvent::isBase)
                    && !watch.terminalFuture().isDone()) {
                Thread.sleep(10);
            }
            assertFalse(watch.terminalFuture().isDone(), "a server-ended watch on a dedicated connection retries");
            assertEquals(2, creates.size(), "the watch is re-created on the next connection");
            assertTrue(creates.get(1).withInitialSnapshot(), "shard 0 was at position 0, so it asks for the base");
            assertEquals(1, events.stream().filter(e -> !e.isBase()).count(), "and keeps streaming");
            assertTrue(events.stream().filter(WatchEvent::isBase).allMatch(e -> e.s() == 0L && e.changes().isEmpty()),
                    "the shard served TAIL holds no data, so its base is the empty state at 0: " + events);
        }
    }

    @Test
    void held_theCancelAckOfTheAppsOwnCancelStillEndsTheWatchNormally() throws Exception {
        java.util.concurrent.CountDownLatch cancelSeen = new java.util.concurrent.CountDownLatch(1);
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            EdgeFrame.WatchCreate create = awaitCreate(conn);
            if (create == null) {
                return;
            }
            long wid = create.watchId();
            w(conn, created(wid));
            EdgeFrame f;
            while ((f = conn.readFrame()) != null) {
                if (f instanceof EdgeFrame.WatchCancel) {
                    w(conn, new EdgeFrame.WatchCanceled(wid, ErrorCode.SERVER_SHUTDOWN, null, "canceled"));
                    cancelSeen.countDown();
                }
            }
        }); ConfigdEdgeClient client = ConfigdEdgeClient.open(ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", server.port()).allowPlaintext(true).trustUnverified()
                .retryPolicy(new RetryPolicy(Duration.ofMillis(5), Duration.ofMillis(50), 5))
                .limits(longIdle()).build())) {
            Watch watch = client.watch(WatchTarget.key(KEY), WatchOptions.defaults());
            watch.awaitCreated(Duration.ofSeconds(5));
            watch.session().close(); // the app's cancel: WATCH_CANCEL, then the server's ack
            assertTrue(cancelSeen.await(5, TimeUnit.SECONDS), "the server acknowledged the cancel");
            watch.terminalFuture().get(5, TimeUnit.SECONDS); // completes normally
        }
    }

    @Test
    void regression_anUnsolicitedCancelAckEndsASharedWatchVisiblyAndSparesItsSibling() throws Exception {
        List<EdgeFrame.WatchCreate> creates = new CopyOnWriteArrayList<>();
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            EdgeFrame f;
            while ((f = conn.readFrame()) != null) {
                if (f instanceof EdgeFrame.WatchCreate create) {
                    creates.add(create);
                    w(conn, created(create.watchId()));
                    if (creates.size() == 2) {
                        w(conn, new EdgeFrame.WatchCanceled(create.watchId(), ErrorCode.SERVER_SHUTDOWN, null, "x"));
                    }
                }
            }
        }); ConfigdEdgeClient client = ConfigdEdgeClient.open(ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", server.port()).allowPlaintext(true).trustUnverified()
                .retryPolicy(new RetryPolicy(Duration.ofMillis(5), Duration.ofMillis(50), 5))
                .limits(longIdle()).build())) {
            Watch host = client.watch(WatchTarget.key(KEY), WatchOptions.defaults());
            host.awaitCreated(Duration.ofSeconds(5));
            Watch shared = client.watch(WatchTarget.key("/other"), WatchOptions.defaults().shareConnectionOf(host));
            java.util.concurrent.ExecutionException ee = org.junit.jupiter.api.Assertions.assertThrows(
                    java.util.concurrent.ExecutionException.class,
                    () -> shared.terminalFuture().get(5, TimeUnit.SECONDS),
                    "the shared watch the server ended is told so; it is not silently dropped");
            assertInstanceOf(io.configd.client.UnavailableException.class, ee.getCause());
            Thread.sleep(200);
            assertFalse(host.terminalFuture().isDone(), "its sibling keeps streaming");
        }
    }

    // --- harness ---------------------------------------------------------------------------------------------

    @FunctionalInterface
    private interface Script {
        void play(MockEdgeServer.Conn conn, long watchId, int index) throws Exception;
    }

    private static Throwable runFullChain(KeyPair key, Script script, List<EdgeFrame.WatchCreate> creates)
            throws Exception {
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            EdgeFrame.WatchCreate create = awaitCreate(conn);
            if (create == null) {
                return;
            }
            creates.add(create);
            script.play(conn, create.watchId(), conn.index);
        }); ConfigdEdgeClient client = ConfigdEdgeClient.open(ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", server.port()).allowPlaintext(true).verifyWith(key.getPublic())
                .retryPolicy(new RetryPolicy(Duration.ofMillis(5), Duration.ofMillis(50), 5))
                .fullChainMaxStaleness(Duration.ofMillis(1000)).limits(longIdle()).build())) {
            Watch watch = client.watch(WatchTarget.key(KEY).with(WatchTarget.Flag.FULL_CHAIN_VERIFY),
                    WatchOptions.defaults());
            subscribe(watch, new CopyOnWriteArrayList<>());
            // Well past the 1 s deadline: a conforming watch has failed closed by now.
            long deadline = System.nanoTime() + Duration.ofSeconds(6).toNanos();
            while (System.nanoTime() < deadline && !watch.terminalFuture().isDone()) {
                Thread.sleep(10);
            }
            if (!watch.terminalFuture().isDone()) {
                return null;
            }
            try {
                watch.terminalFuture().get(1, TimeUnit.SECONDS);
                return null;
            } catch (java.util.concurrent.ExecutionException e) {
                return e.getCause();
            }
        }
    }

    private static EdgeFrame.WatchCreate awaitCreate(MockEdgeServer.Conn conn) throws Exception {
        EdgeFrame f;
        while ((f = conn.readFrame()) != null && !(f instanceof EdgeFrame.WatchCreate)) {
            // skip AUTH etc.
        }
        return (EdgeFrame.WatchCreate) f;
    }

    private static void heartbeatForever(MockEdgeServer.Conn conn) throws Exception {
        for (int k = 0; k < 200; k++) {
            w(conn, new EdgeFrame.Heartbeat(0, System.currentTimeMillis()));
            Thread.sleep(50);
        }
        conn.parkUntilClosed();
    }

    private static void subscribe(Watch watch, List<WatchEvent> sink) {
        watch.subscribe(new Flow.Subscriber<>() {
            public void onSubscribe(Flow.Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            public void onNext(WatchEvent item) {
                sink.add(item);
            }

            public void onError(Throwable t) {
            }

            public void onComplete() {
            }
        });
    }

    private static EdgeFrame.WatchCreated created(long wid) {
        return new EdgeFrame.WatchCreated(wid, List.of(new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL)));
    }

    private static void w(MockEdgeServer.Conn conn, EdgeFrame frame) throws Exception {
        conn.send(frame, EdgeFrameCodec.EDGE_WIRE_VERSION_V2);
    }

    private static HostileServerLimits longIdle() {
        HostileServerLimits d = HostileServerLimits.defaults();
        return new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks());
    }
}
