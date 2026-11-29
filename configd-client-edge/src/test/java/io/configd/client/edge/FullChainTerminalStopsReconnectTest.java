package io.configd.client.edge;

import io.configd.client.ConfigdClientConfig;
import io.configd.client.HostileServerLimits;
import io.configd.client.RetryPolicy;
import io.configd.client.StaleStreamException;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.KeyPair;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Round 3 (d): a full_chain_verify watch that ends while its session waits out a reconnect backoff. The watch's
 * terminal (here W8-4c staleness) reached the application, but the session still reconnected when the backoff
 * expired, and kept the connection or kept reconnecting until the application happened to close the watch. The
 * session exists only for that watch, so its terminal now stops it.
 *
 * <p>The scheduler holds every reconnect for a fixed {@link #RECONNECT_DELAY_MS} (the retry policy's jitter would
 * otherwise make the order of "stale" and "reconnect" a coin toss), so the terminal always falls inside the backoff.
 */
@Timeout(60)
class FullChainTerminalStopsReconnectTest {

    private static final long RECONNECT_DELAY_MS = 2_000;

    @Test
    void aTerminalDuringTheReconnectBackoffStopsTheSession() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(2) {
            @Override
            public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
                // EdgeSession schedules its reconnect in MILLISECONDS; execute() arrives here as 0 NANOSECONDS.
                return unit == TimeUnit.MILLISECONDS
                        ? super.schedule(command, RECONNECT_DELAY_MS, TimeUnit.MILLISECONDS)
                        : super.schedule(command, delay, unit);
            }
        };
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            EdgeFrame f;
            while ((f = conn.readFrame()) != null && !(f instanceof EdgeFrame.WatchCreate)) {
                // skip
            }
            if (f != null) {
                long wid = ((EdgeFrame.WatchCreate) f).watchId();
                conn.send(new EdgeFrame.WatchCreated(wid, List.of(new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL))),
                        EdgeFrameCodec.EDGE_WIRE_VERSION_V2);
                conn.send(StreamFixtures.coverage(key, wid, 0), EdgeFrameCodec.EDGE_WIRE_VERSION_V2);
            }
            // then drop the connection: the session backs off for RECONNECT_DELAY_MS
        }); ConfigdEdgeClient client = ConfigdEdgeClient.open(ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", server.port()).allowPlaintext(true).verifyWith(key.getPublic())
                .retryPolicy(new RetryPolicy(Duration.ofMillis(5), Duration.ofMillis(50), 50))
                .fullChainMaxStaleness(Duration.ofMillis(300)).limits(longIdle()).build(), null, scheduler)) {
            Watch watch = client.watch(WatchTarget.key("/watched").with(WatchTarget.Flag.FULL_CHAIN_VERIFY),
                    WatchOptions.defaults());
            long start = System.nanoTime();
            ExecutionException ee = assertThrows(ExecutionException.class,
                    () -> watch.terminalFuture().get(RECONNECT_DELAY_MS - 500, TimeUnit.MILLISECONDS),
                    "the watch goes stale inside the backoff");
            assertInstanceOf(StaleStreamException.class, ee.getCause());
            assertEquals(1, server.connectionCount(), "still inside the first backoff");

            long sinceStart = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            Thread.sleep(Math.max(0, RECONNECT_DELAY_MS + 1_000 - sinceStart)); // past the held reconnect
            assertEquals(1, server.connectionCount(),
                    "the session of a watch that has ended does not reconnect when its backoff expires");
        } finally {
            scheduler.shutdownNow();
        }
    }

    private static HostileServerLimits longIdle() {
        HostileServerLimits d = HostileServerLimits.defaults();
        return new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks());
    }
}
