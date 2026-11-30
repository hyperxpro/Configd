package io.configd.client.edge;

import io.configd.client.ConfigdClientConfig;
import io.configd.client.HostileServerLimits;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.RetryPolicy;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.WatchCursor;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.ServerSocket;
import java.security.KeyPair;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 9, findings V9-3 and V9-4 (both LOW-MEDIUM, CONFIRMED) in the lagging-refusal retry of round 8
 * (V8-2, {@code EdgeSession.handleTerminal}).
 *
 * <p><b>Clause.</b> RFC 02 W3-4a (round 8): "the driver keeps reconnecting until one has caught up: it <b>MUST</b>
 * back off between these attempts and <b>MUST NOT</b> count these refusals toward giving up. [...] Each attempt costs
 * the lagging node a snapshot transfer, so the driver backs off up to its regular maximum delay, with jitter: the
 * reference driver doubles the delay per consecutive refusal up to its retry policy's maximum (30 s by default),
 * applies full jitter, and moves to the next endpoint each time"; RFC 06 F10-1f says the same of a subscription.
 *
 * <p><b>V9-3: the refusal count resets on the refused connection itself.</b> {@code handleTerminal} computes
 * {@code stable} (the connection lived {@code MIN_STABLE_MILLIS}, 1 s, since {@code doConnect}) and, if so, resets
 * {@code laggingRefusals} to 0 <i>before</i> counting the refusal that ended that very connection. A refused base that
 * took more than a second to arrive (a large snapshot, a slow link, or a node that answers {@code WATCH_CREATED} at
 * once and streams the base for a while: exactly the transfers whose cost the backoff exists to bound) therefore
 * always counts as refusal number 1, and the delay never grows past {@code backoff(1)} (200 ms by default): every
 * client retries the lagging node about once per transfer time instead of backing off to 30 s.
 * <i>Consequence:</i> a lagging node with a multi-second base is re-asked for it by every client of a fleet
 * back-to-back, which is the load W3-4a's backoff exists to shed, and which slows its catch-up. Fix direction: reset
 * the lagging count only on a stable connection that was not itself refused (a non-lagging terminal, or a base that
 * landed), not on the lifetime of the refused one.
 *
 * <p><b>V9-4: a down endpoint ends the watch while the other one is lagging.</b> A lagging refusal spends no budget,
 * but it does not make a connection stable either, so {@code rapidFailures} is never reset. With two endpoints, one
 * lagging and one refusing connections (being restarted, say), every second attempt is a rapid failure, and after
 * {@code maxAttempts} + 1 of them the session gives up for good ("edge reconnect gave up: too many connections
 * dropped before reaching stability"), although every attempt at the lagging endpoint reached an honest node that
 * is catching up. <i>Consequence:</i> during a rolling restart (one node down while the other is still catching up)
 * every watch and subscription of the client ends with {@code UnavailableException}, the outcome W3-4a removed for
 * the single-endpoint case; with the default policy after about eleven failed connects to the down node. Fix
 * direction: an attempt that reached a node and was refused as lagging proves the endpoint set alive, so it should
 * reset (or at least not let accumulate) the rapid-failure count, as a stable connection does.
 */
@Timeout(300)
class Verify9LaggingRetryFindingTest {

    @Test
    void aRefusalOfABaseThatTookOverASecondStillGrowsTheBackoff() throws Exception {
        // Base 100 ms, maximum 1000 s: doubling per refusal, the 11th..15th delays are uniform up to 102 s .. 1000 s,
        // so sixteen connections inside 60 s happen with probability below 2e-5. Without growth every delay is at most
        // 100 ms and each connection lives the 1.2 s the base takes, so sixteen connections take about 20 s.
        RetryPolicy policy = new RetryPolicy(Duration.ofMillis(100), Duration.ofSeconds(1_000), 2);
        KeyPair leader = StreamFixtures.ed25519();
        List<Long> arrivals = new CopyOnWriteArrayList<>();
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            long id = awaitCreate(conn);
            if (id < 0) {
                return;
            }
            arrivals.add(System.nanoTime());
            byte v2 = EdgeFrameCodec.EDGE_WIRE_VERSION_V2;
            conn.send(new EdgeFrame.WatchCreated(id, List.of(new EdgeFrame.ShardMode(0, 5L,
                    EdgeFrame.Mode.SNAPSHOT_FIRST))), v2);
            Thread.sleep(1_200); // the base takes 1.2 s to arrive (a large snapshot)
            for (EdgeFrame frame : StreamFixtures.watchSnapshotFrames(id, 0, 5L, Map.of("/w/k", "v5"), 64)) {
                conn.send(frame, v2);
            }
            conn.parkUntilClosed();
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(policy, leader, server.port()))) {
                Watch watch = resumedWatch(client);
                long start = System.nanoTime();
                while (arrivals.size() < 16 && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(60)) {
                    Thread.sleep(50);
                }
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                assertFalse(watch.terminalFuture().isDone(), "precondition: a lagging refusal never ends the watch");
                assertTrue(arrivals.size() < 16, "the lagging node was asked for its base " + arrivals.size()
                        + " times in " + elapsedMs + " ms: the refusal count restarted at 1 on every connection that "
                        + "lived past the 1 s stability window, so the backoff never grew past base (100 ms); gaps (ms) "
                        + gaps(arrivals));
            }
        }
    }

    @Test
    @Tag("verify9-finding")
    void aDownEndpointDoesNotEndAWatchWhileTheOtherIsCatchingUp() throws Exception {
        RetryPolicy policy = new RetryPolicy(Duration.ofMillis(10), Duration.ofMillis(100), 2);
        KeyPair leader = StreamFixtures.ed25519();
        int downPort;
        try (ServerSocket s = new ServerSocket(0)) {
            downPort = s.getLocalPort(); // closed below: connections to it are refused (a node being restarted)
        }
        try (MockEdgeServer lagging = MockEdgeServer.startPlaintext(conn -> {
            long id = awaitCreate(conn);
            if (id < 0) {
                return;
            }
            long seq = conn.index > 8 ? 12L : 5L; // catches up after its eighth connection
            byte v2 = EdgeFrameCodec.EDGE_WIRE_VERSION_V2;
            conn.send(new EdgeFrame.WatchCreated(id, List.of(new EdgeFrame.ShardMode(0, seq,
                    EdgeFrame.Mode.SNAPSHOT_FIRST))), v2);
            for (EdgeFrame frame : StreamFixtures.watchSnapshotFrames(id, 0, seq, Map.of("/w/k", "v" + seq), 64)) {
                conn.send(frame, v2);
            }
            conn.parkUntilClosed();
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(policy, leader, lagging.port(),
                    downPort))) {
                Watch watch = resumedWatch(client);
                List<WatchEvent> got = new CopyOnWriteArrayList<>();
                watch.subscribe(collector(got));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                while (System.nanoTime() < deadline && got.isEmpty() && !watch.terminalFuture().isDone()) {
                    Thread.sleep(20);
                }
                assertFalse(watch.terminalFuture().isDone(), "the watch ended after " + lagging.connectionCount()
                        + " connections to the lagging node, which was about to catch up: " + describe(watch));
                assertEquals(1, got.size(), "only the caught-up base: " + got);
                assertEquals(12L, got.get(0).s());
            }
        }
    }

    private static String describe(Watch watch) {
        try {
            watch.terminalFuture().getNow(null);
            return "completed normally";
        } catch (java.util.concurrent.CompletionException e) {
            return String.valueOf(e.getCause());
        }
    }

    private static long awaitCreate(MockEdgeServer.Conn conn) throws Exception {
        EdgeFrame f;
        while ((f = conn.readFrame()) != null && !(f instanceof EdgeFrame.WatchCreate)) {
            // wait for the WATCH_CREATE
        }
        return f == null ? -1L : ((EdgeFrame.WatchCreate) f).watchId();
    }

    /** Resumed at 10 and asking for its initial state: a base at 5 is below the resumed position (refused, lagging). */
    private static Watch resumedWatch(ConfigdEdgeClient client) {
        return client.watch(WatchTarget.prefix("/w/").with(WatchTarget.Flag.WITH_INITIAL_SNAPSHOT),
                WatchOptions.defaults().resume(new WatchCursor(WatchCursor.INITIAL_TOPOLOGY_EPOCH,
                        List.of(new WatchCursor.Component(0, 10L)))));
    }

    private static List<Long> gaps(List<Long> arrivals) {
        List<Long> out = new java.util.ArrayList<>();
        for (int i = 1; i < arrivals.size(); i++) {
            out.add(TimeUnit.NANOSECONDS.toMillis(arrivals.get(i) - arrivals.get(i - 1)));
        }
        return out;
    }

    private static Flow.Subscriber<WatchEvent> collector(List<WatchEvent> got) {
        return new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(WatchEvent e) {
                got.add(e);
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onComplete() {
            }
        };
    }

    private static ConfigdClientConfig config(RetryPolicy policy, KeyPair leader, int... ports) {
        HostileServerLimits d = HostileServerLimits.defaults();
        ConfigdClientConfig.Builder b = ConfigdClientConfig.builder();
        for (int p : ports) {
            b.endpoint("127.0.0.1", p);
        }
        return b.allowPlaintext(true)
                .verifyWith(leader.getPublic())
                .cursorStore(new InMemoryCursorStore())
                .retryPolicy(policy)
                .limits(new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                        30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks()))
                .build();
    }
}
