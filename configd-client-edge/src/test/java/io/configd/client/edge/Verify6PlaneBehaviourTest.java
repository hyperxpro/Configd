package io.configd.client.edge;

import io.configd.client.ConfigdClientConfig;
import io.configd.client.HostileServerLimits;
import io.configd.client.RetryPolicy;
import io.configd.client.edge.session.EdgeFrameReader;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.WatchCursor;
import io.configd.store.ConfigDelta;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Verification round 6, properties 4 and 6 on the trusted-edge watch and the subscribe plane, through the real client
 * and its reader thread: an honest slow application is not mistaken for a dead peer, a peer that stops reading is
 * detected on the subscribe plane too, and an application callback that calls {@code close()} or {@code cursor()}
 * neither deadlocks nor receives anything after the close.
 */
@Timeout(90)
class Verify6PlaneBehaviourTest {

    private static final int READ_IDLE_MS = 400;

    /**
     * Property 4, trusted-edge: onNext blocks for more than three read-idle deadlines while the server keeps streaming
     * (events and WATCH_PROGRESS every 50 ms). The reader is inside onNext, so it is not reading; no read times out
     * and no write is pending, so neither deadline fires: one connection, every event, no terminal.
     */
    @Test
    void aSlowTrustedWatchApplicationIsNotMistakenForADeadPeer() throws Exception {
        int n = 30;
        CountDownLatch subscribed = new CountDownLatch(1);
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            long wid = ((EdgeFrame.WatchCreate) conn.readFrame()).watchId();
            subscribed.await(10, TimeUnit.SECONDS); // so onNext runs on the reader thread, not in subscribe()
            conn.send(new EdgeFrame.WatchCreated(wid, List.of(new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL))),
                    EdgeFrameCodec.EDGE_WIRE_VERSION_V2);
            Thread.ofVirtual().start(() -> {
                try {
                    conn.parkUntilClosed(); // an honest server keeps reading acks
                } catch (IOException ignored) {
                    // closed
                }
            });
            for (long s = 1; s <= n; s++) {
                conn.send(new EdgeFrame.WatchEvent(wid, 0, s, 1L, List.of(EdgeFrame.WatchChange.put("/k",
                        ("v" + s).getBytes(StandardCharsets.UTF_8)))), EdgeFrameCodec.EDGE_WIRE_VERSION_V2);
                conn.send(new EdgeFrame.WatchProgress(wid, WatchCursor.of(0, s), 1L), EdgeFrameCodec.EDGE_WIRE_VERSION_V2);
                Thread.sleep(50); // the server's pace, not a test synchronisation
            }
            Thread.sleep(60_000);
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port()))) {
                Watch watch = client.watch(WatchTarget.key("/k"), WatchOptions.defaults());
                List<WatchEvent> got = new CopyOnWriteArrayList<>();
                subscribe(watch, e -> {
                    got.add(e);
                    if (e.s() == 1) {
                        sleepQuietly(4 * READ_IDLE_MS); // the application is slow, not dead
                    }
                });
                subscribed.countDown();
                await("every event delivered", () -> got.size() == n || watch.terminalFuture().isDone());
                assertEquals(n, got.size(), "events: " + got);
                assertEquals(1, server.connectionCount(), "a slow application caused a reconnect");
                assertTrue(!watch.terminalFuture().isDone());
            }
        }
    }

    /** Property 4, subscribe plane: the same slow application on a Subscription. */
    @Test
    void aSlowSubscriptionApplicationIsNotMistakenForADeadPeer() throws Exception {
        int n = 30;
        CountDownLatch subscribed = new CountDownLatch(1);
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            conn.readFrame();
            subscribed.await(10, TimeUnit.SECONDS); // a Subscription streams only to a subscriber already attached
            conn.send(new EdgeFrame.SubscribeOk(0, EdgeFrame.Mode.TAIL));
            Thread.ofVirtual().start(() -> {
                try {
                    conn.parkUntilClosed();
                } catch (IOException ignored) {
                    // closed
                }
            });
            for (long s = 1; s <= n; s++) {
                conn.send(StreamFixtures.notify(s, 1L, StreamFixtures.unsignedPut(s - 1, s, "/k", "v" + s)));
                conn.send(new EdgeFrame.Heartbeat(s, 1L));
                Thread.sleep(50);
            }
            Thread.sleep(60_000);
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port()))) {
                Subscription sub = client.subscribeFullStore(SubscribeOptions.defaults());
                AtomicInteger got = new AtomicInteger();
                sub.subscribe(subscriber(c -> {
                    if (got.incrementAndGet() == 1) {
                        sleepQuietly(4 * READ_IDLE_MS);
                    }
                }, null));
                subscribed.countDown();
                await("every change delivered", () -> got.get() == n);
                assertEquals(1, server.connectionCount(), "a slow application caused a reconnect");
                assertEquals(n, sub.cursor());
            }
        }
    }

    /**
     * Property 4, subscribe plane: a relay that keeps forwarding the server's stream but stops reading the client's.
     * Every NOTIFY the Subscription applies is acknowledged, so its CURSOR_ACK writes fill both socket buffers; the
     * write that then blocks fails the connection after the read-idle deadline and the client reconnects.
     */
    @Test
    void aRelayThatStopsReadingASubscriptionIsDetected() throws Exception {
        try (ServerSocket listener = new ServerSocket()) {
            listener.setReceiveBufferSize(2048);
            listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 4);
            AtomicInteger accepted = new AtomicInteger();
            AtomicLong sent = new AtomicLong();
            Thread.ofVirtual().start(() -> {
                while (true) {
                    Socket s;
                    try {
                        s = listener.accept();
                    } catch (IOException closed) {
                        return;
                    }
                    int index = accepted.incrementAndGet();
                    Thread.ofVirtual().start(() -> stalledRelay(s, index, accepted, sent));
                }
            });
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(listener.getLocalPort()))) {
                client.subscribeFullStore(SubscribeOptions.defaults());
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                while (accepted.get() < 2 && System.nanoTime() < deadline) {
                    Thread.sleep(20);
                }
                assertTrue(accepted.get() >= 2, "a relay that stopped reading was never detected; it sent "
                        + sent.get() + " NOTIFYs and the client is still on connection 1 (" + client.state() + ")");
            }
        }
    }

    /** Reads the SUBSCRIBE, then never reads again, streaming NOTIFYs until the client comes back. */
    private static void stalledRelay(Socket s, int index, AtomicInteger accepted, AtomicLong sent) {
        try (s) {
            DataInputStream in = new DataInputStream(s.getInputStream());
            EdgeFrameReader.readFrame(in, null, EdgeFrameCodec.MAX_EDGE_FRAME_SIZE);
            OutputStream out = s.getOutputStream();
            out.write(EdgeFrameCodec.encode(new EdgeFrame.SubscribeOk(0, EdgeFrame.Mode.TAIL)));
            if (index > 1) {
                Thread.sleep(60_000);
                return;
            }
            for (long seq = 1; accepted.get() == index && seq < 2_000_000; seq++) {
                ConfigDelta d = StreamFixtures.unsignedPut(seq - 1, seq, "/k", "v");
                out.write(EdgeFrameCodec.encode(StreamFixtures.notify(seq, 1L, d)));
                sent.set(seq);
            }
        } catch (IOException | InterruptedException ended) {
            // the client gave up on this connection
        }
    }

    /** Property 6, trusted-edge: close() and cursor() from inside onNext return promptly; nothing follows. */
    @Test
    void aTrustedWatchClosedFromOnNextReturnsAndDeliversNothingMore() throws Exception {
        CountDownLatch subscribed = new CountDownLatch(1);
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            long wid = ((EdgeFrame.WatchCreate) conn.readFrame()).watchId();
            subscribed.await(10, TimeUnit.SECONDS);
            conn.send(new EdgeFrame.WatchCreated(wid, List.of(new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL))),
                    EdgeFrameCodec.EDGE_WIRE_VERSION_V2);
            for (long s = 1; s <= 5; s++) {
                conn.send(new EdgeFrame.WatchEvent(wid, 0, s, 1L, List.of(EdgeFrame.WatchChange.put("/k",
                        ("v" + s).getBytes(StandardCharsets.UTF_8)))), EdgeFrameCodec.EDGE_WIRE_VERSION_V2);
            }
            conn.parkUntilClosed();
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port()))) {
                Watch watch = client.watch(WatchTarget.key("/k"), WatchOptions.defaults());
                List<Long> got = new CopyOnWriteArrayList<>();
                AtomicLong closeMs = new AtomicLong(-1);
                AtomicReference<WatchCursor> inside = new AtomicReference<>();
                subscribe(watch, e -> {
                    got.add(e.s());
                    inside.set(watch.cursor());
                    long t = System.nanoTime();
                    watch.close();
                    closeMs.compareAndSet(-1, (System.nanoTime() - t) / 1_000_000);
                });
                subscribed.countDown();
                await("onNext closed the watch", () -> closeMs.get() >= 0);
                Thread.sleep(300); // anything still in flight would be delivered by now
                assertTrue(closeMs.get() < 1_000, "close() from onNext took " + closeMs.get() + " ms");
                assertEquals(List.of(1L), got, "events delivered after the application closed the watch");
                assertTrue(inside.get() != null);
                assertTrue(watch.terminalFuture().isDone() && !watch.terminalFuture().isCompletedExceptionally());
            }
        }
    }

    /** Property 6, subscribe plane: close() and cursor() from inside onNext return promptly; nothing follows. */
    @Test
    void aSubscriptionClosedFromOnNextReturnsAndDeliversNothingMore() throws Exception {
        CountDownLatch subscribed = new CountDownLatch(1);
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            conn.readFrame();
            subscribed.await(10, TimeUnit.SECONDS);
            conn.send(new EdgeFrame.SubscribeOk(0, EdgeFrame.Mode.TAIL));
            for (long s = 1; s <= 5; s++) {
                conn.send(StreamFixtures.notify(s, 1L, StreamFixtures.unsignedPut(s - 1, s, "/k", "v" + s)));
            }
            conn.parkUntilClosed();
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port()))) {
                Subscription sub = client.subscribeFullStore(SubscribeOptions.defaults());
                List<Long> got = new CopyOnWriteArrayList<>();
                AtomicLong closeMs = new AtomicLong(-1);
                sub.subscribe(subscriber(c -> {
                    got.add(c.version());
                    sub.cursor();
                    long t = System.nanoTime();
                    sub.close();
                    closeMs.compareAndSet(-1, (System.nanoTime() - t) / 1_000_000);
                }, null));
                subscribed.countDown();
                await("onNext closed the subscription", () -> closeMs.get() >= 0);
                Thread.sleep(300);
                assertTrue(closeMs.get() < 1_000, "close() from onNext took " + closeMs.get() + " ms");
                assertEquals(List.of(1L), got, "changes delivered after the application closed the subscription");
                assertEquals(1, server.connectionCount(), "a closed subscription reconnected");
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------

    private static ConfigdClientConfig config(int port) {
        HostileServerLimits d = HostileServerLimits.defaults();
        return ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", port)
                .allowPlaintext(true)
                .trustUnverified()
                .retryPolicy(new RetryPolicy(Duration.ofMillis(5), Duration.ofMillis(50), 5))
                .limits(new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                        READ_IDLE_MS, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks()))
                .build();
    }

    private static void subscribe(Watch watch, Consumer<WatchEvent> onNext) {
        watch.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(WatchEvent item) {
                onNext.accept(item);
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onComplete() {
            }
        });
    }

    private static <T> Flow.Subscriber<T> subscriber(Consumer<T> onNext, AtomicReference<Throwable> error) {
        return new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(T item) {
                onNext.accept(item);
            }

            @Override
            public void onError(Throwable t) {
                if (error != null) {
                    error.set(t);
                }
            }

            @Override
            public void onComplete() {
            }
        };
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void await(String description, BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            sleepQuietly(10);
        }
        fail("timed out awaiting: " + description);
    }
}
