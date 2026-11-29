package io.configd.client.edge;

import io.configd.client.ChainVerificationException;
import io.configd.client.ConfigdClientConfig;
import io.configd.client.HostileServerLimits;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.InMemoryEpochStore;
import io.configd.client.RetryPolicy;
import io.configd.client.StaleStreamException;
import io.configd.client.edge.session.SignedChainVerifier;
import io.configd.client.edge.session.WatchSession;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.KeyPair;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-3 rule-by-state checks for a full_chain_verify watch in the states <em>between</em> connections.
 *
 * <ul>
 *   <li>W8-4a rule 4 before {@code onConnected}: {@code EdgeConnection.connect()} starts the reader thread before
 *       {@code doAuthenticate} calls {@code onConnected}. A frame read in that window reaches the watch while its
 *       connection reference is {@code null} (first connection) or the previous, already-terminal connection
 *       (reconnect). Routing the terminal through {@code connection.fail} drops it there.</li>
 *   <li>W8-4c across repeated reconnects: a relay that keeps each connection up past the 1 s stability window
 *       resets the reconnect budget on every connection, so the budget never ends the watch. The staleness bound,
 *       measured from the last fresh point, must still end it.</li>
 * </ul>
 */
@Timeout(120)
class FullChainBetweenConnectionsTest {

    private static final String KEY = "/watched";

    @Test
    void regression_aRule4ViolationBeforeOnConnectedIsStillTerminal() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        WatchSession ws = new WatchSession(WatchTarget.key(KEY).with(WatchTarget.Flag.FULL_CHAIN_VERIFY),
                SignedChainVerifier.verifying(key.getPublic(), new InMemoryEpochStore()),
                HostileServerLimits.defaults(), new InMemoryCursorStore(), null, Optional.empty());
        // The reader is live but onConnected has not run: no connection reference yet.
        ws.onFrame(new EdgeFrame.WatchEvent(1L, 0, 1L, 1L, List.of(EdgeFrame.WatchChange.put(KEY, new byte[]{1}))));
        ExecutionException ee = assertThrows(ExecutionException.class,
                () -> ws.watchTerminal().get(1, TimeUnit.SECONDS),
                "an unsigned WATCH_EVENT on a full_chain_verify watch is terminal (W8-4a rule 4), whatever the "
                        + "connection reference is");
        assertInstanceOf(ChainVerificationException.class, ee.getCause());
    }

    @Test
    void held_stalenessEndsTheWatchEvenWhenEveryReconnectResetsTheBudget() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        List<EdgeFrame.WatchCreate> creates = new CopyOnWriteArrayList<>();
        long staleMs = 3_500;
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            EdgeFrame f;
            while ((f = conn.readFrame()) != null && !(f instanceof EdgeFrame.WatchCreate)) {
                // skip
            }
            if (f == null) {
                return;
            }
            EdgeFrame.WatchCreate create = (EdgeFrame.WatchCreate) f;
            creates.add(create);
            // A new shard on every connection (each gets its own deadline) plus the original one, heartbeats past
            // the 1 s stability window (resetting rapidFailures and the attempt budget), then a drop.
            w(conn, new EdgeFrame.WatchCreated(create.watchId(), List.of(
                    new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL),
                    new EdgeFrame.ShardMode(conn.index, 0, EdgeFrame.Mode.TAIL))));
            for (int k = 0; k < 6; k++) {
                w(conn, new EdgeFrame.Heartbeat(0, System.currentTimeMillis()));
                Thread.sleep(200);
            }
        }); ConfigdEdgeClient client = ConfigdEdgeClient.open(ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", server.port()).allowPlaintext(true).verifyWith(key.getPublic())
                .retryPolicy(new RetryPolicy(Duration.ofMillis(5), Duration.ofMillis(20), 1))
                .fullChainMaxStaleness(Duration.ofMillis(staleMs)).limits(longIdle()).build())) {
            Watch watch = client.watch(WatchTarget.key(KEY).with(WatchTarget.Flag.FULL_CHAIN_VERIFY),
                    WatchOptions.defaults());
            watch.subscribe(new Flow.Subscriber<>() {
                public void onSubscribe(Flow.Subscription s) {
                    s.request(Long.MAX_VALUE);
                }

                public void onNext(WatchEvent item) {
                }

                public void onError(Throwable t) {
                }

                public void onComplete() {
                }
            });
            long start = System.nanoTime();
            ExecutionException ee = assertThrows(ExecutionException.class,
                    () -> watch.terminalFuture().get(staleMs + 3_000, TimeUnit.MILLISECONDS));
            long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertInstanceOf(StaleStreamException.class, ee.getCause(),
                    "the staleness bound, not the reconnect budget, ends it: " + ee.getCause());
            assertTrue(creates.size() > 2, "the budget (maxAttempts 1) was reset by every connection: "
                    + creates.size() + " connections");
            assertTrue(tookMs <= staleMs + 1_500, "within maxStaleness of the first WATCH_CREATED: " + tookMs
                    + " ms");
        }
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
