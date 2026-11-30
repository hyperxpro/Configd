package io.configd.distribution.fanout;

import io.configd.distribution.wire.EdgeFrame;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 10: the round-9 bookmark cadence (RFC 02 W5-7) counts from the last frame that named the watch's
 * position on the shard, and each kind of such frame counts: its {@code WATCH_CREATED}, a base's
 * {@code WATCH_SNAPSHOT_END} the driver sends a sibling ({@code WatchMultiplexSink.flushBases}), and the END of the
 * drain owner's own catch-up ({@code endCatchUp}). These hold on {@code e46149b}; round 9's tests pinned the event and
 * bookmark sources only. Timing is read off when the server queued each frame ({@link Verify10Conn#offeredAt}).
 */
class Verify10BookmarkCadencePropertyTest {

    private static final long HEARTBEAT_MS = FanOutConfig.defaults().heartbeatMs();

    /** A config with 64-byte snapshot chunks, so a small base spans many frames and several sweeps. */
    private static FanOutConfig tinyChunks() {
        FanOutConfig d = FanOutConfig.defaults();
        return new FanOutConfig(d.queueFrames(), d.queueWarnPct(), d.batchMaxNotifications(), d.batchMaxBytes(),
                d.ackLagDemoteSeqs(), d.heartbeatMs(), d.idlePollMs(), 64, false, Set.of(), false,
                d.catchUpAckDeadlineMs());
    }

    /** When the first bookmark of {@code watchId} queued after frame index {@code from} was queued, or -1. */
    private static long firstBookmarkAfter(Verify10Conn c, long watchId, int from) {
        for (int i = from + 1; i < c.offered.size(); i++) {
            if (c.offered.get(i) instanceof EdgeFrame.WatchProgress p && p.watchId() == watchId) {
                return c.offeredAt.get(i);
            }
        }
        return -1L;
    }

    private static int indexOf(Verify10Conn c, java.util.function.Predicate<EdgeFrame> p) {
        for (int i = 0; i < c.offered.size(); i++) {
            if (p.test(c.offered.get(i))) {
                return i;
            }
        }
        throw new AssertionError("no such frame was sent");
    }

    @Test
    void aNewWatchIsFirstBookmarkedOneIntervalAfterItsCreated() {
        Verify10Conn c = new Verify10Conn(1, FanOutConfig.defaults(), SlowConsumerPolicyConfig.defaults());
        c.commit(0, "/b/k");
        long createdAt = c.clock.now();
        c.create(1L, "/a/", false);
        for (int i = 0; i < 100; i++) {
            c.sweep(10);
        }
        int created = indexOf(c, f -> f instanceof EdgeFrame.WatchCreated);
        long first = firstBookmarkAfter(c, 1L, created);
        assertTrue(first > 0, "precondition: the idle watch is bookmarked within a second");
        assertTrue(first - createdAt >= HEARTBEAT_MS, "bookmarked " + (first - createdAt) + " ms after its "
                + "WATCH_CREATED named its position");
    }

    /**
     * A bookmark names the watch's position too: an idle watch swept every 10 ms is bookmarked once per interval, not
     * on every sweep once its first interval has passed (W5-7 "periodically"; a flood of 100 bookmarks a second per
     * watch would fill the queue the data shares).
     */
    @Test
    void anIdleWatchIsBookmarkedOncePerIntervalNotOnEverySweep() {
        Verify10Conn c = new Verify10Conn(1, FanOutConfig.defaults(), SlowConsumerPolicyConfig.defaults());
        c.commit(0, "/b/k");
        c.create(1L, "/a/", false);
        for (int i = 0; i < 300; i++) { // 3 s
            c.sweep(10);
        }
        long bookmarks = c.offered.stream().filter(f -> f instanceof EdgeFrame.WatchProgress).count();
        assertTrue(bookmarks >= 3_000L / HEARTBEAT_MS - 1 && bookmarks <= 3_000L / HEARTBEAT_MS + 1,
                bookmarks + " bookmarks of one idle watch in 3 s at a " + HEARTBEAT_MS + " ms interval");
    }

    /** A sibling's own base (W8-6a): its END names the watch's position, so the next bookmark is an interval later. */
    @Test
    void aSiblingIsNotBookmarkedWithinAnIntervalOfItsBasesEnd() {
        Verify10Conn c = new Verify10Conn(1, tinyChunks(), SlowConsumerPolicyConfig.defaults());
        c.seedStore(0, 200, 16, 100L);
        c.create(1L, "", false);
        for (int i = 0; i < 100; i++) {
            c.sweep(10);
        }
        c.bytesPerSecond = 40_000L; // the base's last frames go out over the next ~200 ms
        c.create(2L, "/a/", true);
        for (int i = 0; i < 200; i++) {
            c.sweep(10);
        }
        int end = indexOf(c, f -> f instanceof EdgeFrame.WatchSnapshotEnd e && e.watchId() == 2L);
        long endAt = c.offeredAt.get(end);
        long first = firstBookmarkAfter(c, 2L, end);
        assertTrue(first > 0, "precondition: the sibling is bookmarked after its base");
        assertTrue(endAt - c.offeredAt.get(indexOf(c, f -> f instanceof EdgeFrame.WatchCreated w
                && w.watchId() == 2L)) < HEARTBEAT_MS, "precondition: the base ended within an interval of CREATED");
        assertTrue(first - endAt >= HEARTBEAT_MS, "bookmarked " + (first - endAt) + " ms after its base's END named "
                + "its position");
        assertEquals(List.of(), c.teardowns);
    }

    /** The drain owner's own catch-up: its END names the owner's position. */
    @Test
    void theOwnerIsNotBookmarkedWithinAnIntervalOfItsCatchUpsEnd() {
        Verify10Conn c = new Verify10Conn(1, tinyChunks(), SlowConsumerPolicyConfig.defaults());
        c.seedStore(0, 200, 16, 100L);
        c.bytesPerSecond = 40_000L;
        c.create(1L, "/a/", true);
        for (int i = 0; i < 200; i++) {
            c.sweep(10);
        }
        int end = indexOf(c, f -> f instanceof EdgeFrame.WatchSnapshotEnd e && e.watchId() == 1L);
        long endAt = c.offeredAt.get(end);
        long first = firstBookmarkAfter(c, 1L, end);
        assertTrue(first > 0, "precondition: the owner is bookmarked after its catch-up");
        assertTrue(endAt - c.offeredAt.get(indexOf(c, f -> f instanceof EdgeFrame.WatchCreated)) < HEARTBEAT_MS,
                "precondition: the catch-up ended within an interval of CREATED");
        assertTrue(first - endAt >= HEARTBEAT_MS, "bookmarked " + (first - endAt) + " ms after its catch-up's END "
                + "named its position");
        assertEquals(List.of(), c.teardowns);
    }
}
