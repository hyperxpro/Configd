package io.configd.edge;

import io.configd.common.Clock;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.observability.MetricsRegistry;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-11 property of the edge's read-idle deadline (RFC 06 F6-8 as amended in round 10: "no server→client bytes"):
 * bytes are the only liveness signal, and inside a snapshot transfer nothing else bounds the wait. A server (or a path)
 * that delivers one byte of a snapshot chunk every 1.9 s keeps the edge attached for as long as it does so: the
 * staleness ladder reaches DISCONNECTED, but its re-bootstrap is suppressed while a snapshot is owed or in flight.
 * Recorded as the behaviour the round-10 rule chose (spec-conformant), with the control that a 2.1 s gap ends it.
 */
class Verify11EdgeDribblePropertyTest {

    private static final class FakeClock implements Clock {
        long now = 1_000_000L;

        @Override
        public long currentTimeMillis() {
            return now;
        }

        @Override
        public long nanoTime() {
            return now * 1_000_000L;
        }
    }

    private static EdgeClientCore coreMidSnapshot(FakeClock clock) {
        EdgeClientCore core = new EdgeClientCore(clock, null, new MetricsRegistry().counter("v11"),
                StrongReadKeyClass.DEFAULT, EdgeClientCore.FrameSink.NONE,
                EdgeClientCore.DEFAULT_HEARTBEAT_MS, EdgeClientCore.DEFAULT_SILENCE_FACTOR);
        core.onFrame(new EdgeFrame.SubscribeOk(9L, EdgeFrame.Mode.SNAPSHOT_FIRST, false));
        core.onFrame(new EdgeFrame.SnapshotBegin(9L, 1, 1 << 20));
        return core;
    }

    /** One byte every {@code gapMs}, ticking every 50 ms, for {@code totalMs}: the first directive's reason, or null. */
    private static String dribble(EdgeClientCore core, FakeClock clock, long gapMs, long totalMs) {
        long nextByte = clock.now + gapMs;
        for (long t = 0; t < totalMs; t += 50) {
            clock.now += 50;
            if (clock.now >= nextByte) {
                core.onInboundBytes(clock.now);
                nextByte += gapMs;
            }
            core.tick(clock.now);
            EdgeClientCore.ConnectionDirective d = core.pollDirective();
            if (d instanceof EdgeClientCore.ConnectionDirective.ReconnectNextEndpoint r) {
                return r.reason();
            }
        }
        return null;
    }

    @Test
    void aByteEvery1900MsInsideASnapshotKeepsTheEdgeAttachedForAnHour() {
        FakeClock clock = new FakeClock();
        EdgeClientCore core = coreMidSnapshot(clock);
        assertEquals(null, dribble(core, clock, 1_900L, 3_600_000L),
                "a reconnect directive bounded a dribbling snapshot after all");
        assertEquals(StalenessTracker.State.DISCONNECTED, core.stalenessState(), "the ladder is at DISCONNECTED");
        assertFalse(core.hasDirective());
    }

    @Test
    void aGapLongerThanTheDeadlineEndsIt() {
        FakeClock clock = new FakeClock();
        EdgeClientCore core = coreMidSnapshot(clock);
        String reason = dribble(core, clock, 2_100L, 60_000L);
        assertTrue(reason != null && reason.startsWith("server-silence"), "reason: " + reason);
    }
}
