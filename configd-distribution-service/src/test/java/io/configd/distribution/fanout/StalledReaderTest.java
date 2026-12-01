package io.configd.distribution.fanout;

import io.configd.distribution.wire.ErrorCode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RFC 02 W8-6: a client that stops reading is a consumer that does not keep up, and the slow-consumer ladder must end
 * in QUARANTINED for it, at any shard count. Its outbound queue stays full, so a busy shard's core demotes once and then
 * waits in catch-up behind a refused notice, and an idle shard sends only bookmarks the transport refuses; neither is a
 * further demotion, so without more the connection held its session, queue and drains for good (at three shards and
 * up, before V8-4, the first congested sweep counted three times and quarantined by accident). The driver counts a
 * transport that, while refusing frames, has made no progress (accepted no frame, written no byte) for
 * {@code queueWarnWindowMs} plus its last wait as one more distress event per window. Driven with {@link Verify9Conn}:
 * a 64-frame queue, as the reference transports use, on a transport that reports no byte count, so frames are all the
 * progress it shows.
 */
class StalledReaderTest {

    private static final long WINDOW_MS = SlowConsumerPolicyConfig.defaults().queueWarnWindowMs();

    /** Runs a healthy client for 5 s, then one that reads nothing; returns ms from the stop to the teardown, or -1. */
    private static long stopReading(Verify9Conn c, boolean busy, long maxMs) {
        int shards = c.gids.length;
        for (int i = 0; i < 500; i++) {
            if (busy) {
                for (int g = 0; g < shards; g++) {
                    c.commit(g, "/k" + g);
                }
            }
            c.sweep(10);
        }
        assertEquals(List.of(), c.teardowns, "precondition: a healthy client is not torn down");
        c.readPerSweep = 0;
        long stoppedAt = c.clock.now();
        while (c.clock.now() - stoppedAt < maxMs && c.teardowns.isEmpty()) {
            if (busy) {
                for (int g = 0; g < shards; g++) {
                    c.commit(g, "/k" + g);
                }
            }
            c.sweep(10);
        }
        return c.teardowns.isEmpty() ? -1 : c.clock.now() - stoppedAt;
    }

    private static Verify9Conn conn(int shards) {
        Verify9Conn c = new Verify9Conn(shards, 0L, FanOutConfig.defaults(), SlowConsumerPolicyConfig.defaults());
        c.queueFrames = 64;
        c.create(1L, "", false);
        return c;
    }

    @Test
    void aClientThatStopsReadingOnABusyShardIsQuarantined() {
        for (int shards : new int[]{1, 2, 3}) {
            Verify9Conn c = conn(shards);
            long after = stopReading(c, true, 120_000L);
            assertTrue(after > 0, shards + " shard(s): a client that read nothing for 120 s was never torn down");
            assertEquals(ErrorCode.QUARANTINED, c.teardowns.get(0), shards + " shard(s)");
            assertTrue(after <= 3 * WINDOW_MS, shards + " shard(s): torn down only after " + after + " ms");
        }
    }

    @Test
    void aClientThatStopsReadingOnAnIdleConnectionIsQuarantined() {
        Verify9Conn c = conn(1);
        long after = stopReading(c, false, 180_000L);
        assertTrue(after > 0, "a client that read nothing for 180 s on an idle connection was never torn down");
        assertEquals(ErrorCode.QUARANTINED, c.teardowns.get(0));
    }

    /**
     * A pause shorter than the window (a GC pause, a slow consumer catching up) is not a stall: two of them in a
     * minute are two demotions (each refuses the busy shard's data once), not more, and do not quarantine.
     */
    @Test
    void aClientThatPausesForLessThanTheWindowIsNotQuarantined() {
        Verify9Conn c = conn(1);
        read(c, 5_000L);
        pause(c, WINDOW_MS - 2_000);
        read(c, 10_000L);
        pause(c, WINDOW_MS - 2_000);
        read(c, 30_000L);
        assertEquals(2, c.demotionNotices(), "two short pauses, two demotions");
        assertEquals(List.of(), c.teardowns, "a client that twice paused for " + (WINDOW_MS - 2_000) + " ms was "
                + "torn down");
    }

    /**
     * A refusal the client has since read past is not a stall: a client that paused until its queue was full, cancelled
     * its only watch while still paused and then read on has little or nothing left to be sent, and must not be
     * quarantined for the refusal.
     */
    @Test
    void aRefusalFollowedByNothingToSendIsNotAStall() {
        Verify9Conn c = conn(1);
        read(c, 5_000L);
        pause(c, 2_000L);
        c.cancel(1L);
        for (long t = 0; t < 1_000L; t += 10) {
            c.sweep(10);
        }
        c.readPerSweep = Integer.MAX_VALUE;
        for (long t = 0; t < 6 * WINDOW_MS; t += 10) {
            c.sweep(10);
        }
        assertEquals(List.of(), c.teardowns, "an idle client with no watches was torn down for an old refusal");
    }

    private static void read(Verify9Conn c, long ms) {
        c.readPerSweep = Integer.MAX_VALUE;
        for (long t = 0; t < ms; t += 10) {
            c.commit(0, "/k0");
            c.sweep(10);
        }
    }

    private static void pause(Verify9Conn c, long ms) {
        c.readPerSweep = 0;
        for (long t = 0; t < ms; t += 10) {
            c.commit(0, "/k0");
            c.sweep(10);
        }
    }
}
