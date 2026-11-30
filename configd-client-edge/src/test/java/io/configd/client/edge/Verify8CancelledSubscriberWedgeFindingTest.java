package io.configd.client.edge;

import io.configd.client.ConfigdClientConfig;
import io.configd.client.HostileServerLimits;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.store.ConfigDelta;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Verification round 8, finding V8-3 (MEDIUM, CONFIRMED): a reactive subscriber that cancels its subscription (or whose
 * {@code onNext} throws, which the client turns into a cancel) keeps being buffered for, so the byte- and count-bounded
 * delivery buffer fills and parks the connection's reader for good.
 *
 * <p><b>Clauses.</b> RFC 02 W5-10 / known-limitations "What a client holds for a slow application is bounded": the
 * bound is applied "as backpressure ... past it the driver stops reading ... reading resumes once the application takes
 * events again" — a cancelled subscriber never takes events again, so the reader never resumes. RFC 02 W8-6 makes a
 * shared connection's backpressure shared, so one watch's dead subscriber stops every sibling. {@code Subscription}'s
 * own contract: "No subscriber ⇒ the client drains and acks promptly ... and the {@link Subscription#view()} stays
 * current" (Reactive Streams 3.13: a cancelled subscription drops its subscriber). A parked reader also never reads the
 * server's close, so the connection's death goes unnoticed and nothing reconnects.
 *
 * <p><b>Scenarios.</b> (1) Two from-now watches share one connection; the first one's subscriber cancels on its first
 * event, the second requests everything. The server streams 6000 commits, each a {@code WATCH_EVENT} for both watches.
 * {@code WatchSession.emit} keeps appending the cancelled watch's events to its buffer ({@code drain} stops at
 * {@code cancelled}), so after 4096 of them {@code wantsMoreFrames} is false, {@code WatchMultiplexHandler.wantsMoreFrames}
 * is false, and the shared reader parks: the second watch stops at about commit 4096 and never resumes.
 * (2) A full-store subscription whose subscriber cancels on its first change, and which the application keeps for its
 * {@code view()}: {@code Subscription.bufferChanges} keeps buffering for the cancelled subscriber (only
 * {@code bufferBase} checks {@code cancelled}), so after 4096 changes the reader parks and the view stops at about
 * version 4096 while the server streams 6000.
 *
 * <p><b>Consequence.</b> Silent, permanent staleness: sibling watches and the subscription's view stop updating with
 * no error on any API, the server's slow-consumer ladder quarantines the connection, and the client, which no longer
 * reads, never sees the close and never reconnects. Fix direction: once a subscriber is cancelled (or failed), drop
 * what is buffered for it and stop buffering (treat it as "no subscriber" for the bound and the ack), as
 * {@code bufferBase} already does.
 */
@Tag("verify8-finding")
@Timeout(300)
class Verify8CancelledSubscriberWedgeFindingTest {

    private static final int COMMITS = 6000;
    /** {@code -Dverify8.control=true}: the same runs without the cancel, which reach the end (a control). */
    private static final boolean CONTROL = Boolean.getBoolean("verify8.control");

    @Test
    void aCancelledSubscriberOnASharedConnectionDoesNotStopItsSiblings() throws Exception {
        KeyPair leader = StreamFixtures.ed25519();
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            byte v2 = EdgeFrameCodec.EDGE_WIRE_VERSION_V2;
            List<Long> ids = new ArrayList<>();
            while (ids.size() < 2) {
                EdgeFrame f = conn.readFrame();
                if (f == null) {
                    return;
                }
                if (f instanceof EdgeFrame.WatchCreate wc) {
                    ids.add(wc.watchId());
                    conn.send(new EdgeFrame.WatchCreated(wc.watchId(), List.of(new EdgeFrame.ShardMode(0, 0L,
                            EdgeFrame.Mode.TAIL))), v2);
                }
            }
            Thread.ofVirtual().start(() -> {
                try {
                    conn.parkUntilClosed(); // drain the client's acks
                } catch (Exception ignored) {
                    // closed
                }
            });
            for (long s = 1; s <= COMMITS; s++) {
                for (long id : ids) {
                    conn.send(new EdgeFrame.WatchEvent(id, 0, s, 1_000L + s, List.of(EdgeFrame.WatchChange.put(
                            "/a/k", ("v" + s).getBytes(StandardCharsets.UTF_8)))), v2);
                }
            }
            Thread.sleep(60_000);
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port(), leader))) {
                Watch first = client.watch(WatchTarget.prefix("/a/"), WatchOptions.defaults());
                first.subscribe(new Flow.Subscriber<>() {
                    private Flow.Subscription subscription;

                    @Override
                    public void onSubscribe(Flow.Subscription s) {
                        subscription = s;
                        s.request(Long.MAX_VALUE);
                    }

                    @Override
                    public void onNext(WatchEvent e) {
                        if (!CONTROL) {
                            subscription.cancel(); // the application is done with this stream
                        }
                    }

                    @Override
                    public void onError(Throwable t) {
                    }

                    @Override
                    public void onComplete() {
                    }
                });
                first.awaitCreated(Duration.ofSeconds(10));
                Watch second = client.watch(WatchTarget.prefix("/a/"), WatchOptions.defaults().shareConnectionOf(first));
                AtomicLong last = new AtomicLong();
                second.subscribe(new Flow.Subscriber<>() {
                    @Override
                    public void onSubscribe(Flow.Subscription s) {
                        s.request(Long.MAX_VALUE);
                    }

                    @Override
                    public void onNext(WatchEvent e) {
                        last.set(e.s());
                    }

                    @Override
                    public void onError(Throwable t) {
                    }

                    @Override
                    public void onComplete() {
                    }
                });
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
                while (System.nanoTime() < deadline && last.get() < COMMITS) {
                    Thread.sleep(50);
                }
                assertEquals(COMMITS, last.get(), "the sibling watch stopped at commit " + last.get() + " of " + COMMITS
                        + ": the shared reader is parked behind the events buffered for a cancelled subscriber");
            }
        }
    }

    @Test
    void aSubscriptionWhoseSubscriberCancelledKeepsItsViewCurrent() throws Exception {
        KeyPair leader = StreamFixtures.ed25519();
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            EdgeFrame first;
            while ((first = conn.readFrame()) != null && !(first instanceof EdgeFrame.Subscribe)) {
                // wait for the SUBSCRIBE
            }
            if (first == null) {
                return;
            }
            conn.send(new EdgeFrame.SubscribeOk(0L, EdgeFrame.Mode.TAIL));
            Thread.ofVirtual().start(() -> {
                try {
                    conn.parkUntilClosed(); // drain the client's acks
                } catch (Exception ignored) {
                    // closed
                }
            });
            for (long s = 1; s <= COMMITS; s++) {
                ConfigDelta d = StreamFixtures.signedPut(leader, s - 1, s, s, "/k", "v" + s); // epochs rise
                conn.send(StreamFixtures.notify(s, 1_000L + s, d));
            }
            Thread.sleep(60_000);
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port(), leader))) {
                Subscription sub = client.subscribeFullStore(SubscribeOptions.defaults());
                sub.subscribe(new Flow.Subscriber<>() {
                    private Flow.Subscription subscription;

                    @Override
                    public void onSubscribe(Flow.Subscription s) {
                        subscription = s;
                        s.request(Long.MAX_VALUE);
                    }

                    @Override
                    public void onNext(ConfigChange c) {
                        if (!CONTROL) {
                            subscription.cancel(); // the application only wants the view from now on
                        }
                    }

                    @Override
                    public void onError(Throwable t) {
                    }

                    @Override
                    public void onComplete() {
                    }
                });
                sub.awaitHydrated(Duration.ofSeconds(10));
                String expected = "v" + COMMITS;
                // Wait while the view still moves (the server signs as it sends); give up once it stood for 10 s.
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(200);
                String seen = value(sub);
                long movedAt = System.nanoTime();
                while (System.nanoTime() < deadline && !expected.equals(value(sub))
                        && System.nanoTime() - movedAt < TimeUnit.SECONDS.toNanos(10)) {
                    Thread.sleep(50);
                    String now = value(sub);
                    if (!java.util.Objects.equals(now, seen)) {
                        seen = now;
                        movedAt = System.nanoTime();
                    }
                }
                assertEquals(expected, value(sub), "the view stopped at " + value(sub) + " (cursor " + sub.cursor()
                        + ") of " + COMMITS + ": the reader is parked behind changes buffered for a cancelled "
                        + "subscriber");
            }
        }
    }

    private static String value(Subscription sub) {
        return sub.get("/k").map(v -> new String(v, StandardCharsets.UTF_8)).orElse(null);
    }

    private static ConfigdClientConfig config(int port, KeyPair leader) {
        HostileServerLimits d = HostileServerLimits.defaults();
        return ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", port)
                .allowPlaintext(true)
                .verifyWith(leader.getPublic())
                .limits(new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                        30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks()))
                .build();
    }
}
