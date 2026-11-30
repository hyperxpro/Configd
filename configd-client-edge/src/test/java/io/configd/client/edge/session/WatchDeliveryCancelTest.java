package io.configd.client.edge.session;

import io.configd.client.edge.WatchEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The full_chain_verify delivery side: once the subscriber cancelled (or its {@code onNext} threw), nothing is held for
 * it, so the bound that parks the reader ({@link WatchDelivery#backlog}, {@link WatchDelivery#backlogBytes}) stays
 * clear, and no checkpoint after an event it did not take is released (W6-1).
 */
@Timeout(30)
class WatchDeliveryCancelTest {

    private static final int EVENTS = 6_000; // past the 4096-event bound

    /** A checkpoint naming the event it follows. */
    private record At(long s) implements WatchDelivery.Checkpoint {
        @Override
        public WatchDelivery.Checkpoint merge(WatchDelivery.Checkpoint later) {
            return later;
        }
    }

    @Test
    void nothingIsHeldForACancelledSubscriber() {
        play(false);
    }

    @Test
    void nothingIsHeldForASubscriberWhoseOnNextThrew() {
        play(true);
    }

    private static void play(boolean throwInstead) {
        List<Long> released = new ArrayList<>();
        AtomicInteger wakes = new AtomicInteger();
        WatchDelivery delivery = new WatchDelivery(new SerialLane("delivery", Runnable::run),
                wakes::incrementAndGet, c -> released.add(((At) c).s()));
        AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
        int[] seen = {0};
        delivery.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                subscription.set(s);
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(WatchEvent e) {
                if (++seen[0] == 2) {
                    if (throwInstead) {
                        throw new IllegalStateException("the application's handler failed");
                    }
                    subscription.get().cancel();
                }
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onComplete() {
            }
        });
        for (long s = 1; s <= EVENTS; s++) {
            delivery.offer(WatchEvent.base(0, s, 0L, List.of(), 1L), 100L);
            delivery.checkpoint(new At(s));
            assertTrue(delivery.backlog() == 0 && delivery.backlogBytes() == 0, "after event " + s + ", "
                    + delivery.backlog() + " events (" + delivery.backlogBytes() + " bytes) are held for a "
                    + "subscriber that takes nothing again");
        }
        assertEquals(2, seen[0]);
        // The second event was taken when onNext returned (a cancel from it), not when it threw.
        assertEquals(throwInstead ? List.of(1L) : List.of(1L, 2L), released);
    }

    /** A cancel from another thread while the subscriber had no demand: what was held goes, and the reader wakes. */
    @Test
    void aCancelWithoutDemandDropsWhatIsHeldAndWakesTheReader() {
        List<Long> released = new ArrayList<>();
        AtomicInteger wakes = new AtomicInteger();
        WatchDelivery delivery = new WatchDelivery(new SerialLane("delivery", Runnable::run),
                wakes::incrementAndGet, c -> released.add(((At) c).s()));
        AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
        delivery.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                subscription.set(s); // requests nothing
            }

            @Override
            public void onNext(WatchEvent e) {
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onComplete() {
            }
        });
        for (long s = 1; s <= 100; s++) {
            delivery.offer(WatchEvent.base(0, s, 0L, List.of(), 1L), 100L);
            delivery.checkpoint(new At(s));
        }
        assertEquals(100, delivery.backlog(), "precondition: held for a subscriber without demand");
        int wakesBefore = wakes.get();
        subscription.get().cancel();
        assertTrue(wakes.get() > wakesBefore, "the reader, parked behind the held events, is woken");
        for (long s = 101; s <= 200; s++) {
            delivery.offer(WatchEvent.base(0, s, 0L, List.of(), 1L), 100L);
            delivery.checkpoint(new At(s));
        }
        assertEquals(0, delivery.backlog());
        assertEquals(0L, delivery.backlogBytes());
        assertEquals(List.of(), released, "the application took nothing");
    }
}
