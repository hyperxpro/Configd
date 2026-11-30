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
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A client that is sent a catch-up past {@code ackLagDemoteSeqs} is not demoted before it can acknowledge it (finding
 * V8-8). The catch-up of a fresh client, or of every watch of a reconnecting shared connection, moves the ack-lag basis
 * from the client's position to the shard's: on any shard that has seen more commits than the bound (8192 by default)
 * the client is behind by more than the bound until its {@code CURSOR_ACK} for the catch-up arrives, which cannot happen
 * within the sweep that sent it. Counting that as lag demoted the session on every sweep until the ack arrived, sending
 * the whole shard again each time, and under the default slow-consumer policy the third demotion quarantined the
 * identity. Driven on the driver's session-thread seam with the default config and policy, and a client that has not
 * acknowledged yet.
 */
class FreshClientCatchUpAckLagTest {

    private static final long STORE_SEQ = 9_000L;
    private static final int SWEEPS = 20;

    private final FakeClock clock = new FakeClock(1_000L);
    private final RecordingTransportSink out = new RecordingTransportSink();
    private final List<ErrorCode> teardowns = new ArrayList<>();
    private final FanOutBuffer buffer = new FanOutBuffer(64);
    private ConfigSnapshot store;

    FreshClientCatchUpAckLagTest() {
        buffer.startAfter(STORE_SEQ); // a node restarted with its store at 9000: the ring starts after it
        store = new ConfigSnapshot(HamtMap.<String, VersionedValue>empty()
                .put("/a/k", new VersionedValue(bytes("v"), STORE_SEQ, 0L))
                .put("/b/k", new VersionedValue(bytes("w"), 8_000L, 0L)), STORE_SEQ, 0L);
    }

    @Test
    void aFreshLegacySubscriberIsNotDemotedBeforeItCanAckItsFirstSnapshot() {
        FanOutConnectionDriver driver = new FanOutConnectionDriver(buffer, new SnapshotReplaySource(() -> store), out,
                FanOutConfig.defaults(), FanOutSessionMetrics.NOOP, clock,
                new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), FanOutSessionMetrics.NOOP), "edge-1",
                (c, m) -> teardowns.add(c));
        driver.onInboundFrame(new EdgeFrame.Subscribe(true, List.of(), 0L, -1L, "edge-1"));
        driver.drainInboundCommands();
        sweeps(driver);

        assertEquals(List.of(), teardowns, "a fresh subscriber was torn down before it could ack its first snapshot");
        assertEquals(0, driver.session().demotionCount(), "a fresh subscriber was demoted " + demotionNotices()
                + " times before it could ack its first snapshot, at " + STORE_SEQ);
        assertEquals(1, out.sentOfType(EdgeFrame.SnapshotEnd.class).size(), "the store was sent more than once");

        // The client applies the snapshot and acks it; the stream goes on from there.
        driver.onInboundFrame(new EdgeFrame.CursorAck(STORE_SEQ));
        driver.drainInboundCommands();
        commit(STORE_SEQ + 1, "/a/k", "v2");
        sweeps(driver);
        assertTrue(out.sentOfType(EdgeFrame.Notify.class).stream().anyMatch(n -> n.notifications().stream()
                .anyMatch(cn -> cn.seq() == STORE_SEQ + 1)), "the commit after the snapshot was not streamed");
        assertEquals(0, driver.session().demotionCount());
    }

    @Test
    void aSharedConnectionWhoseWatchesAllAskForTheirStateIsNotDemotedBeforeItCanAck() {
        FanOutConnectionDriver driver = new FanOutConnectionDriver(Map.of(0, buffer),
                Map.of(0, new SnapshotReplaySource(() -> store)), new int[]{0}, t -> new int[]{0},
                WatchCursor.INITIAL_TOPOLOGY_EPOCH, out, FanOutConfig.defaults(), FanOutSessionMetrics.NOOP, clock,
                new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), FanOutSessionMetrics.NOOP), "edge-1",
                (c, m) -> teardowns.add(c), (p, r, t) -> true);
        // A reconnect re-creates every watch of the connection with with_initial_snapshot (RFC 02 W8-6a).
        feed(driver, watch(1L, EdgeFrame.WATCH_TARGET_FULL, ""));
        feed(driver, watch(2L, EdgeFrame.WATCH_TARGET_PREFIX, "/a/"));
        feed(driver, watch(3L, EdgeFrame.WATCH_TARGET_KEY, "/b/k"));
        sweeps(driver);

        assertEquals(List.of(), teardowns, "the connection was torn down before it could ack its watches' bases");
        assertEquals(0, demotionNotices(), "the connection was demoted before it could ack its watches' bases");
        for (long id = 1; id <= 3; id++) {
            long watchId = id;
            assertEquals(1, out.sentOfType(EdgeFrame.WatchSnapshotEnd.class).stream()
                    .filter(e -> e.watchId() == watchId).count(), "watch " + id + " did not get exactly one base");
        }

        feed(driver, new EdgeFrame.CursorAck(STORE_SEQ));
        commit(STORE_SEQ + 1, "/a/k", "v2");
        sweeps(driver);
        assertTrue(out.sentOfType(EdgeFrame.WatchEvent.class).stream().anyMatch(e -> e.watchId() == 2L
                && e.s() == STORE_SEQ + 1), "the commit after the bases was not streamed");
        assertEquals(0, demotionNotices());
        assertEquals(List.of(), teardowns);
    }

    private void sweeps(FanOutConnectionDriver driver) {
        for (int i = 0; i < SWEEPS; i++) {
            clock.advance(10);
            driver.drainInboundCommands();
            driver.sweep(clock.now());
        }
    }

    private static void feed(FanOutConnectionDriver driver, EdgeFrame frame) {
        driver.onInboundFrame(frame);
        driver.drainInboundCommands();
    }

    private static EdgeFrame.WatchCreate watch(long id, int kind, String path) {
        return new EdgeFrame.WatchCreate(id, 0, kind, bytes(path), WatchCursor.fromNow(),
                EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT);
    }

    private void commit(long seq, String key, String value) {
        store = new ConfigSnapshot(store.data().put(key, new VersionedValue(bytes(value), seq, 0L)), seq, 0L);
        buffer.publish(new CommitNotification(seq, 1_000L + seq, new ConfigDelta(seq - 1, seq,
                List.of(new ConfigMutation.Put(key, bytes(value))))));
    }

    private long demotionNotices() {
        return out.sent().stream().filter(f -> f instanceof EdgeFrame.ErrorClose ec
                && ec.code() == ErrorCode.DEMOTED_TO_CATCHUP).count();
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
