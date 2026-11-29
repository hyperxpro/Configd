package io.configd.client.edge;

import io.configd.client.ConfigdClientConfig;
import io.configd.client.HostileServerLimits;
import io.configd.client.RetryPolicy;
import io.configd.distribution.wire.EdgeFrame;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.KeyPair;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

/** RFC 06 F6-6b: every hydration snapshot reaches the subscription's stream as a replacement of its state. */
@Timeout(30)
class ClauseSubscribeBaseTest {

    @Test
    @Tag("clause:F6-6b")
    void aReBootstrapToAnEmptySnapshotDeletesEveryKeyAndClosesWithBase() throws Exception {
        KeyPair leader = StreamFixtures.ed25519();
        CountDownLatch ready = new CountDownLatch(1);
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            conn.readFrame();
            if (conn.index == 1) {
                ready.await(10, TimeUnit.SECONDS);
                conn.send(new EdgeFrame.SubscribeOk(2L, EdgeFrame.Mode.TAIL));
                conn.send(StreamFixtures.notify(1, 100, StreamFixtures.signedPut(leader, 0, 1, 1, "acl/alice", "allow")));
                conn.send(StreamFixtures.notify(2, 100, StreamFixtures.signedPut(leader, 1, 2, 2, "creds/svc", "k")));
                // 2 -> 4 never arrives: a gap, so the client re-bootstraps from a snapshot.
                conn.send(StreamFixtures.notify(5, 100, StreamFixtures.signedPut(leader, 4, 5, 5, "x", "y")));
                conn.parkUntilClosed();
                return;
            }
            conn.send(new EdgeFrame.SubscribeOk(5L, EdgeFrame.Mode.SNAPSHOT_FIRST));
            for (EdgeFrame f : StreamFixtures.snapshotFrames(5, Map.of(), 16)) {
                conn.send(f);
            }
            conn.parkUntilClosed();
        })) {
            ConfigdClientConfig config = ConfigdClientConfig.builder()
                    .endpoint("127.0.0.1", server.port())
                    .allowPlaintext(true)
                    .verifyWith(leader.getPublic())
                    .retryPolicy(new RetryPolicy(Duration.ofMillis(5), Duration.ofMillis(50), 5))
                    .limits(longIdle())
                    .build();
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config)) {
                Subscription sub = client.subscribeFullStore(SubscribeOptions.defaults());
                List<ConfigChange> stream = new CopyOnWriteArrayList<>();
                sub.subscribe(new Flow.Subscriber<>() {
                    @Override
                    public void onSubscribe(Flow.Subscription s) {
                        s.request(Long.MAX_VALUE);
                    }

                    @Override
                    public void onNext(ConfigChange item) {
                        stream.add(item);
                    }

                    @Override
                    public void onError(Throwable t) {
                    }

                    @Override
                    public void onComplete() {
                    }
                });
                ready.countDown();

                await("the base is delivered", () -> stream.size() >= 5);
                assertEquals(0, sub.view().size(), "the view holds the empty snapshot");
                assertEquals(List.of("acl/alice", "creds/svc"),
                        stream.subList(2, 4).stream().filter(ConfigChange::isDelete).map(ConfigChange::key).sorted()
                                .toList(),
                        "each key the view held is deleted on the stream: " + stream);
                assertEquals(ConfigChange.base(5), stream.get(4), "an empty snapshot still closes with BASE: " + stream);
                assertEquals(5, stream.size(), "nothing else is delivered: " + stream);
            }
        }
    }

    private static HostileServerLimits longIdle() {
        HostileServerLimits d = HostileServerLimits.defaults();
        return new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks());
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
