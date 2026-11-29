package io.configd.client.edge;

import io.configd.client.InMemoryCursorStore;
import io.configd.client.edge.session.SignedChainVerifier;
import io.configd.client.edge.session.WatchSession;
import io.configd.distribution.wire.EdgeFrame;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Reactive Streams 3.3 on the trusted-edge watch: a subscriber that asks for one more event from inside
 * {@code onNext} must not recurse once per buffered event. A full delivery buffer is drained from a thread with a
 * small stack, so per-event recursion overflows it deterministically.
 */
@Timeout(60)
class TrustedWatchReentrantRequestTest {

    private static final int EVENTS = 4_000; // under the 4096-event delivery buffer the reader parks at

    @Test
    void aSubscriberThatRequestsFromOnNextDrainsAFullBufferWithoutRecursing() throws Exception {
        try (Loopback loop = new Loopback()) {
            WatchSession ws = new WatchSession(WatchTarget.prefix("/w/"), SignedChainVerifier.trustUnverified(),
                    Loopback.LIMITS, new InMemoryCursorStore(), null, Optional.empty());
            AtomicInteger received = new AtomicInteger();
            AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
            ws.subscribe(new Flow.Subscriber<>() {
                @Override
                public void onSubscribe(Flow.Subscription s) {
                    subscription.set(s); // no demand yet: the events below are buffered
                }

                @Override
                public void onNext(WatchEvent item) {
                    received.incrementAndGet();
                    subscription.get().request(1);
                }

                @Override
                public void onError(Throwable t) {
                }

                @Override
                public void onComplete() {
                }
            });
            Loopback.Link link = loop.open(e -> ws.onTerminal(null, e));
            ws.onConnected(link.conn);
            long wid = link.next(EdgeFrame.WatchCreate.class).watchId();
            ws.onFrame(link.conn, new EdgeFrame.WatchCreated(wid,
                    List.of(new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL))));
            for (long s = 1; s <= EVENTS; s++) {
                ws.onFrame(link.conn, Verify6TrustedPlaneFindingsTest.event(wid, 0, s, "/w/k" + s, "v"));
            }

            AtomicReference<Throwable> died = new AtomicReference<>();
            Thread drainer = new Thread(null, () -> {
                try {
                    subscription.get().request(1);
                } catch (Throwable t) {
                    died.set(t);
                }
            }, "small-stack-drainer", 256 * 1024);
            drainer.start();
            drainer.join();

            assertNull(died.get(), "request(1) from onNext recursed per event");
            assertEquals(EVENTS, received.get());
        }
    }
}
