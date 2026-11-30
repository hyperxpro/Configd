package io.configd.client.edge;

import io.configd.client.ConfigdClientConfig;
import io.configd.client.HostileServerLimits;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.RetryPolicy;
import io.configd.client.StaleStreamException;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.ErrorCode;
import io.configd.distribution.wire.WatchCursor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.KeyPair;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 8, finding V8-2 (MEDIUM, CONFIRMED): a client gives a watch or a subscription up for good after
 * about eleven refusals of a lagging replica's base, instead of reconnecting until a caught-up node serves it.
 *
 * <p><b>Clauses.</b> RFC 02 W3-4a: a base below the floor is never applied, "It reconnects instead, keeping the floors,
 * so neither the application's state nor the reported cursor ever moves back"; RFC 06 F10-1f: "In each refused case the
 * driver re-subscribes later (another attempt, or another endpoint) rather than expose a view older than one it already
 * applied"; {@code docs/operations/known-limitations.md}: "the client reconnects until a serving node has caught up"
 * (watches) and "keeps retrying (with backoff, across endpoints) until one has caught up" (subscriptions). RFC 02
 * W8-4b says the same of {@code full_chain_verify}: "The reconnect budget does not end the watch, because a connection
 * that stays up past the stability window resets it".
 *
 * <p><b>Scenario.</b> The default retry budget ({@code RetryPolicy.defaults()}: 10 attempts) and one endpoint, an
 * honest replica that lags behind what the client already holds (it restarted, or it is a new replica catching up):
 * <ul>
 *   <li>a dedicated watch held shard 0 at 10 when its connection ended with {@code GAP_UNRECOVERABLE}; every reconnect
 *       asks for its base, keeping 10 as the floor, and the replica answers with its base at 5, which the watch
 *       refuses by failing the connection as lagging;</li>
 *   <li>a restarted full-store subscription whose persisted floor is 10 subscribes from 0, the replica answers with
 *       its snapshot at 5, and the subscription refuses it by failing the connection with
 *       {@code GapUnrecoverableException}.</li>
 * </ul>
 * Each refused connection lives a few milliseconds. {@code EdgeSession.handleTerminal} counts every connection lost
 * before {@code MIN_STABLE_MILLIS} (1 s) as a rapid failure, and after {@code maxAttempts} + 1 of them completes the
 * session's terminal with "edge reconnect gave up: too many connections dropped before reaching stability". The
 * {@code WATCH_CREATED} / {@code SUBSCRIBE_OK} of each attempt resets the ordinary attempt counter
 * ({@code markHealthy}), so the backoff stays at its first step (about 200 ms) and the whole budget is spent in about
 * two to three seconds. The replica here catches up after its fifteenth connection; the client never gets there.
 *
 * <p><b>Consequence.</b> A replica that lags by more than a few seconds ends every watch and subscription that asks
 * it for a base: permanently, with an {@code UnavailableException} terminal, so the application must rebuild its
 * client. Round 7 made every shared-connection reconnect ask for bases (W8-6a), so after round 7 a reconnect of a
 * shared connection onto a lagging node ends every watch on it. The rapid-failure ceiling (a hostile-server DoS bound)
 * and the floor refusal (a correctness rule) interact; neither alone is wrong.
 *
 * <p><b>Fix direction.</b> Do not count a floor refusal (a base or snapshot below the floor from a server that
 * otherwise behaved) as a rapid failure; back those off on their own counter, as {@code QUARANTINED} refusals are, so
 * the client keeps retrying at a bounded rate until a serving node has caught up.
 *
 * <p>The refusals back off up to the policy's maximum delay (30 s by default); the tests keep the default base delay
 * and attempt budget but lower the maximum to {@link #MAX_DELAY}, so the replica's sixteen refusals take seconds, not
 * minutes. Deadlines are generous: they bound a hang, not the speed of the retries.
 */
@Timeout(400)
class Verify8LaggingReplicaGiveUpFindingTest {

    /** The connection from which the replica has caught up (connection 1 is the original, healthy one). */
    private static final int CAUGHT_UP_FROM = 17;
    private static final Duration MAX_DELAY = Duration.ofSeconds(1);
    /** The default base delay and attempt budget, with a lower maximum delay. */
    private static final RetryPolicy POLICY = new RetryPolicy(RetryPolicy.defaults().base(), MAX_DELAY,
            RetryPolicy.defaults().maxAttempts());
    private static final long DEADLINE_SECONDS = 120;

    @Test
    void aWatchKeepsReconnectingUntilALaggingReplicaHasCaughtUp() throws Exception {
        KeyPair leader = StreamFixtures.ed25519();
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            EdgeFrame.WatchCreate create = readUntil(conn, EdgeFrame.WatchCreate.class);
            long id = create.watchId();
            byte v2 = EdgeFrameCodec.EDGE_WIRE_VERSION_V2;
            if (conn.index == 1) {
                // The original connection: the watch resumes at 10 and is served; then its cursor falls out of the
                // window and the server ends the watch with GAP_UNRECOVERABLE, so the client re-bootstraps.
                conn.send(new EdgeFrame.WatchCreated(id, List.of(new EdgeFrame.ShardMode(0, 10L,
                        EdgeFrame.Mode.TAIL))), v2);
                conn.send(new EdgeFrame.WatchCanceled(id, ErrorCode.GAP_UNRECOVERABLE, null, "gap"), v2);
                conn.parkUntilClosed();
                return;
            }
            long seq = conn.index >= CAUGHT_UP_FROM ? 12L : 5L;
            conn.send(new EdgeFrame.WatchCreated(id, List.of(new EdgeFrame.ShardMode(0, seq,
                    EdgeFrame.Mode.SNAPSHOT_FIRST))), v2);
            for (EdgeFrame f : StreamFixtures.watchSnapshotFrames(id, 0, seq, Map.of("/w/k", "v" + seq), 64)) {
                conn.send(f, v2);
            }
            conn.parkUntilClosed();
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port(), leader,
                    new InMemoryCursorStore()))) {
                Watch watch = client.watch(WatchTarget.prefix("/w/"), WatchOptions.defaults().resume(
                        new WatchCursor(WatchCursor.INITIAL_TOPOLOGY_EPOCH, List.of(new WatchCursor.Component(0, 10L)))));
                List<WatchEvent> got = new CopyOnWriteArrayList<>();
                watch.subscribe(collector(got));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(DEADLINE_SECONDS);
                while (System.nanoTime() < deadline && got.isEmpty() && !watch.terminalFuture().isDone()) {
                    Thread.sleep(20);
                }
                assertFalse(watch.terminalFuture().isCompletedExceptionally(), "the watch was given up after "
                        + server.connectionCount() + " connections while the replica was still catching up (it catches "
                        + "up from connection " + CAUGHT_UP_FROM + "): " + failure(watch));
                assertEquals(1, got.size(), "the caught-up base: " + got);
                assertEquals(12L, got.get(0).s());
            }
        }
    }

    @Test
    void aRestartedSubscriptionKeepsReconnectingUntilALaggingReplicaHasCaughtUp() throws Exception {
        KeyPair leader = StreamFixtures.ed25519();
        InMemoryCursorStore store = new InMemoryCursorStore();
        // What the previous process persisted: its view was at 10.
        store.save("sub:full", new WatchCursor(WatchCursor.INITIAL_TOPOLOGY_EPOCH,
                List.of(new WatchCursor.Component(0, 10L))));
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            readUntil(conn, EdgeFrame.Subscribe.class);
            long seq = conn.index >= CAUGHT_UP_FROM - 1 ? 12L : 5L;
            conn.send(new EdgeFrame.SubscribeOk(seq, EdgeFrame.Mode.SNAPSHOT_FIRST));
            for (EdgeFrame f : StreamFixtures.snapshotFrames(seq, Map.of("/k", "v" + seq), 64)) {
                conn.send(f);
            }
            conn.parkUntilClosed();
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port(), leader, store))) {
                Subscription sub = client.subscribeFullStore(SubscribeOptions.defaults());
                long hydratedAt = -1L;
                try {
                    hydratedAt = sub.awaitHydrated(Duration.ofSeconds(DEADLINE_SECONDS));
                } catch (RuntimeException | java.util.concurrent.TimeoutException e) {
                    // asserted below
                }
                assertFalse(client.terminalFuture().isCompletedExceptionally(), "the subscription was given up after "
                        + server.connectionCount() + " connections while the replica was still catching up (it "
                        + "catches up from connection " + (CAUGHT_UP_FROM - 1) + ")");
                assertEquals(12L, hydratedAt);
            }
        }
    }

    /**
     * The full_chain_verify variant, against RFC 02 W8-4b's own words: "a base that fails a floor is not applied ...
     * the driver re-bootstraps on a new connection, keeping the floors ... The reconnect budget does not end the watch
     * ... The W8-4c staleness bound does". Here the watch ended with the reconnect budget's
     * {@code UnavailableException} long before its staleness bound. With a staleness bound longer than the replica's
     * lag, the watch gets the caught-up base.
     */
    @Test
    void aFullChainVerifyWatchIsEndedByStalenessNotByTheReconnectBudget() throws Exception {
        Watch[] watch = new Watch[1];
        List<WatchEvent> got = playFullChainVerify(CAUGHT_UP_FROM, Duration.ofSeconds(3 * DEADLINE_SECONDS), watch);
        assertFalse(watch[0].terminalFuture().isDone(), "the full_chain_verify watch was ended inside its staleness "
                + "bound while the replica was still catching up: " + failure(watch[0]));
        assertEquals(1, got.size(), "the caught-up base: " + got);
        assertEquals(12L, got.get(0).s());
    }

    /**
     * W8-4b, the other half: a replica that never catches up within the staleness bound. Its refusals still never
     * spend the reconnect budget, so what ends the watch is the W8-4c staleness bound ({@code StaleStreamException}),
     * not {@code UnavailableException}, and no base below the floor is ever applied.
     */
    @Test
    void aFullChainVerifyWatchOnAReplicaThatNeverCatchesUpEndsThroughItsStalenessBound() throws Exception {
        Watch[] watch = new Watch[1];
        List<WatchEvent> got = playFullChainVerify(Integer.MAX_VALUE, Duration.ofSeconds(5), watch);
        assertTrue(watch[0].terminalFuture().isCompletedExceptionally(), "the watch outlived its staleness bound");
        Throwable cause = null;
        try {
            watch[0].terminalFuture().getNow(null);
        } catch (RuntimeException e) {
            cause = e.getCause();
        }
        assertInstanceOf(StaleStreamException.class, cause, "the staleness bound ends the watch, not the reconnect "
                + "budget");
        assertTrue(got.isEmpty(), "no base below the floor is applied: " + got);
    }

    /**
     * The original connection holds the shard at 10 and ends with {@code GAP_UNRECOVERABLE}; every later one serves a
     * signed base at 5 until connection {@code caughtUpFrom}, which serves 12. Returns once the watch has an event or
     * has ended, or after the deadline.
     */
    private static List<WatchEvent> playFullChainVerify(int caughtUpFrom, Duration maxStaleness, Watch[] watchOut)
            throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            EdgeFrame.WatchCreate create = readUntil(conn, EdgeFrame.WatchCreate.class);
            long id = create.watchId();
            byte v2 = EdgeFrameCodec.EDGE_WIRE_VERSION_V2;
            if (conn.index == 1) {
                conn.send(new EdgeFrame.WatchCreated(id, List.of(new EdgeFrame.ShardMode(0, 10L,
                        EdgeFrame.Mode.TAIL))), v2);
                conn.send(StreamFixtures.coverage(key, id, 0), v2);
                conn.send(new EdgeFrame.WatchCanceled(id, ErrorCode.GAP_UNRECOVERABLE, null, "gap"), v2);
                conn.parkUntilClosed();
                return;
            }
            long seq = conn.index >= caughtUpFrom ? 12L : 5L;
            conn.send(new EdgeFrame.WatchCreated(id, List.of(new EdgeFrame.ShardMode(0, seq,
                    EdgeFrame.Mode.SNAPSHOT_FIRST))), v2);
            conn.send(StreamFixtures.coverage(key, id, 0), v2);
            for (EdgeFrame f : StreamFixtures.attestedWatchSnapshotFrames(key, id, 0, seq, 1L,
                    Map.of("/w/k", "v" + seq), 64)) {
                conn.send(f, v2);
            }
            conn.parkUntilClosed();
        })) {
            HostileServerLimits d = HostileServerLimits.defaults();
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(ConfigdClientConfig.builder()
                    .endpoint("127.0.0.1", server.port()).allowPlaintext(true).verifyWith(key.getPublic())
                    .cursorStore(new InMemoryCursorStore())
                    .retryPolicy(POLICY)
                    .fullChainMaxStaleness(maxStaleness)
                    .limits(new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                            30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks()))
                    .build())) {
                Watch watch = client.watch(WatchTarget.full().with(WatchTarget.Flag.FULL_CHAIN_VERIFY),
                        WatchOptions.defaults().resume(new WatchCursor(WatchCursor.INITIAL_TOPOLOGY_EPOCH,
                                List.of(new WatchCursor.Component(0, 10L)))));
                watchOut[0] = watch;
                List<WatchEvent> got = new CopyOnWriteArrayList<>();
                watch.subscribe(collector(got));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(DEADLINE_SECONDS);
                while (System.nanoTime() < deadline && got.isEmpty() && !watch.terminalFuture().isDone()) {
                    Thread.sleep(20);
                }
                return got;
            }
        }
    }

    private static String failure(Watch watch) {
        try {
            watch.terminalFuture().getNow(null);
            return "no terminal";
        } catch (RuntimeException e) {
            return String.valueOf(e.getCause());
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends EdgeFrame> T readUntil(MockEdgeServer.Conn conn, Class<T> type) throws Exception {
        while (true) {
            EdgeFrame f = conn.readFrame();
            if (f == null) {
                throw new java.io.EOFException("the client closed before sending a " + type.getSimpleName());
            }
            if (type.isInstance(f)) {
                return (T) f;
            }
        }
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

    /** {@link #POLICY} and the default limits, except a read-idle deadline the mock server never trips. */
    private static ConfigdClientConfig config(int port, KeyPair leader, InMemoryCursorStore store) {
        HostileServerLimits d = HostileServerLimits.defaults();
        return ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", port)
                .allowPlaintext(true)
                .verifyWith(leader.getPublic())
                .cursorStore(store)
                .retryPolicy(POLICY)
                .limits(new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                        30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks()))
                .build();
    }
}
