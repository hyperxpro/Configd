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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RFC 02 W3-4a and RFC 06 F10-1f: a base or snapshot refused for being below what the client already holds is retried
 * until a serving node has caught up, backing off up to the retry policy's maximum delay with jitter, and never counts
 * toward giving up. Here the policy allows two attempts and the serving node refuses twenty connections before it has
 * caught up. The properties checked: the client never gives up; it backs off (twenty connections back to back take
 * milliseconds, so the refusals taking a second or more shows a real delay); and the delay stays bounded by the
 * policy's maximum (an exponential delay that kept doubling past it would leave gaps of minutes). The time bounds are
 * loose on purpose: a loaded machine only slows connections, and neither bound is close to the expected time. They
 * do not show that the delay grows (a delay stuck at its first step can pass them on a loaded machine): that is
 * {@code Verify9LaggingBackoffGrowthTest}, and the count's reset is {@code LaggingRefusalCountTest}.
 */
@Timeout(300)
class LaggingReplicaBackoffTest {

    private static final int REFUSALS = 20;
    /** Base 20 ms, maximum 400 ms: twenty refusals sleep about 3.3 s on average, and at most 6.6 s. */
    private static final RetryPolicy POLICY = new RetryPolicy(Duration.ofMillis(20), Duration.ofMillis(400), 2);
    /** About five standard deviations below the average sleep of the twenty refusals. */
    private static final long MIN_TOTAL_MILLIS = 1_000;
    /**
     * A gap between two connections is one delay, at most 400 ms, plus a refused connection's own work. Doubling past
     * the maximum would make the last gaps about 20 ms * 2^19, over two hours.
     */
    private static final long MAX_GAP_MILLIS = 15_000;
    private static final long DEADLINE_SECONDS = 180;

    @Test
    void aResumedWatchRetriesALaggingReplicaAtABoundedBackoffWithoutGivingUp() throws Exception {
        KeyPair leader = StreamFixtures.ed25519();
        Map<Integer, Long> arrivals = new ConcurrentHashMap<>();
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            EdgeFrame f;
            while ((f = conn.readFrame()) != null && !(f instanceof EdgeFrame.WatchCreate)) {
                // wait for the WATCH_CREATE
            }
            if (f == null) {
                return;
            }
            long id = ((EdgeFrame.WatchCreate) f).watchId();
            arrivals.put(conn.index, System.nanoTime());
            long seq = conn.index > REFUSALS ? 12L : 5L;
            byte v2 = EdgeFrameCodec.EDGE_WIRE_VERSION_V2;
            conn.send(new EdgeFrame.WatchCreated(id, List.of(new EdgeFrame.ShardMode(0, seq,
                    EdgeFrame.Mode.SNAPSHOT_FIRST))), v2);
            for (EdgeFrame frame : StreamFixtures.watchSnapshotFrames(id, 0, seq, Map.of("/w/k", "v" + seq), 64)) {
                conn.send(frame, v2);
            }
            conn.parkUntilClosed();
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port(), leader,
                    new InMemoryCursorStore()))) {
                // Resumed at 10 and asking for its initial state: a base at 5 is below the resumed position.
                Watch watch = client.watch(WatchTarget.prefix("/w/").with(WatchTarget.Flag.WITH_INITIAL_SNAPSHOT),
                        WatchOptions.defaults().resume(new WatchCursor(WatchCursor.INITIAL_TOPOLOGY_EPOCH,
                                List.of(new WatchCursor.Component(0, 10L)))));
                List<WatchEvent> got = new CopyOnWriteArrayList<>();
                watch.subscribe(collector(got));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(DEADLINE_SECONDS);
                while (System.nanoTime() < deadline && got.isEmpty() && !watch.terminalFuture().isDone()) {
                    Thread.sleep(20);
                }
                assertFalse(watch.terminalFuture().isDone(), "the watch ended after " + server.connectionCount()
                        + " connections: " + watch.terminalFuture());
                assertEquals(1, got.size(), "only the caught-up base: " + got);
                assertEquals(12L, got.get(0).s());
                assertBackoff(arrivals);
            }
        }
    }

    @Test
    void aRestartedSubscriptionRetriesALaggingReplicaAtABoundedBackoffWithoutGivingUp() throws Exception {
        KeyPair leader = StreamFixtures.ed25519();
        InMemoryCursorStore store = new InMemoryCursorStore();
        store.save("sub:full", new WatchCursor(WatchCursor.INITIAL_TOPOLOGY_EPOCH,
                List.of(new WatchCursor.Component(0, 10L)))); // the floor the previous process persisted
        Map<Integer, Long> arrivals = new ConcurrentHashMap<>();
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            EdgeFrame f;
            while ((f = conn.readFrame()) != null && !(f instanceof EdgeFrame.Subscribe)) {
                // wait for the SUBSCRIBE
            }
            if (f == null) {
                return;
            }
            arrivals.put(conn.index, System.nanoTime());
            long seq = conn.index > REFUSALS ? 12L : 5L;
            conn.send(new EdgeFrame.SubscribeOk(seq, EdgeFrame.Mode.SNAPSHOT_FIRST));
            for (EdgeFrame frame : StreamFixtures.snapshotFrames(seq, Map.of("/k", "v" + seq), 64)) {
                conn.send(frame);
            }
            conn.parkUntilClosed();
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port(), leader, store))) {
                Subscription sub = client.subscribeFullStore(SubscribeOptions.defaults());
                long hydratedAt = sub.awaitHydrated(Duration.ofSeconds(DEADLINE_SECONDS));
                assertFalse(client.terminalFuture().isDone(), "the client gave up: " + client.terminalFuture());
                assertEquals(12L, hydratedAt);
                assertEquals(REFUSALS + 1, server.connectionCount());
                assertBackoff(arrivals);
            }
        }
    }

    private static void assertBackoff(Map<Integer, Long> arrivals) {
        assertTrue(arrivals.keySet().containsAll(java.util.stream.IntStream.rangeClosed(1, REFUSALS + 1).boxed()
                .toList()), "every connection reached the server: " + arrivals.keySet());
        long totalMillis = TimeUnit.NANOSECONDS.toMillis(arrivals.get(REFUSALS + 1) - arrivals.get(1));
        assertTrue(totalMillis >= MIN_TOTAL_MILLIS, REFUSALS + " refusals took " + totalMillis
                + " ms: no backoff between them");
        for (int i = 2; i <= REFUSALS + 1; i++) {
            long gapMillis = TimeUnit.NANOSECONDS.toMillis(arrivals.get(i) - arrivals.get(i - 1));
            assertTrue(gapMillis <= MAX_GAP_MILLIS, "connection " + i + " came " + gapMillis + " ms after the one "
                    + "before: the delay grew past the policy's maximum");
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
