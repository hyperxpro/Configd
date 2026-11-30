package io.configd.client.edge;

import io.configd.client.ConfigdClientConfig;
import io.configd.client.HostileServerLimits;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.RetryPolicy;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.WatchCursor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.KeyPair;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 9: RFC 02 W3-4a, "the reference driver doubles the delay per consecutive refusal up to its retry
 * policy's maximum". A lagging node that refuses at once (its base arrives in milliseconds) must see the client's
 * delay grow: with base 50 ms and maximum 100 s, sixteen connections within 8 s need the 9th..15th full-jittered
 * delays (uniform up to 12.8 s .. 100 s) all to be short, probability below 1e-6; a delay that stayed at its first
 * step (at most 50 ms) makes sixteen connections in about a second. The round-8 tests checked only that the delay
 * stays bounded, so a mutant that never grows it survived round 9's first mutation pass.
 */
@Timeout(120)
class Verify9LaggingBackoffGrowthTest {

    @Test
    void consecutiveFastRefusalsGrowTheDelay() throws Exception {
        RetryPolicy policy = new RetryPolicy(Duration.ofMillis(50), Duration.ofSeconds(100), 2);
        KeyPair leader = StreamFixtures.ed25519();
        AtomicInteger creates = new AtomicInteger();
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            EdgeFrame f;
            while ((f = conn.readFrame()) != null && !(f instanceof EdgeFrame.WatchCreate)) {
                // wait for the WATCH_CREATE
            }
            if (f == null) {
                return;
            }
            creates.incrementAndGet();
            long id = ((EdgeFrame.WatchCreate) f).watchId();
            byte v2 = EdgeFrameCodec.EDGE_WIRE_VERSION_V2;
            conn.send(new EdgeFrame.WatchCreated(id, List.of(new EdgeFrame.ShardMode(0, 5L,
                    EdgeFrame.Mode.SNAPSHOT_FIRST))), v2);
            for (EdgeFrame frame : StreamFixtures.watchSnapshotFrames(id, 0, 5L, Map.of("/w/k", "v5"), 64)) {
                conn.send(frame, v2);
            }
            conn.parkUntilClosed();
        })) {
            HostileServerLimits d = HostileServerLimits.defaults();
            ConfigdClientConfig config = ConfigdClientConfig.builder()
                    .endpoint("127.0.0.1", server.port())
                    .allowPlaintext(true)
                    .verifyWith(leader.getPublic())
                    .cursorStore(new InMemoryCursorStore())
                    .retryPolicy(policy)
                    .limits(new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                            30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks()))
                    .build();
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config)) {
                Watch watch = client.watch(WatchTarget.prefix("/w/").with(WatchTarget.Flag.WITH_INITIAL_SNAPSHOT),
                        WatchOptions.defaults().resume(new WatchCursor(WatchCursor.INITIAL_TOPOLOGY_EPOCH,
                                List.of(new WatchCursor.Component(0, 10L)))));
                long start = System.nanoTime();
                while (creates.get() < 16 && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(8)) {
                    Thread.sleep(20);
                }
                assertFalse(watch.terminalFuture().isDone(), "a lagging refusal never ends the watch");
                assertTrue(creates.get() < 16, creates.get() + " connections in "
                        + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) + " ms: the delay between "
                        + "consecutive refusals did not grow");
                assertTrue(creates.get() >= 3, "precondition: the client retried (" + creates.get() + ")");
            }
        }
    }
}
