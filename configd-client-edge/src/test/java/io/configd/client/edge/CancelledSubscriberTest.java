package io.configd.client.edge;

import io.configd.client.InMemoryCursorStore;
import io.configd.client.edge.session.SignedChainVerifier;
import io.configd.client.edge.session.WatchSession;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.WatchCursor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A trusted watch whose reactive subscriber cancelled (or whose {@code onNext} threw) holds nothing more for it, so the
 * bounded delivery buffer never parks the reader (RFC 02 W5-10, W8-6), and it releases no position past an event the
 * application did not take (W6-1): {@code Watch.cursor()} and the persisted cursor stay at the last event it took.
 */
@Timeout(60)
class CancelledSubscriberTest {

    private static final int EVENTS = 6_000; // past the 4096-event bound

    @Test
    void aCancelledSubscriberIsNotBufferedForAndItsCursorStaysAtWhatItTook() throws Exception {
        play(false);
    }

    @Test
    void aSubscriberWhoseOnNextThrowsIsNotBufferedForAndItsCursorStaysAtWhatItTook() throws Exception {
        play(true);
    }

    private static void play(boolean throwInstead) throws Exception {
        InMemoryCursorStore store = new InMemoryCursorStore();
        WatchSession ws = new WatchSession(WatchTarget.prefix("/a/"), SignedChainVerifier.trustUnverified(),
                Loopback.LIMITS, store, "w", Optional.empty());
        AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
        int[] seen = {0};
        ws.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                subscription.set(s);
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(WatchEvent e) {
                if (++seen[0] == 2) { // done with the stream at its second event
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
        try (Loopback loop = new Loopback()) {
            Loopback.Link link = loop.open(err -> ws.onTerminal(null, err));
            ws.onConnected(link.conn);
            long id = link.next(EdgeFrame.WatchCreate.class).watchId();
            ws.onFrame(link.conn, new EdgeFrame.WatchCreated(id, List.of(
                    new EdgeFrame.ShardMode(0, 0L, EdgeFrame.Mode.TAIL))));
            for (long s = 1; s <= EVENTS; s++) {
                assertTrue(ws.wantsMoreFrames(), "the reader parked at event " + s + " behind events held for a "
                        + "subscriber that takes nothing again");
                ws.onFrame(link.conn, new EdgeFrame.WatchEvent(id, 0, s, 1_000L + s, List.of(
                        EdgeFrame.WatchChange.put("/a/k", ("v" + s).getBytes(StandardCharsets.UTF_8)))));
            }
            assertTrue(ws.wantsMoreFrames());
            assertEquals(2, seen[0], "nothing after the cancel reaches the subscriber");
            // A cancel from onNext still takes the event it came with; an onNext that throws did not take it.
            WatchCursor took = new WatchCursor(WatchCursor.INITIAL_TOPOLOGY_EPOCH,
                    List.of(new WatchCursor.Component(0, throwInstead ? 1L : 2L)));
            assertEquals(took, ws.cursorVector(), "Watch.cursor() names only what the application took");
            assertEquals(Optional.of(took), store.load("w"), "the persisted cursor names only what it took");
            assertTrue(!ws.watchTerminal().isDone(), "the watch itself lives on");
        }
    }
}
