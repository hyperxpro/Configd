package io.configd.client.edge;

import io.configd.client.HostileServerLimits;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.edge.session.SignedChainVerifier;
import io.configd.client.edge.session.SnapshotReassembler;
import io.configd.client.edge.session.WatchSession;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RFC 02 W5-10: the trusted-edge watch bounds what it holds for the application in bytes as well as in events, by the
 * smaller of {@link HostileServerLimits#maxSnapshotTotalBytes()} and 64 MiB, as backpressure: the reader parks and
 * resumes once the application takes events again, and nothing is dropped.
 */
@Timeout(60)
class TrustedWatchDeliveryBoundTest {

    private static final int MIB = 1 << 20;

    private static HostileServerLimits limitsWithSnapshotCap(long bytes) {
        return new HostileServerLimits(EdgeFrameCodec.MAX_EDGE_FRAME_SIZE, 2_000, 2_000, 600_000, bytes, 65_536);
    }

    private static EdgeFrame.WatchEvent bigEvent(long s, int valueBytes) {
        return new EdgeFrame.WatchEvent(7L, 0, s, 1_000L + s,
                List.of(EdgeFrame.WatchChange.put("/a/k" + s, new byte[valueBytes])));
    }

    /** Feeds events until the reader would park, returning how many it took. */
    private static int fillUntilParked(WatchSession ws, int valueBytes, int max) {
        int events = 0;
        while (ws.wantsMoreFrames() && events < max) {
            events++;
            ws.onFrame(null, bigEvent(events, valueBytes));
        }
        return events;
    }

    /** A blocking consumer that polls nothing parks the reader at the byte bound, and one poll un-parks it. */
    @Test
    void aBlockingConsumerParksTheReaderAtTheByteBoundAndOnePollResumesIt() throws Exception {
        WatchSession ws = new WatchSession(WatchTarget.prefix("/a/"), SignedChainVerifier.trustUnverified(),
                Loopback.LIMITS, new InMemoryCursorStore(), null, Optional.empty());
        int events = fillUntilParked(ws, MIB, 200);
        assertFalse(ws.wantsMoreFrames());
        assertTrue(events >= 63 && events <= 65, "parked at about 64 MiB of 1 MiB events, after " + events);
        WatchEvent first = ws.poll(1_000);
        assertNotNull(first);
        assertEquals(1L, first.s(), "nothing was dropped: the first event is still the first one");
        assertTrue(ws.wantsMoreFrames(), "taking an event frees room under the byte bound");
        for (int i = 2; i <= events; i++) {
            assertEquals(i, ws.poll(1_000).s());
        }
    }

    /** A lower snapshot cap lowers the bound with it; demand drains the buffer and un-parks the reader. */
    @Test
    void theByteBoundFollowsTheSnapshotCapAndDemandResumesTheReader() {
        WatchSession ws = new WatchSession(WatchTarget.prefix("/a/"), SignedChainVerifier.trustUnverified(),
                limitsWithSnapshotCap(8L * MIB), new InMemoryCursorStore(), null, Optional.empty());
        AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
        int[] delivered = {0};
        ws.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                subscription.set(s);
            }

            @Override
            public void onNext(WatchEvent e) {
                delivered[0]++;
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onComplete() {
            }
        });
        int events = fillUntilParked(ws, MIB, 200);
        assertTrue(events >= 7 && events <= 9, "parked at about 8 MiB, after " + events);
        subscription.get().request(Long.MAX_VALUE);
        assertEquals(events, delivered[0], "every buffered event is delivered once there is demand");
        assertTrue(ws.wantsMoreFrames());
    }

    /** A subscription's change buffer is bounded the same way. */
    @Test
    void aSubscriptionParksTheReaderOnBytesAndDemandResumesIt() {
        Subscription sub = Subscription.create(SubscribeOptions.defaults(), true, List.of(),
                SignedChainVerifier.trustUnverified(), new SnapshotReassembler(limitsWithSnapshotCap(8L * MIB)),
                new LocalConfigView(), new InMemoryCursorStore());
        AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
        int[] delivered = {0};
        sub.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                subscription.set(s);
            }

            @Override
            public void onNext(ConfigChange c) {
                delivered[0]++;
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onComplete() {
            }
        });
        sub.onFrame(new EdgeFrame.SubscribeOk(0L, EdgeFrame.Mode.TAIL)); // an empty store, TAIL from 0
        String value = "x".repeat(MIB);
        int changes = 0;
        while (sub.wantsMoreFrames() && changes < 200) {
            changes++;
            sub.onFrame(StreamFixtures.notify(changes, 1L,
                    StreamFixtures.unsignedPut(changes - 1, changes, "/k" + changes, value)));
        }
        assertFalse(sub.wantsMoreFrames());
        assertTrue(changes >= 7 && changes <= 9, "parked at about 8 MiB of 1 MiB changes, after " + changes);
        subscription.get().request(Long.MAX_VALUE);
        assertEquals(changes, delivered[0], "nothing was dropped");
        assertTrue(sub.wantsMoreFrames());
    }
}
