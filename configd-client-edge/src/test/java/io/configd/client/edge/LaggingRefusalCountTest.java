package io.configd.client.edge;

import io.configd.client.ConfigdClientConfig;
import io.configd.client.HostileServerLimits;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.RetryPolicy;
import io.configd.client.UnavailableException;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.WatchCursor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.ServerSocket;
import java.security.KeyPair;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RFC 02 W3-4a, the two counts behind a lagging refusal's retry: consecutive refusals grow the delay until a
 * connection that stayed up and was not refused starts the count again, and a refusal never lets connections lost
 * before stability end the watch, while an endpoint set that never answers still does
 * ({@code Verify9LaggingRetryFindingTest} has the cases where the count must not restart and a down endpoint sits
 * beside a lagging one).
 */
@Timeout(300)
class LaggingRefusalCountTest {

    /** Refusals before the healthy connection: the ninth delay is uniform up to 6.4 s. */
    private static final int REFUSALS_BEFORE = 8;
    /** Refusals after it, whose delays are measured. */
    private static final int REFUSALS_AFTER = 3;

    /**
     * Eight refusals grow the delay; then a connection serves the caught-up base, stays up 1.5 s and closes; then the
     * node refuses again. The first three delays after that are uniform up to 50, 100 and 200 ms if the count started
     * again, and up to 12.8, 25.6 and 51.2 s if it went on at 9: taking under 4 s together then has probability
     * below 1e-3, so a count that is never reset fails here.
     */
    @Test
    void aStableConnectionThatWasNotRefusedStartsTheRefusalCountAgain() throws Exception {
        RetryPolicy policy = new RetryPolicy(Duration.ofMillis(50), Duration.ofSeconds(1_000), 2);
        KeyPair leader = StreamFixtures.ed25519();
        Map<Integer, Long> arrivals = new ConcurrentHashMap<>();
        int healthy = REFUSALS_BEFORE + 1;
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            EdgeFrame f;
            while ((f = conn.readFrame()) != null && !(f instanceof EdgeFrame.WatchCreate)) {
                // wait for the WATCH_CREATE
            }
            if (f == null) {
                return;
            }
            arrivals.put(conn.index, System.nanoTime());
            long id = ((EdgeFrame.WatchCreate) f).watchId();
            long seq = conn.index == healthy ? 12L : 5L;
            byte v2 = EdgeFrameCodec.EDGE_WIRE_VERSION_V2;
            conn.send(new EdgeFrame.WatchCreated(id, List.of(new EdgeFrame.ShardMode(0, seq,
                    EdgeFrame.Mode.SNAPSHOT_FIRST))), v2);
            for (EdgeFrame frame : StreamFixtures.watchSnapshotFrames(id, 0, seq, Map.of("/w/k", "v" + seq), 64)) {
                conn.send(frame, v2);
            }
            if (conn.index == healthy) {
                Thread.sleep(1_500); // up past the stability window, its base applied; then the node restarts
                return;
            }
            conn.parkUntilClosed();
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(policy, leader, server.port()))) {
                Watch watch = resumedWatch(client);
                int last = healthy + 1 + REFUSALS_AFTER;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(240);
                while (!arrivals.containsKey(last) && System.nanoTime() < deadline) {
                    Thread.sleep(20);
                }
                assertFalse(watch.terminalFuture().isDone(), "a lagging refusal never ends the watch");
                assertTrue(arrivals.containsKey(last), "the client reached connection " + last + " within 240 s: "
                        + arrivals.keySet());
                long afterMillis = TimeUnit.NANOSECONDS.toMillis(arrivals.get(last) - arrivals.get(healthy + 1));
                assertTrue(afterMillis < 4_000, "the " + REFUSALS_AFTER + " refusals after a connection that stayed up "
                        + "unrefused took " + afterMillis + " ms: the refusal count went on from before it");
            }
        }
    }

    /** Endpoints that never answer still end the watch: no refusal ever showed one alive. */
    @Test
    void anEndpointSetThatNeverAnswersStillGivesUp() throws Exception {
        RetryPolicy policy = new RetryPolicy(Duration.ofMillis(10), Duration.ofMillis(100), 2);
        int down1;
        int down2;
        try (ServerSocket a = new ServerSocket(0); ServerSocket b = new ServerSocket(0)) {
            down1 = a.getLocalPort(); // closed below: connections to both are refused
            down2 = b.getLocalPort();
        }
        try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(policy, StreamFixtures.ed25519(), down1,
                down2))) {
            Watch watch = resumedWatch(client);
            ExecutionException e = assertThrows(ExecutionException.class,
                    () -> watch.terminalFuture().get(60, TimeUnit.SECONDS));
            assertInstanceOf(UnavailableException.class, e.getCause());
        }
    }

    private static Watch resumedWatch(ConfigdEdgeClient client) {
        // Resumed at 10 and asking for its initial state: a base at 5 is below the resumed position (lagging).
        return client.watch(WatchTarget.prefix("/w/").with(WatchTarget.Flag.WITH_INITIAL_SNAPSHOT),
                WatchOptions.defaults().resume(new WatchCursor(WatchCursor.INITIAL_TOPOLOGY_EPOCH,
                        List.of(new WatchCursor.Component(0, 10L)))));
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
