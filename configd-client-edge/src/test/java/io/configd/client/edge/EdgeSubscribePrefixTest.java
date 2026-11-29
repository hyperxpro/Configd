package io.configd.client.edge;

import io.configd.client.ConfigdClientConfig;
import io.configd.client.HostileServerLimits;
import io.configd.client.RetryPolicy;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.store.ConfigMutation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A prefix subscription stores and streams only the keys under its prefixes, whatever the server sends: a classic
 * session receives the whole chain and the whole-store snapshot, so the client does the filtering.
 */
@Timeout(60)
class EdgeSubscribePrefixTest {

    @Test
    void theStreamOfAPrefixSubscriptionCarriesOnlyItsKeys() throws Exception {
        KeyPair leader = StreamFixtures.ed25519();
        CountDownLatch ready = new CountDownLatch(1);
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            conn.readFrame();
            ready.await(10, TimeUnit.SECONDS);
            conn.send(new EdgeFrame.SubscribeOk(0L, EdgeFrame.Mode.TAIL));
            conn.send(StreamFixtures.notify(1, 100, StreamFixtures.signed(leader, 0, 1, 1, List.of(
                    put("app/a", "1"), put("other/x", "leak")))));
            conn.send(StreamFixtures.notify(2, 100, StreamFixtures.signed(leader, 1, 2, 2, List.of(
                    new ConfigMutation.Delete("other/x"), put("app/b", "2")))));
            conn.parkUntilClosed();
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port(), leader))) {
                Subscription sub = client.subscribePrefixes(List.of("app/"), SubscribeOptions.defaults());
                EdgeSubscribeBaseTest.Mirror app = EdgeSubscribeBaseTest.Mirror.subscribe(sub);
                ready.countDown();

                await("both deltas applied", () -> sub.view().currentVersion() == 2);
                await("the stream caught up", () -> app.received.size() >= 2);
                assertTrue(app.received.stream().allMatch(c -> c.key().startsWith("app/")),
                        "only keys under the prefix reach the stream: " + app.received);
                app.assertMirrors(sub);
            }
        }
    }

    @Test
    void aSnapshotIsStoredAndStreamedOnlyForTheSubscriptionsPrefixes() throws Exception {
        KeyPair leader = StreamFixtures.ed25519();
        CountDownLatch ready = new CountDownLatch(1);
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            conn.readFrame();
            ready.await(10, TimeUnit.SECONDS);
            conn.send(new EdgeFrame.SubscribeOk(5L, EdgeFrame.Mode.SNAPSHOT_FIRST));
            for (EdgeFrame f : StreamFixtures.snapshotFrames(5, StreamFixtures.entries(
                    "app/a", "1", "flags/on", "y", "other/x", "leak", "secure/k", "s"), 16)) {
                conn.send(f);
            }
            conn.parkUntilClosed();
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port(), leader))) {
                Subscription sub = client.subscribePrefixes(List.of("app/", "flags/"), SubscribeOptions.defaults());
                EdgeSubscribeBaseTest.Mirror app = EdgeSubscribeBaseTest.Mirror.subscribe(sub);
                ready.countDown();

                assertEquals(5L, sub.awaitHydrated(Duration.ofSeconds(10)));
                assertEquals(2, sub.view().size(), "the view stores only the covered keys of the snapshot");
                assertTrue(sub.view().get("other/x").isEmpty() && sub.view().get("secure/k").isEmpty());
                await("the base reached the stream", () -> app.received.stream().anyMatch(ConfigChange::isBase));
                assertEquals(Map.of("app/a", "1", "flags/on", "y"), app.naiveStrings());
                app.assertMirrors(sub);
            }
        }
    }

    @Test
    void notificationsWithNoCoveredKeyStillAdvanceTheAck() throws Exception {
        KeyPair leader = StreamFixtures.ed25519();
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            conn.readFrame();
            conn.send(new EdgeFrame.SubscribeOk(0L, EdgeFrame.Mode.TAIL));
            conn.send(StreamFixtures.notify(1, 100, StreamFixtures.signedPut(leader, 0, 1, 1, "app/a", "1")));
            for (long v = 2; v <= 4; v++) {
                conn.send(StreamFixtures.notify(v, 100, StreamFixtures.signedPut(leader, v - 1, v, v, "other/" + v, "x")));
            }
            conn.parkUntilClosed();
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port(), leader))) {
                Subscription sub = client.subscribePrefixes(List.of("app/"), SubscribeOptions.defaults());
                EdgeSubscribeBaseTest.Mirror app = EdgeSubscribeBaseTest.Mirror.subscribe(sub);
                await("the client acked past the out-of-prefix notifications", () -> server.received().stream()
                        .anyMatch(f -> f instanceof EdgeFrame.CursorAck ack && ack.seq() == 4L));
                app.assertMirrors(sub);
            }
        }
    }

    private static ConfigMutation put(String key, String value) {
        return new ConfigMutation.Put(key, value.getBytes(StandardCharsets.UTF_8));
    }

    private static ConfigdClientConfig config(int port, KeyPair leader) {
        HostileServerLimits d = HostileServerLimits.defaults();
        return ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", port)
                .allowPlaintext(true)
                .verifyWith(leader.getPublic())
                .retryPolicy(new RetryPolicy(Duration.ofMillis(5), Duration.ofMillis(50), 5))
                .limits(new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                        30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks()))
                .build();
    }

    private static void await(String description, BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        fail("timed out awaiting: " + description);
    }
}
