package io.configd.distribution.fanout;

import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.ErrorCode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RFC 02 W8-6, the stall rule: what counts as the client reading is what the transport writes to it, not the frames it
 * frees, and a transport may see those writes only in bursts. Driven with {@link Verify10Conn}: a client reading its
 * socket at a byte rate behind the reference transports' 64-frame queue, a watch whose 48 MiB base goes out in 1 MiB
 * chunks.
 */
class SlowLinkStallRuleTest {

    private static final long WINDOW_MS = SlowConsumerPolicyConfig.defaults().queueWarnWindowMs();

    /** 80 KB/s: one 1 MiB chunk every 13 s, longer than the window. */
    private static final long LINK_BYTES_PER_SECOND = 80_000L;

    /** 50 KB/s: one 1 MiB chunk every 21 s, so the first wait for a freed slot alone is longer than the window. */
    private static final long SLOWER_LINK_BYTES_PER_SECOND = 50_000L;

    /**
     * About a third of a loopback socket's send buffer: the share a blocked write waits for. At 80 KB/s the transport
     * sees the client's reads every 10.9 s, also longer than the window.
     */
    private static final long KERNEL_BURST_BYTES = 870_000L;

    private static Verify10Conn baseOverSlowLink() {
        return baseOverSlowLink(LINK_BYTES_PER_SECOND);
    }

    private static Verify10Conn baseOverSlowLink(long bytesPerSecond) {
        FanOutConfig d = FanOutConfig.defaults();
        FanOutConfig cfg = new FanOutConfig(d.queueFrames(), d.queueWarnPct(), d.batchMaxNotifications(),
                d.batchMaxBytes(), d.ackLagDemoteSeqs(), d.heartbeatMs(), d.idlePollMs(), d.snapshotChunkBytes(),
                false, Set.of(), false, d.catchUpAckDeadlineMs());
        Verify10Conn c = new Verify10Conn(1, cfg, SlowConsumerPolicyConfig.defaults());
        c.seedStore(0, 96, 512 * 1024, 5_000L);
        c.bytesPerSecond = bytesPerSecond;
        c.create(1L, "/a/", true);
        return c;
    }

    /** Sweeps every 50 ms until the base has been read or the connection torn down; at most {@code maxMs}. */
    private static void runUntilBaseRead(Verify10Conn c, long maxMs) {
        for (long t = 0; t < maxMs && c.teardowns.isEmpty() && c.basesRead(1L) == 0; t += 50) {
            c.sweep(50);
        }
    }

    /** Sweeps every 50 ms for {@code ms} or until the connection is torn down; returns the ms swept. */
    private static long run(Verify10Conn c, long ms) {
        long t = 0;
        for (; t < ms && c.teardowns.isEmpty(); t += 50) {
            c.sweep(50);
        }
        return t;
    }

    /**
     * A transport that sees every byte it writes sees this client read in every window, so the client is never
     * counted, not even once: the governor never leaves HEALTHY. Counted in frames it would be, for its first wait at
     * least (one 1 MiB chunk takes two windows).
     */
    @Test
    void aReaderTheTransportSeesByteByByteIsNeverCountedAsStalled() {
        Verify10Conn c = baseOverSlowLink(SLOWER_LINK_BYTES_PER_SECOND);
        runUntilBaseRead(c, 1_500_000L);
        assertEquals(List.of(), c.teardowns, c.teardownMessages.toString());
        assertEquals(1L, c.basesRead(1L), "the base completed");
        assertEquals(List.of(), c.transitions, "a client the transport saw reading in every window was counted");
    }

    /**
     * A transport that sees the client's reads only every 10.9 s, a window and a bit, as a real socket does (its byte
     * count and its freed slots both move only then): each such wait is longer than the window, and the client is not
     * quarantined; it finishes its base. Without the allowance of the last wait, every burst would be one more stall
     * and three would quarantine it in about half a minute.
     */
    @Test
    void aReaderSeenOnlyInKernelSizedBurstsFinishesItsBase() {
        Verify10Conn c = baseOverSlowLink();
        c.progressBurstBytes = KERNEL_BURST_BYTES;
        runUntilBaseRead(c, 1_200_000L);
        assertEquals(List.of(), c.teardowns, "a client read in bursts of " + KERNEL_BURST_BYTES + " B at "
                + LINK_BYTES_PER_SECOND + " B/s was torn down: " + c.teardownMessages);
        assertEquals(1L, c.basesRead(1L), "the base completed");
        assertTrue(c.transitions.stream().noneMatch(t -> t.to() == SlowConsumerGovernor.ConsumerState.QUARANTINED),
                c.transitions.toString());
    }

    /**
     * The allowance is the client's own last wait and no more: once it stops reading, it is counted one window past
     * that wait and then every window, so it is quarantined about three windows and one wait after its last burst.
     */
    @Test
    void aReaderSeenInBurstsThatStopsIsQuarantined() {
        Verify10Conn c = baseOverSlowLink();
        c.progressBurstBytes = KERNEL_BURST_BYTES;
        run(c, 60_000L);
        assertEquals(List.of(), c.teardowns, "precondition: the client reads: " + c.teardownMessages);
        long burstMs = KERNEL_BURST_BYTES * 1_000L / LINK_BYTES_PER_SECOND;
        c.bytesPerSecond = 0;
        long after = run(c, 10 * WINDOW_MS);
        assertEquals(List.of(ErrorCode.QUARANTINED), c.teardowns, "a client that stopped reading was not quarantined");
        assertTrue(after <= 3 * WINDOW_MS + 2 * burstMs, "quarantined " + after + " ms after it stopped");
    }

    /**
     * The allowance is capped at one window. A client that reads a burst and then pauses, each pause 15 s longer than
     * the last, would otherwise earn an allowance as long as its last pause and be counted only once per pause, too
     * rarely for three to fall within {@code demoteWindowMs}, while it pins a queue full of 1 MiB chunks. Capped, every
     * window of a pause past two windows counts, and the third pause (45 s) quarantines it.
     */
    @Test
    void aReaderWhosePausesKeepGrowingIsQuarantined() {
        Verify10Conn c = baseOverSlowLink();
        long pauseMs = 0;
        int pauses = 0;
        while (c.teardowns.isEmpty() && c.basesRead(1L) == 0 && pauses < 10) {
            c.bytesPerSecond = 2_000_000L; // a burst: two chunks in a second
            run(c, 1_000L);
            pauseMs += 15_000L;
            c.bytesPerSecond = 0;
            run(c, pauseMs);
            pauses++;
        }
        assertEquals(List.of(ErrorCode.QUARANTINED), c.teardowns, "a client whose pauses grew by 15 s each time was "
                + "not quarantined after " + pauses + " pauses");
        assertTrue(pauses <= 3, "quarantined only in pause " + pauses);
        assertEquals(0L, c.basesRead(1L), "precondition: the base was still in flight");
    }

    /**
     * A client that never reads moves no byte, whatever its transport can see: it is quarantined as before, three
     * windows after its queue took its last frame.
     */
    @Test
    void aReaderThatNeverReadsIsQuarantinedThreeWindowsAfterItsQueueFills() {
        Verify10Conn c = baseOverSlowLink();
        c.bytesPerSecond = 0;
        run(c, 10 * WINDOW_MS);
        assertEquals(List.of(ErrorCode.QUARANTINED), c.teardowns, "a client that never read was not quarantined");
        long after = c.clock.now() - c.offeredAt.get(c.offeredAt.size() - 1);
        assertTrue(after >= 3 * WINDOW_MS && after <= 3 * WINDOW_MS + 1_000L,
                "quarantined " + after + " ms after the transport took its last frame");
        assertEquals(0L, c.read.stream().filter(f -> f instanceof EdgeFrame.WatchSnapshotChunk).count());
    }
}
