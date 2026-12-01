package io.configd.distribution.fanout;

import io.configd.distribution.FanOutBuffer;
import io.configd.distribution.SnapshotReplaySource;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.ErrorCode;
import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The legacy SUBSCRIBE session's idle HEARTBEAT under backpressure (RFC 06 F6-8): a heartbeat the transport has no room
 * for is skipped and offered again at the next interval, never read as the transport being gone. A queue full of
 * frames already gives the client something to read, and a paced snapshot leaves the queue full when it ends. A client
 * that reads nothing is still torn down, by the driver's stall rule (RFC 02 W8-6), which covers legacy sessions too.
 */
class LegacyHeartbeatBackpressureTest {

    private static final long WINDOW_MS = SlowConsumerPolicyConfig.defaults().queueWarnWindowMs();

    private static final class RecordingMetrics implements FanOutSessionMetrics {
        final List<String> sessionClosedReasons = new ArrayList<>();
        int heartbeats;
        @Override public void onNotifyBatch(int n, int bytes) { }
        @Override public void onQueueDepth(int depth) { }
        @Override public void onSlowConsumerWarning() { }
        @Override public void onDemotion(String reason) { }
        @Override public void onSnapshotTransfer() { }
        @Override public void onHeartbeat() { heartbeats++; }
        @Override public void onSessionClosed(String reason) { sessionClosedReasons.add(reason); }
    }

    @Test
    void aRefusedHeartbeatIsSkippedUntilTheNextInterval() {
        FakeClock clock = new FakeClock(1_000L);
        RecordingTransportSink sink = new RecordingTransportSink();
        RecordingMetrics metrics = new RecordingMetrics();
        FanOutConfig cfg = new FanOutConfig(64, 80, 64, 262_144, 8_192L, 100L, 5L, 1_048_576);
        FanOutSessionCore s = new FanOutSessionCore(new FanOutBuffer(64),
                new SnapshotReplaySource(() -> new ConfigSnapshot(HamtMap.empty(), 0L, 0L)), sink, cfg, metrics,
                clock);
        s.onSubscribe(new EdgeFrame.Subscribe(true, List.of(), 0L, -1L, "edge-1"));
        assertEquals(FanOutSessionCore.SessionState.STREAMING, s.state(), "precondition: an empty store is TAIL");
        s.tick(1_000L); // anchors the cadence

        sink.refuse(f -> f instanceof EdgeFrame.Heartbeat); // the queue is full
        s.tick(1_100L);
        assertEquals(FanOutSessionCore.SessionState.STREAMING, s.state(), "a refused heartbeat closed the session");
        assertEquals(List.of(), metrics.sessionClosedReasons, "a refused heartbeat was counted as a session close");
        assertEquals(0, metrics.heartbeats, "a refused heartbeat was counted as sent");

        sink.refuse(null); // room again
        s.tick(1_150L);
        s.tick(1_199L);
        assertEquals(List.of(), sink.sentOfType(EdgeFrame.Heartbeat.class), "the skipped heartbeat was re-offered "
                + "before the next interval");
        s.tick(1_200L);
        assertEquals(1, sink.sentOfType(EdgeFrame.Heartbeat.class).size(), "the next interval's heartbeat");
        assertEquals(1, metrics.heartbeats);
        assertFalse(sink.closed(), "the transport was closed");
    }

    /** An idle legacy session whose client reads nothing: its heartbeats fill the queue, then are refused. */
    @Test
    void anIdleLegacyClientThatReadsNothingIsQuarantined() {
        Verify10Conn c = new Verify10Conn(1, FanOutConfig.defaults(), SlowConsumerPolicyConfig.defaults());
        c.bytesPerSecond = 0;
        c.subscribeLegacy();
        long filledAt = -1;
        long t = 0;
        for (; t < 20 * WINDOW_MS && c.teardowns.isEmpty(); t += 50) {
            c.sweep(50);
            if (filledAt < 0 && c.queue.size() >= c.queueFrames) {
                filledAt = t;
            }
        }
        assertTrue(filledAt >= 0, "precondition: the heartbeats filled the queue");
        assertEquals(List.of(ErrorCode.QUARANTINED), c.teardowns, "an idle legacy client that read nothing was not "
                + "torn down; session " + c.driver.session().state());
        assertTrue(t - filledAt <= 3 * WINDOW_MS + 1_000L, "quarantined " + (t - filledAt) + " ms after the queue "
                + "filled");
    }

    /** A legacy client that reads nothing of its snapshot: the snapshot's chunks are refused, then its heartbeats. */
    @Test
    void aLegacyClientThatReadsNothingOfItsSnapshotIsQuarantined() {
        Verify10Conn c = new Verify10Conn(1, FanOutConfig.defaults(), SlowConsumerPolicyConfig.defaults());
        c.seedStore(0, 96, 512 * 1024, 5_000L); // 48 chunks of 1 MiB, within the 64-frame queue
        c.bytesPerSecond = 0;
        c.subscribeLegacy();
        long t = 0;
        for (; t < 20 * WINDOW_MS && c.teardowns.isEmpty(); t += 50) {
            c.sweep(50);
        }
        assertEquals(List.of(ErrorCode.QUARANTINED), c.teardowns, "a legacy client that read nothing of its snapshot "
                + "was not torn down; session " + c.driver.session().state());
        assertTrue(t <= 4 * WINDOW_MS, "quarantined " + t + " ms in");
        assertEquals(List.of(), c.read, "precondition: the client read nothing");
    }
}
