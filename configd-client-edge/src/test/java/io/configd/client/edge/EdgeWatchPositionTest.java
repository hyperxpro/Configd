package io.configd.client.edge;

import io.configd.client.ConfigdClientConfig;
import io.configd.client.HostileServerLimits;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.RetryPolicy;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.ErrorCode;
import io.configd.distribution.wire.WatchCursor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The trusted-edge watch's position (RFC 02 W3-4a, W6-1, W8-4a rule 10): what it persists and reports as
 * {@link Watch#cursor()}, and what a reconnect resumes from, against a scripted edge.
 */
@Timeout(30)
class EdgeWatchPositionTest {

    /** W3-4a: a shard the watch holds at position 0 is resumed by asking for its base, never as from-now. */
    @Test
    void aReconnectOfAShardAtPositionZeroAsksForItsBase() throws Exception {
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            long wid = ((EdgeFrame.WatchCreate) conn.readFrame()).watchId();
            w(conn, new EdgeFrame.WatchCreated(wid, List.of(new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL))));
            if (conn.index == 1) {
                return; // the connection drops with the shard's first commit in flight
            }
            conn.parkUntilClosed();
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port(), null))) {
                Watch watch = client.watch(WatchTarget.key("/k"), WatchOptions.defaults());
                watch.awaitCreated(Duration.ofSeconds(10));
                await("re-created", () -> creates(server).size() >= 2);
                EdgeFrame.WatchCreate first = creates(server).get(0);
                EdgeFrame.WatchCreate second = creates(server).get(1);
                assertTrue(first.cursor().isFromNow() && !first.withInitialSnapshot(), "a from-now watch");
                assertTrue(second.cursor().isFromNow() && second.withInitialSnapshot(),
                        "shard 0 was at position 0, so the reconnect asks for its base: " + second);
            }
        }
    }

    /** W8-4a rule 10 on the trusted path: while the re-bootstrap's base is owed, the reported cursor keeps 5. */
    @Test
    void theReportedCursorKeepsThePositionHeldBeforeAPendingReBootstrap() throws Exception {
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            long wid = ((EdgeFrame.WatchCreate) conn.readFrame()).watchId();
            if (conn.index == 1) {
                w(conn, new EdgeFrame.WatchCreated(wid, List.of(new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL))));
                w(conn, event(wid, 5, "v5"));
                w(conn, new EdgeFrame.WatchCanceled(wid, ErrorCode.GAP_UNRECOVERABLE, null, "too old"));
            } else {
                w(conn, new EdgeFrame.WatchCreated(wid,
                        List.of(new EdgeFrame.ShardMode(0, 9, EdgeFrame.Mode.SNAPSHOT_FIRST))));
            }
            conn.parkUntilClosed(); // the base is slow to come
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port(), null))) {
                Watch watch = client.watch(WatchTarget.key("/k"), WatchOptions.defaults());
                List<WatchEvent> got = collect(watch);
                await("commit 5 delivered", () -> got.size() >= 1);
                await("re-created for the base", () -> creates(server).size() >= 2);
                Thread.sleep(300); // the second WATCH_CREATED is handled; no base follows it
                WatchCursor reported = watch.cursor();
                assertEquals(5L, component(reported, 0), "Watch.cursor() during the pending re-bootstrap is "
                        + reported + "; resuming from a from-now 0 would skip every commit after 5");
            }
        }
    }

    /** W6-1: a position is durable only once the application has every event up to it. */
    @Test
    void theCursorIsPersistedOnlyOnceTheApplicationHasTheEvent() throws Exception {
        InMemoryCursorStore store = new InMemoryCursorStore();
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            long wid = ((EdgeFrame.WatchCreate) conn.readFrame()).watchId();
            w(conn, new EdgeFrame.WatchCreated(wid, List.of(new EdgeFrame.ShardMode(0, 2, EdgeFrame.Mode.TAIL))));
            w(conn, event(wid, 3, "v3"));
            conn.parkUntilClosed();
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port(), store))) {
                Watch watch = client.watch(WatchTarget.key("/k"),
                        WatchOptions.defaults().persistUnder("k").resume(WatchCursor.of(0, 2)));
                await("the client applied commit 3 (it acked it)", () -> server.received().stream()
                        .anyMatch(f -> f instanceof EdgeFrame.CursorAck a && a.seq() == 3L));
                long durable = store.load("k").map(c -> component(c, 0)).orElse(-1L);
                assertTrue(durable < 3, "persisted at " + durable + " while the event of commit 3 is still waiting "
                        + "for the application: a crash now resumes after it");
                WatchEvent e = watch.poll(Duration.ofSeconds(5));
                assertNotNull(e);
                assertEquals(3L, e.s());
                assertEquals(3L, component(store.load("k").orElseThrow(), 0), "persisted once polled");
                assertEquals(3L, component(watch.cursor(), 0));
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------

    private static EdgeFrame.WatchEvent event(long wid, long s, String value) {
        return new EdgeFrame.WatchEvent(wid, 0, s, 1L,
                List.of(EdgeFrame.WatchChange.put("/k", value.getBytes(StandardCharsets.UTF_8))));
    }

    private static List<WatchEvent> collect(Watch watch) {
        List<WatchEvent> got = new CopyOnWriteArrayList<>();
        watch.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(WatchEvent item) {
                got.add(item);
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onComplete() {
            }
        });
        return got;
    }

    private static void w(MockEdgeServer.Conn conn, EdgeFrame frame) throws IOException {
        conn.send(frame, EdgeFrameCodec.EDGE_WIRE_VERSION_V2);
    }

    private static List<EdgeFrame.WatchCreate> creates(MockEdgeServer server) {
        return server.received().stream().filter(f -> f instanceof EdgeFrame.WatchCreate)
                .map(f -> (EdgeFrame.WatchCreate) f).toList();
    }

    private static long component(WatchCursor cursor, int gid) {
        return cursor.components().stream().filter(c -> c.gid() == gid).mapToLong(WatchCursor.Component::s)
                .findFirst().orElse(-1L);
    }

    private static ConfigdClientConfig config(int port, InMemoryCursorStore store) {
        HostileServerLimits d = HostileServerLimits.defaults();
        ConfigdClientConfig.Builder b = ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", port)
                .allowPlaintext(true)
                .trustUnverified()
                .retryPolicy(new RetryPolicy(Duration.ofMillis(5), Duration.ofMillis(50), 5))
                .limits(new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                        30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks()));
        if (store != null) {
            b.cursorStore(store);
        }
        return b.build();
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
