package io.configd.client.edge;

import io.configd.client.ConfigdClientConfig;
import io.configd.client.HostileServerLimits;
import io.configd.client.RetryPolicy;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.WatchCursor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Verification round 7, finding V7-1 (HIGH, CONFIRMED): a watch on a shared connection silently loses every commit
 * made while its connection was down, deletes included, and {@link Watch#cursor()} then reports a position whose
 * events the application never received.
 *
 * <p><b>Clauses.</b> RFC 02 W6-1 ("No silent gap within the window ... never a silent skip"; "A driver MUST make a
 * position durable, and report it as the watch's cursor, only once it has handed the application every event up to
 * it"), W2-6 (resumable with no-missed-events), and W3-4a ("from-now is the absence of a position: the empty vector of
 * a fresh watch that has not been created yet ... It is never ... reported as the watch's cursor once the watch has
 * been created"). W8-6a gives the driver a lossless path on a shared connection: "a base is not a resume, so a
 * subsequent watch that sets {@code with_initial_snapshot} still gets one ... A from-now watch that its driver
 * re-bootstraps on its shared connection ... therefore gets the base W5-10a requires."
 *
 * <p><b>Scenario.</b> Two from-now watches share one connection ({@code shareConnectionOf}). Both are created and
 * receive commit {@code S=1} ({@code /a/k = 1}). The connection drops. While it is down the shard commits {@code S=2}
 * ({@code DELETE /a/k}). The client reconnects and re-creates both watches; the server (answering exactly as
 * {@code FanOutConnectionDriver} does: a from-now create is {@code TAIL} at the shard's latest, a create with
 * {@code with_initial_snapshot} on a shard that holds data is {@code SNAPSHOT_FIRST} plus a base, a cursor resumes after
 * it) then streams {@code S=3} ({@code /a/j = 3}).
 *
 * <p><b>Consequence.</b> {@code WatchSession.onConnected} re-sends a created shared watch as from-now without
 * {@code with_initial_snapshot} ({@code resetCursorOnConnect}), so the server answers TAIL at 2 and the delete at
 * {@code S=2} is never delivered, nor is a base that would replace it. Both applications keep {@code /a/k = 1}
 * forever, a deleted value that stays live (a revoked credential that is never revoked), and {@code Watch.cursor()}
 * reports {@code S=3} for a shard whose {@code S=2} the application never saw. The host watch had full resume as a
 * dedicated from-now watch (a dedicated watch resumes from its cursor: see the untagged control
 * {@code Verify7TrustedWatchPropertyTest#aDedicatedFromNowWatchLosesNothingAcrossAReconnect}); sharing its connection
 * silently takes that away.
 *
 * <p><b>Fix direction.</b> On a reconnect of a shared connection, re-create every already-created shared watch with
 * {@code with_initial_snapshot} (keeping its positions as floors, as a dedicated re-bootstrap does), so each gets a
 * base that replaces its shards (W8-6a); or end such a watch visibly instead of resuming it from-now.
 *
 * <p><b>Fixed.</b> A shared watch asks for its bases again on every reconnect after it was created, keeping its
 * positions as floors and its cursor until the bases land.
 */
@Timeout(60)
class Verify7SharedWatchReconnectFindingTest {

    @Test
    void sharedFromNowWatchesReceiveTheDeleteMadeWhileTheirConnectionWasDown() throws Exception {
        List<EdgeFrame.WatchCreate> secondConnectionCreates = new CopyOnWriteArrayList<>();
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            if (conn.index == 1) {
                long w1 = readCreate(conn).watchId();
                send(conn, new EdgeFrame.WatchCreated(w1, List.of(new EdgeFrame.ShardMode(0, 0L, EdgeFrame.Mode.TAIL))));
                long w2 = readCreate(conn).watchId();
                send(conn, new EdgeFrame.WatchCreated(w2, List.of(new EdgeFrame.ShardMode(0, 0L, EdgeFrame.Mode.TAIL))));
                send(conn, event(w1, 1, "/a/k", "1"));
                send(conn, event(w2, 1, "/a/k", "1"));
                readUntilAck(conn, 1L);
                return; // the connection drops; S=2 (DELETE /a/k) commits while it is down
            }
            // Second connection: the store is at S=2 with /a/k deleted. Answer each create as the real driver does.
            for (int i = 0; i < 2; i++) {
                EdgeFrame.WatchCreate c = readCreate(conn);
                secondConnectionCreates.add(c);
                answer(conn, c);
            }
            // S=3 commits after both are created.
            for (EdgeFrame.WatchCreate c : secondConnectionCreates) {
                send(conn, event(c.watchId(), 3, "/a/j", "3"));
            }
            conn.parkUntilClosed();
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port()))) {
                Watch host = client.watch(WatchTarget.prefix("/a/"), WatchOptions.defaults());
                App hostApp = subscribe(host);
                host.awaitCreated(Duration.ofSeconds(10));
                Watch sibling = client.watch(WatchTarget.prefix("/a/"),
                        WatchOptions.defaults().shareConnectionOf(host));
                App siblingApp = subscribe(sibling);
                sibling.awaitCreated(Duration.ofSeconds(10));

                await("both watches re-created and given S=3", () -> hostApp.sawS3() && siblingApp.sawS3());

                // The truth at S=3: /a/k was deleted at S=2, /a/j put at S=3.
                Map<String, String> truth = Map.of("/a/j", "3");
                assertEquals(truth, hostApp.state, "the host watch on the shared connection lost the DELETE at S=2 "
                        + "committed while its connection was down; re-created as "
                        + describe(secondConnectionCreates.get(0)));
                assertEquals(truth, siblingApp.state, "the sibling watch lost the DELETE at S=2; re-created as "
                        + describe(secondConnectionCreates.get(1)));
            }
        }
    }

    /** {@code FanOutConnectionDriver}'s answer for a store at S=2 holding nothing under /a/ (k deleted at 2). */
    private static void answer(MockEdgeServer.Conn conn, EdgeFrame.WatchCreate c) throws IOException {
        long id = c.watchId();
        long resume = c.cursor().components().stream().filter(x -> x.gid() == 0).mapToLong(WatchCursor.Component::s)
                .findFirst().orElse(0L);
        if (c.withInitialSnapshot()) {
            send(conn, new EdgeFrame.WatchCreated(id, List.of(new EdgeFrame.ShardMode(0, 2L,
                    EdgeFrame.Mode.SNAPSHOT_FIRST))));
            for (EdgeFrame f : StreamFixtures.watchSnapshotFrames(id, 0, 2L, Map.of(), 64)) {
                send(conn, f);
            }
        } else if (resume > 0) {
            send(conn, new EdgeFrame.WatchCreated(id, List.of(new EdgeFrame.ShardMode(0, 2L, EdgeFrame.Mode.TAIL))));
            for (long s = resume + 1; s <= 2; s++) {
                send(conn, new EdgeFrame.WatchEvent(id, 0, s, 1_000L + s, List.of(EdgeFrame.WatchChange.delete("/a/k"))));
            }
        } else {
            send(conn, new EdgeFrame.WatchCreated(id, List.of(new EdgeFrame.ShardMode(0, 2L, EdgeFrame.Mode.TAIL))));
        }
    }

    static String describe(EdgeFrame.WatchCreate c) {
        return "WATCH_CREATE(cursor=" + c.cursor().components() + (c.withInitialSnapshot() ? ", with_initial_snapshot"
                : ", no with_initial_snapshot") + ")";
    }

    static EdgeFrame.WatchCreate readCreate(MockEdgeServer.Conn conn) throws IOException {
        while (true) {
            EdgeFrame f = conn.readFrame();
            if (f == null) {
                throw new IOException("client closed before WATCH_CREATE");
            }
            if (f instanceof EdgeFrame.WatchCreate c) {
                return c;
            }
        }
    }

    static void readUntilAck(MockEdgeServer.Conn conn, long seq) throws IOException {
        while (true) {
            EdgeFrame f = conn.readFrame();
            if (f == null || (f instanceof EdgeFrame.CursorAck a && a.seq() >= seq)) {
                return;
            }
        }
    }

    static EdgeFrame.WatchEvent event(long id, long s, String key, String value) {
        return new EdgeFrame.WatchEvent(id, 0, s, 1_000L + s,
                List.of(EdgeFrame.WatchChange.put(key, value.getBytes(StandardCharsets.UTF_8))));
    }

    static void send(MockEdgeServer.Conn conn, EdgeFrame f) throws IOException {
        conn.send(f, EdgeFrameCodec.EDGE_WIRE_VERSION_V2);
    }

    /** An application that keeps its state only from the watch, as WatchEvent documents. */
    static final class App implements Flow.Subscriber<WatchEvent> {
        final Map<String, String> state = java.util.Collections.synchronizedMap(new TreeMap<>());
        final List<WatchEvent> events = new CopyOnWriteArrayList<>();

        @Override
        public void onSubscribe(Flow.Subscription s) {
            s.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(WatchEvent e) {
            events.add(e);
            if (e.isBase()) {
                state.clear(); // one shard (gid 0): the base replaces everything held from it
            }
            for (ConfigChange c : e.changes()) {
                if (c.isDelete()) {
                    state.remove(c.key());
                } else {
                    state.put(c.key(), new String(c.value(), StandardCharsets.UTF_8));
                }
            }
        }

        boolean sawS3() {
            return events.stream().anyMatch(e -> e.s() == 3);
        }

        @Override
        public void onError(Throwable t) {
        }

        @Override
        public void onComplete() {
        }
    }

    static App subscribe(Watch w) {
        App a = new App();
        w.subscribe(a);
        return a;
    }

    static ConfigdClientConfig config(int port) {
        HostileServerLimits d = HostileServerLimits.defaults();
        return ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", port)
                .allowPlaintext(true)
                .trustUnverified()
                .retryPolicy(new RetryPolicy(Duration.ofMillis(5), Duration.ofMillis(50), 20))
                .limits(new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                        30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks()))
                .build();
    }

    static void await(String what, BooleanSupplier cond) {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (System.nanoTime() < deadline) {
            if (cond.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        fail("timed out awaiting: " + what);
    }
}
