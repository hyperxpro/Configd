package io.configd.distribution.fanout;

import io.configd.distribution.wire.ErrorCode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 10: properties of the round-9 stall detector ({@code FanOutConnectionDriver.checkStalledReader},
 * RFC 02 W8-6) that hold on {@code e46149b}, checked with {@link Verify9Conn} on a 64-frame queue. Each pins a part of
 * the rule "a transport that has accepted nothing for {@code queueWarnWindowMs} while it was offered frames is one more
 * distress event, and one more each window it stays so" that no round-9 test reached.
 */
class Verify10StallDetectorPropertyTest {

    private static final long WINDOW_MS = SlowConsumerPolicyConfig.defaults().queueWarnWindowMs();

    private static Verify9Conn busy() {
        Verify9Conn c = new Verify9Conn(1, 0L, FanOutConfig.defaults(), SlowConsumerPolicyConfig.defaults());
        c.queueFrames = 64;
        c.create(1L, "", false);
        run(c, 5_000L, Integer.MAX_VALUE);
        assertEquals(List.of(), c.teardowns, "precondition: a healthy client is not torn down");
        return c;
    }

    /** {@code ms} of a write every 10 ms, the client reading {@code readPerSweep} frames a sweep. */
    private static void run(Verify9Conn c, long ms, int readPerSweep) {
        c.readPerSweep = readPerSweep;
        for (long t = 0; t < ms && c.teardowns.isEmpty(); t += 10) {
            c.commit(0, "/k0");
            c.sweep(10);
        }
    }

    /**
     * One pause of one and a half windows is the busy shard's one demotion plus one stall window: two distress events,
     * under {@code demoteLimit} (3). A detector that reported every sweep once the window had passed, rather than once
     * per window, would quarantine this client 20 ms after its tenth second.
     */
    @Test
    void onePauseOfOneAndAHalfWindowsIsOneStallNotAQuarantine() {
        Verify9Conn c = busy();
        run(c, WINDOW_MS + WINDOW_MS / 2, 0);
        run(c, 20_000L, Integer.MAX_VALUE);
        assertEquals(List.of(), c.teardowns, "a client that paused once for " + (WINDOW_MS + WINDOW_MS / 2) + " ms "
                + "was torn down");
        assertEquals(1L, c.demotionNotices(), "one pause, one demotion of the busy shard");
    }

    /**
     * The window is counted from the last frame the transport accepted, not from the pause: a client that stops
     * reading is not torn down before three windows have passed (the shard's demotion, then two stall windows), and is
     * torn down by the fourth.
     */
    @Test
    void aDeadReaderIsQuarantinedNoSoonerThanTwoWindowsAfterItStops() {
        Verify9Conn c = busy();
        long stoppedAt = c.clock.now();
        run(c, 5 * WINDOW_MS, 0);
        assertEquals(List.of(ErrorCode.QUARANTINED), c.teardowns);
        long after = c.clock.now() - stoppedAt;
        assertTrue(after >= 2 * WINDOW_MS && after <= 3 * WINDOW_MS, "quarantined " + after + " ms after it stopped");
    }

    /**
     * As {@code StalledReaderTest.aRefusalFollowedByNothingToSendIsNotAStall}, with the cancel after the client has
     * read past the refusal: the cancel's {@code WATCH_CANCELED} is then accepted at once, straight from the command
     * rather than from the held control frames, and it is the last frame the idle connection is ever offered. A frame
     * the transport accepts is an acceptance whichever path offered it, so the old refusal is no stall.
     */
    @Test
    void aCancelAcceptedAfterTheClientReadPastARefusalEndsTheStall() {
        Verify9Conn c = new Verify9Conn(1, 0L, FanOutConfig.defaults(), SlowConsumerPolicyConfig.defaults());
        c.queueFrames = 64;
        c.create(1L, "/a/", false);
        c.readPerSweep = 0; // an idle watch: its bookmarks fill the queue, then one is refused
        while (c.queue.size() < 64) {
            c.sweep(10);
        }
        for (int i = 0; i < 30; i++) {
            c.sweep(10);
        }
        c.readPerSweep = Integer.MAX_VALUE;
        c.sweep(10); // the sweep's bookmark is refused, then the client reads the queue empty
        c.cancel(1L); // WATCH_CANCELED is accepted directly, and the connection has nothing more to send
        for (long t = 0; t < 6 * WINDOW_MS; t += 10) {
            c.sweep(10);
        }
        assertEquals(List.of(), c.teardowns, "an idle client with no watches was torn down for a refusal it had read "
                + "past before its cancel was answered");
    }

    /**
     * The same with the cancel sent while the client is still paused: its {@code WATCH_CANCELED} is refused and held,
     * and is accepted from the held control frames once the client reads, the last frame the connection is offered.
     */
    @Test
    void aHeldCancelAcceptedOnceTheClientReadsEndsTheStall() {
        Verify9Conn c = new Verify9Conn(1, 0L, FanOutConfig.defaults(), SlowConsumerPolicyConfig.defaults());
        c.queueFrames = 64;
        c.create(1L, "/a/", false);
        c.readPerSweep = 0;
        while (c.queue.size() < 64) {
            c.sweep(10);
        }
        c.cancel(1L); // refused: held, and re-offered ahead of any data
        for (int i = 0; i < 30; i++) {
            c.sweep(10);
        }
        c.readPerSweep = Integer.MAX_VALUE;
        for (long t = 0; t < 6 * WINDOW_MS; t += 10) {
            c.sweep(10);
        }
        assertEquals(1L, c.count(f -> f instanceof io.configd.distribution.wire.EdgeFrame.WatchCanceled),
                "precondition: the cancel was answered");
        assertEquals(List.of(), c.teardowns, "an idle client with no watches was torn down for a refusal it had read "
                + "past, its held cancel answered");
    }

    /**
     * The window is a full {@code queueWarnWindowMs} from the connection's start too: a transport that has refused
     * every frame since its connection opened (its first frame, the {@code WATCH_CREATED}, is held) is counted after
     * one window, then one per window, so 25 s are two distress events, not the three that quarantine.
     */
    @Test
    void aTransportRefusingFromItsFirstFrameIsCountedFromOneWindowOn() {
        Verify9Conn c = new Verify9Conn(1, 0L, FanOutConfig.defaults(), SlowConsumerPolicyConfig.defaults());
        c.queueFrames = 0;
        c.readPerSweep = 0;
        c.create(1L, "/a/", false);
        for (long t = 0; t < 2 * WINDOW_MS + WINDOW_MS / 2; t += 10) {
            c.sweep(10);
        }
        assertEquals(List.of(), c.teardowns, "quarantined before three windows had passed since the connection opened");
        for (long t = 0; t < WINDOW_MS; t += 10) {
            c.sweep(10);
        }
        assertEquals(List.of(ErrorCode.QUARANTINED), c.teardowns, "a reader that never read is quarantined");
    }
}
