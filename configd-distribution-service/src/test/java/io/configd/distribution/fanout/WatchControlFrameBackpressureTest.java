package io.configd.distribution.fanout;

import io.configd.distribution.CommitNotification;
import io.configd.distribution.FanOutBuffer;
import io.configd.distribution.SnapshotReplaySource;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.ErrorCode;
import io.configd.distribution.wire.WatchCursor;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigMutation;
import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import io.configd.store.VersionedValue;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The router's control frames on a bounded, non-blocking transport (RFC 02 W5-5, W5-8, W5-9, W7-7): a
 * {@code WATCH_CREATED}, the W8-4d coverage statement and every {@code WATCH_CANCELED} the transport refuses is held and
 * sent before any data frame, in its own order, never dropped; a client that keeps not reading them is disconnected.
 * Driven on the session-thread seam ({@code drainInboundCommands} + {@code sweep}).
 */
class WatchControlFrameBackpressureTest {

    private final FakeClock clock = new FakeClock(1_000L);
    private final GatedSink out = new GatedSink();
    private final List<ErrorCode> teardowns = new ArrayList<>();
    private final FanOutBuffer buffer = new FanOutBuffer(64);
    private ConfigSnapshot store = new ConfigSnapshot(HamtMap.empty(), 0L, 0L);
    private long seq;
    private final FanOutConnectionDriver driver = new FanOutConnectionDriver(buffer,
            new SnapshotReplaySource(() -> store), out, FanOutConfig.defaults(), FanOutSessionMetrics.NOOP, clock,
            new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), FanOutSessionMetrics.NOOP), "edge-1",
            (c, m) -> teardowns.add(c), (p, r, t) -> !t.path().startsWith("/denied"));

    @Test
    void aHeldWatchCreatedPrecedesEveryFrameOfItsWatchAndDataWaitsBehindIt() {
        feed(prefix(1, "/a/"));
        put("/a/k", "v1");
        sweep();
        out.refuse = f -> f instanceof EdgeFrame.WatchCreated; // the queue has room for nothing but data
        feed(fromNow(2, "/a/")); // rides the drain, so the core keeps ticking and its data is refused
        int heldAt = out.sent.size();
        put("/a/k", "v2");
        for (int i = 0; i < 3; i++) {
            sweep();
        }
        assertEquals(heldAt, out.sent.size(), "no data frame of any watch overtook the held WATCH_CREATED: "
                + out.sent.subList(heldAt, out.sent.size()));

        out.refuse = f -> false;
        for (int i = 0; i < 3; i++) {
            sweep();
        }
        List<EdgeFrame> forTwo = framesOf(2);
        assertTrue(forTwo.get(0) instanceof EdgeFrame.WatchCreated, "WATCH_CREATED first (W5-5): " + forTwo);
        assertTrue(forTwo.stream().anyMatch(f -> f instanceof EdgeFrame.WatchSnapshotEnd
                        || f instanceof EdgeFrame.WatchEvent), "and the watch is served after it: " + forTwo);
        assertTrue(teardowns.isEmpty(), "backpressure is not a teardown");
    }

    @Test
    void heldControlFramesKeepTheirOrderAndAreNeverDropped() {
        feed(prefix(1, "/a/"));
        sweep();
        out.refuse = f -> true; // a full queue
        feed(prefix(2, "/a/"));
        feed(prefix(3, "/denied/"));             // NOT_AUTHORIZED reject
        feed(stale(4));                          // STALE_TOPOLOGY refusal
        feed(new EdgeFrame.WatchCancel(2));      // the cancel ack of watch 2
        sweep();
        out.refuse = f -> false;
        sweep();
        List<String> control = out.sent.stream()
                .filter(f -> f instanceof EdgeFrame.WatchCreated || f instanceof EdgeFrame.WatchCanceled)
                .map(WatchControlFrameBackpressureTest::describe).toList();
        assertEquals(List.of("CREATED 1", "CREATED 2", "CANCELED 3 NOT_AUTHORIZED", "CANCELED 4 STALE_TOPOLOGY",
                "CANCELED 2 SERVER_SHUTDOWN"), control);
        put("/a/k", "v1");
        sweep();
        assertEquals(List.of(EdgeFrame.WatchCreated.class, EdgeFrame.WatchCanceled.class),
                framesOf(2).stream().map(Object::getClass).toList(), "nothing for watch 2 after its cancel (W5-8)");
    }

    @Test
    void aClientThatKeepsNotReadingItsControlFramesIsDisconnected() {
        feed(prefix(1, "/a/"));
        out.refuse = f -> true;
        for (int i = 0; i < FanOutConnectionDriver.MAX_PENDING_CONTROL_FRAMES; i++) {
            feed(prefix(1_000 + i, "/denied/"));
        }
        assertTrue(teardowns.isEmpty(), "up to the bound the backlog is held");
        feed(prefix(1_000_000, "/denied/"));
        assertEquals(List.of(ErrorCode.SERVER_SHUTDOWN), teardowns, "past it the connection closes, once");
        feed(prefix(1_000_001, "/denied/"));
        assertEquals(1, teardowns.size());
    }

    // ---------------------------------------------------------------------------------------------------

    private void feed(EdgeFrame frame) {
        driver.onInboundFrame(frame);
        driver.drainInboundCommands();
    }

    private void sweep() {
        driver.sweep(clock.now());
    }

    private void put(String k, String v) {
        seq++;
        byte[] b = v.getBytes(StandardCharsets.UTF_8);
        store = new ConfigSnapshot(store.data().put(k, new VersionedValue(b, seq, 0L)), seq, 0L);
        buffer.publish(new CommitNotification(seq, 1_000L + seq, new ConfigDelta(seq - 1, seq,
                List.of(new ConfigMutation.Put(k, b)))));
    }

    private List<EdgeFrame> framesOf(long watchId) {
        return out.sent.stream().filter(f -> idOf(f) == watchId).toList();
    }

    private static EdgeFrame.WatchCreate prefix(long id, String path) {
        return new EdgeFrame.WatchCreate(id, 0, EdgeFrame.WATCH_TARGET_PREFIX, path.getBytes(StandardCharsets.UTF_8),
                WatchCursor.fromNow(), EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT);
    }

    private static EdgeFrame.WatchCreate fromNow(long id, String path) {
        return new EdgeFrame.WatchCreate(id, 0, EdgeFrame.WATCH_TARGET_PREFIX, path.getBytes(StandardCharsets.UTF_8),
                WatchCursor.fromNow(), 0);
    }

    private static EdgeFrame.WatchCreate stale(long id) {
        return new EdgeFrame.WatchCreate(id, 0, EdgeFrame.WATCH_TARGET_PREFIX, "/a/".getBytes(StandardCharsets.UTF_8),
                WatchCursor.fromNow(WatchCursor.INITIAL_TOPOLOGY_EPOCH + 1), 0);
    }

    private static String describe(EdgeFrame f) {
        return switch (f) {
            case EdgeFrame.WatchCreated c -> "CREATED " + c.watchId();
            case EdgeFrame.WatchCanceled c -> "CANCELED " + c.watchId() + " " + c.code();
            default -> f.type().toString();
        };
    }

    private static long idOf(EdgeFrame f) {
        return switch (f) {
            case EdgeFrame.WatchCreated c -> c.watchId();
            case EdgeFrame.WatchEvent e -> e.watchId();
            case EdgeFrame.WatchProgress p -> p.watchId();
            case EdgeFrame.WatchSnapshotBegin b -> b.watchId();
            case EdgeFrame.WatchSnapshotChunk c -> c.watchId();
            case EdgeFrame.WatchSnapshotEnd e -> e.watchId();
            case EdgeFrame.WatchCanceled c -> c.watchId();
            default -> -1L;
        };
    }

    /** A bounded transport whose queue refuses whatever {@link #refuse} matches. */
    private static final class GatedSink implements TransportSink {
        final List<EdgeFrame> sent = new ArrayList<>();
        Predicate<EdgeFrame> refuse = f -> false;

        @Override
        public boolean offer(EdgeFrame frame) {
            if (refuse.test(frame)) {
                return false;
            }
            sent.add(frame);
            return true;
        }

        @Override
        public void close(ErrorCode code, String message) {
        }
    }
}
