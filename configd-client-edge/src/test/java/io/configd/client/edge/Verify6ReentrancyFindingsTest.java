package io.configd.client.edge;

import io.configd.client.ConfigdClientConfig;
import io.configd.client.HostileServerLimits;
import io.configd.client.RetryPolicy;
import io.configd.distribution.wire.EdgeFrame;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Verification round 6, property 6 (an application callback that re-enters the client API). Fails on purpose
 * against b3cb9f1.
 */
@Tag("verify6-finding")
@Timeout(90)
class Verify6ReentrancyFindingsTest {

    /**
     * Reactive Streams 3.3 ("Subscription.request MUST place an upper bound on possible synchronous recursion between
     * Publisher and Subscriber"), RFC 06 F6-6b (the whole base reaches the stream): the canonical subscriber that asks
     * for one more item from inside onNext. Subscription.drainToSubscriber calls onNext under deliverLock, and
     * request(n) calls drainToSubscriber again on the same thread, so a base of N keys recurses N deep on the
     * connection's reader thread. With a 50 000-key store the reader thread dies of StackOverflowError (an Error, so
     * neither drainToSubscriber's nor onFrame's catch sees it): no onError, no terminal, no reconnect, and the
     * subscription silently stops part-way through its base.
     */
    @Test
    void aSubscriberThatRequestsFromOnNextReceivesAWholeLargeBase() throws Exception {
        int n = 50_000;
        Map<String, String> entries = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            entries.put("/k/" + i, "v");
        }
        List<EdgeFrame> snapshot = StreamFixtures.snapshotFrames(1, entries, 1 << 20);
        CountDownLatch subscribed = new CountDownLatch(1);
        AtomicReference<String> readerDied = new AtomicReference<>();
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> readerDied.compareAndSet(null, t.getName() + ": " + e));
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            conn.readFrame();
            subscribed.await(10, TimeUnit.SECONDS);
            conn.send(new EdgeFrame.SubscribeOk(1, EdgeFrame.Mode.SNAPSHOT_FIRST));
            for (EdgeFrame f : snapshot) {
                conn.send(f);
            }
            conn.parkUntilClosed();
        })) {
            HostileServerLimits d = HostileServerLimits.defaults();
            ConfigdClientConfig config = ConfigdClientConfig.builder()
                    .endpoint("127.0.0.1", server.port())
                    .allowPlaintext(true)
                    .trustUnverified()
                    .retryPolicy(new RetryPolicy(Duration.ofMillis(5), Duration.ofMillis(50), 5))
                    .limits(new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                            60_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks()))
                    .build();
            AtomicInteger received = new AtomicInteger();
            AtomicReference<Throwable> error = new AtomicReference<>();
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config)) {
                Subscription sub = client.subscribeFullStore(SubscribeOptions.defaults());
                sub.subscribe(new Flow.Subscriber<>() {
                    private Flow.Subscription s;

                    @Override
                    public void onSubscribe(Flow.Subscription s) {
                        this.s = s;
                        s.request(1);
                    }

                    @Override
                    public void onNext(ConfigChange item) {
                        received.incrementAndGet();
                        s.request(1);
                    }

                    @Override
                    public void onError(Throwable t) {
                        error.set(t);
                    }

                    @Override
                    public void onComplete() {
                    }
                });
                subscribed.countDown();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
                int last = -1;
                long lastChange = System.nanoTime();
                while (received.get() < n + 1 && System.nanoTime() < deadline && readerDied.get() == null) {
                    int now = received.get();
                    if (now != last) {
                        last = now;
                        lastChange = System.nanoTime();
                    } else if (now > 0 && System.nanoTime() - lastChange > TimeUnit.SECONDS.toNanos(10)) {
                        break; // no progress for 10 s
                    }
                    Thread.sleep(20);
                }
                assertEquals(n + 1, received.get(), "a subscriber that requests one more item from onNext received "
                        + received.get() + " of the base's " + n + " PUTs and its BASE; reader thread: "
                        + readerDied.get() + "; onError: " + error.get() + "; connection state: " + client.state());
            }
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous);
        }
    }
}
