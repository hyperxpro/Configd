package io.configd.distribution.fanout;

import io.configd.distribution.CommitNotification;
import io.configd.distribution.FanOutBuffer;
import io.configd.distribution.ReplaySource;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigMutation;
import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RFC 02 W6-1 / W6-3 and RFC 06 F10-1f on the session engine: a node whose ring started after its store's version
 * answers a cursor it cannot serve contiguously with a snapshot, says it holds data, and demotes a streaming session
 * the store jumped past, at once and as a genuine gap.
 */
class RestartedRingSubscribeTest {

    private final FakeClock clock = new FakeClock(1_000L);
    private final RecordingTransportSink sink = new RecordingTransportSink();

    private static ReplaySource replayAt(long seq) {
        ConfigSnapshot snap = new ConfigSnapshot(HamtMap.empty(), seq, 0L);
        return () -> new ReplaySource.Replay(snap, seq);
    }

    private static CommitNotification note(long seq) {
        return new CommitNotification(seq, 1_000L + seq, new ConfigDelta(seq - 1, seq,
                List.of(new ConfigMutation.Put("k" + seq, ("v" + seq).getBytes(StandardCharsets.UTF_8)))));
    }

    private EdgeFrame.SubscribeOk subscribeAt(FanOutBuffer buffer, long replaySeq, long cursor) {
        sink.clear();
        FanOutSessionCore core = new FanOutSessionCore(buffer, replayAt(replaySeq), sink, FanOutConfig.defaults(),
                FanOutSessionMetrics.NOOP, clock);
        core.onSubscribe(new EdgeFrame.Subscribe(true, List.of(), cursor, -1L, "edge-1"));
        return sink.sentOfType(EdgeFrame.SubscribeOk.class).get(0);
    }

    @Test
    void aRestartedNodeAnswersEveryCursorItCannotTailWithASnapshot() {
        FanOutBuffer restarted = new FanOutBuffer(64);
        restarted.startAfter(5);

        EdgeFrame.SubscribeOk fresh = subscribeAt(restarted, 5, 0);
        assertEquals(EdgeFrame.Mode.SNAPSHOT_FIRST, fresh.mode(), "a cursor-0 SUBSCRIBE to a node holding data");
        assertEquals(5L, fresh.latestSeq(), "the frontier is the restored version, not an empty ring's -1");

        assertEquals(EdgeFrame.Mode.SNAPSHOT_FIRST, subscribeAt(restarted, 5, 3).mode(),
                "commits 4 and 5 are in the store, not the ring");
        assertEquals(EdgeFrame.Mode.TAIL, subscribeAt(restarted, 5, 5).mode(), "a caught-up resume tails");
    }

    @Test
    void aSnapshotInstallUnderAStreamingSessionDemotesItAtOnce() {
        FanOutBuffer buffer = new FanOutBuffer(64);
        buffer.publish(note(1));
        FanOutSessionCore core = new FanOutSessionCore(buffer, replayAt(10), sink, FanOutConfig.defaults(),
                FanOutSessionMetrics.NOOP, clock);
        core.onSubscribe(new EdgeFrame.Subscribe(true, List.of(), 1L, -1L, "edge-1"));
        core.tick(clock.now());
        assertEquals(FanOutSessionCore.SessionState.STREAMING, core.state());

        buffer.startAfter(10); // the follower installed a snapshot at 10
        buffer.publish(note(11));
        core.tick(clock.now());

        assertEquals(1, core.demotionCount(), "the first read after the jump is a genuine gap, not a transient race");
        assertEquals(DemotionEvent.REASON_GAP, core.lastDemotion().reason());
        core.tick(clock.now());
        EdgeFrame.SnapshotEnd end = sink.sentOfType(EdgeFrame.SnapshotEnd.class).get(0);
        assertEquals(10L, end.snapshotSeq(), "re-based on the store, never streamed 11 onto a cursor at 1");
        List<EdgeFrame> sent = sink.sent();
        int snapshotEnd = sent.indexOf(end);
        for (int i = 0; i < snapshotEnd; i++) {
            if (sent.get(i) instanceof EdgeFrame.Notify n) {
                assertTrue(n.notifications().stream().noneMatch(c -> c.seq() == 11),
                        "11 streamed before the snapshot it follows");
            }
        }
    }

    /**
     * RFC 02 W5-10a / W6-1 in the window between a snapshot install and the history floor it raises: the ring has
     * recorded nothing and has no floor yet, but the store is at 3. TAIL at 0 would be the shard's empty base, so the
     * store decides: a cursor below it is a snapshot, the frontier is 3, and a cursor at it tails.
     */
    @Test
    void anUnrecordedRingOverAStoreThatHoldsDataNeverAnswersTailAtZero() {
        FanOutBuffer neverRecorded = new FanOutBuffer(64);

        EdgeFrame.SubscribeOk fresh = subscribeAt(neverRecorded, 3, 0);
        assertEquals(EdgeFrame.Mode.SNAPSHOT_FIRST, fresh.mode(), "a cursor-0 SUBSCRIBE to a shard whose store is at 3");
        assertEquals(3L, fresh.latestSeq(), "the frontier is the store's, not an empty ring's -1");
        assertEquals(EdgeFrame.Mode.SNAPSHOT_FIRST, subscribeAt(neverRecorded, 3, 2).mode(),
                "commit 3 is in the store, and the ring will never hold it");
        assertEquals(EdgeFrame.Mode.TAIL, subscribeAt(neverRecorded, 3, 3).mode(), "a cursor at the store tails");

        EdgeFrame.SubscribeOk empty = subscribeAt(neverRecorded, 0, 0);
        assertEquals(EdgeFrame.Mode.TAIL, empty.mode(), "a shard that holds nothing is still TAIL at 0 (W5-10a)");
        assertEquals(-1L, empty.latestSeq());
    }
}
