package io.configd.distribution.fanout;

import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-11 properties of the stall rule (RFC 02 W8-6 as amended in round 10), driven with {@link Verify10Conn}: a watch
 * whose 48 MiB base goes out in 1 MiB chunks through a 64-frame queue, the client reading at a chosen byte pattern.
 * They pin the rule's boundaries (the mutants of {@code FanOutConnectionDriver.checkStalledReader} the round-10 tests
 * left alive) and quantify what a crafted read pattern can hold.
 */
class Verify11StallRulePropertyTest {

    private static final long W = SlowConsumerPolicyConfig.defaults().queueWarnWindowMs();

    private static Verify10Conn base() {
        FanOutConfig d = FanOutConfig.defaults();
        FanOutConfig cfg = new FanOutConfig(d.queueFrames(), d.queueWarnPct(), d.batchMaxNotifications(),
                d.batchMaxBytes(), d.ackLagDemoteSeqs(), d.heartbeatMs(), d.idlePollMs(), d.snapshotChunkBytes(),
                false, Set.of(), false, d.catchUpAckDeadlineMs());
        Verify10Conn c = new Verify10Conn(1, cfg, SlowConsumerPolicyConfig.defaults());
        c.seedStore(0, 96, 512 * 1024, 5_000L);
        c.bytesPerSecond = 0;
        c.create(1L, "/a/", true);
        return c;
    }

    private static long run(Verify10Conn c, long ms) {
        long t = 0;
        for (; t < ms && c.teardowns.isEmpty(); t += 50) {
            c.sweep(50);
        }
        return t;
    }

    /** Reads exactly one byte in the next 50 ms sweep. */
    private static void readOneByte(Verify10Conn c) {
        c.bytesPerSecond = 20;
        c.sweep(50);
        c.bytesPerSecond = 0;
    }

    /**
     * "Once the transport, while refusing frames, has written nothing and accepted no frame for W [...] that is one
     * more distress demotion, and so is each further window": a client that never reads, and so never waited and
     * progressed, is counted at exactly W, 2W and 3W after its queue took its last frame (the sweeps fall on a 50 ms
     * grid that contains those instants), and the third quarantines it.
     */
    @Test
    void aClientThatNeverReadsIsCountedAtExactlyEachWindow() {
        Verify10Conn c = base();
        run(c, 10 * W);
        assertEquals(List.of(ErrorCode.QUARANTINED), c.teardowns, "a client that never read was not quarantined");
        long after = c.clock.now() - c.offeredAt.get(c.offeredAt.size() - 1);
        assertEquals(3 * W, after, "quarantined " + after + " ms after its queue took its last frame");
    }

    /**
     * "One that stops is counted from one window past its last wait": a client that reads a burst every second (its
     * waits are about 0.9 s) and then stops is quarantined three windows and one such wait after the transport last
     * saw it read, not one window later as if its allowance were a whole window.
     */
    @Test
    void aClientWithShortWaitsThatStopsIsCountedOneWindowPastItsLastWait() {
        Verify10Conn c = base();
        run(c, 3_000L);
        for (int i = 0; i < 60; i++) {
            c.bytesPerSecond = 2_000_000L;
            c.sweep(50);
            c.bytesPerSecond = 0;
            run(c, 950L);
        }
        assertEquals(List.of(), c.teardowns, "precondition: a client reading every second is never counted");
        long lastSeen = c.clock.now() - 950L + 50L; // the sweep after the last burst saw its bytes
        run(c, 10 * W);
        assertEquals(List.of(ErrorCode.QUARANTINED), c.teardowns, "a client that stopped was not quarantined");
        long after = c.clock.now() - lastSeen;
        assertTrue(after >= 3 * W && after <= 3 * W + 1_000L, "quarantined " + after + " ms after the transport last "
                + "saw it read; with waits of about 0.9 s that is 3 windows and 0.9 s");
    }

    /**
     * Quantified, and conformant: a client that reads ONE byte every two windows less 100 ms is never quarantined
     * (counted once, for its first wait), and keeps its 64-frame queue full of 1 MiB chunks, 64 MiB, for the hour this
     * runs while reading 181 bytes. Its control, one byte every two windows plus 100 ms, is quarantined. On a real
     * socket the reader must free about a third of the server's send buffer per period for the writer to wake.
     */
    @Test
    void aByteJustInsideEveryTwoWindowsHoldsAFullQueueForAnHour() {
        Verify10Conn c = base();
        run(c, 3_000L);
        long started = c.clock.now();
        while (c.clock.now() - started < 3_600_000L && c.teardowns.isEmpty()) {
            run(c, 2 * W - 100L - 50L);
            readOneByte(c);
        }
        assertEquals(List.of(), c.teardowns, c.teardownMessages.toString());
        assertEquals(64, c.queue.size(), "the queue stayed full");
        assertTrue(c.bytesRead < 200, "read " + c.bytesRead + " bytes in an hour");
        assertTrue(c.transitions.stream().noneMatch(t -> t.to() == SlowConsumerGovernor.ConsumerState.QUARANTINED));

        Verify10Conn control = base();
        run(control, 3_000L);
        for (int i = 0; i < 10 && control.teardowns.isEmpty(); i++) {
            run(control, 2 * W + 100L - 50L);
            if (control.teardowns.isEmpty()) {
                readOneByte(control);
            }
        }
        assertEquals(List.of(ErrorCode.QUARANTINED), control.teardowns, "one byte every 2W + 100 ms was not counted");
    }

    /**
     * "No silence longer than two windows goes uncounted": a client that reads a burst and then pauses 25 s, again and
     * again, is counted on every pause however long its last wait was (the allowance is capped at one window), so
     * three pauses quarantine it. Its pauses do not grow, so only the cap, not the growth, can catch it.
     */
    @Test
    void aClientPausingLongerThanTwoWindowsEveryTimeIsQuarantined() {
        Verify10Conn c = base();
        int pauses = 0;
        while (c.teardowns.isEmpty() && pauses < 8) {
            c.bytesPerSecond = 2_000_000L;
            run(c, 1_000L);
            c.bytesPerSecond = 0;
            run(c, 2 * W + 5_000L);
            pauses++;
        }
        assertEquals(List.of(ErrorCode.QUARANTINED), c.teardowns, "a client silent for 2W + 5 s at every pause was "
                + "not quarantined after " + pauses + " pauses");
        assertTrue(pauses <= 4, "quarantined only in pause " + pauses);
    }

    /**
     * A client that cancels its only watch while its queue is full, then reads everything, has a connection with
     * nothing to send: it is idle, not stalled, and is never counted, whether or not its transport reports the bytes
     * it writes (the {@code TransportSink.bytesWritten} default is a constant, and then only an accepted frame is
     * progress).
     */
    @ParameterizedTest(name = "reportsBytesWritten={0}")
    @ValueSource(booleans = {true, false})
    void anIdleConnectionAfterItsLastWatchIsCancelledIsNeverCounted(boolean reportsBytesWritten) {
        Verify10Conn c = base();
        c.reportsBytesWritten = reportsBytesWritten;
        run(c, 6_000L);
        assertEquals(64, c.queue.size(), "precondition: the queue is full");
        c.feed(new EdgeFrame.WatchCancel(1L));
        c.bytesPerSecond = Long.MAX_VALUE;
        run(c, 10 * W);
        assertEquals(List.of(), c.teardowns, c.teardownMessages.toString());
        assertEquals(List.of(), c.transitions, "an idle connection was counted as stalled");
        assertTrue(c.read.stream().anyMatch(f -> f instanceof EdgeFrame.WatchCanceled), "the cancel was confirmed");
    }
}
