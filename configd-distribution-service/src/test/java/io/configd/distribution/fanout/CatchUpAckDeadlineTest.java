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
 * The ack-lag rule around a catch-up (RFC 02 W8-6): the jump to a catch-up's position is not lag while the client
 * cannot have acknowledged it yet, but a catch-up the client never acknowledges is still re-sent once its deadline
 * passes, and commits delivered after it still count against {@code ackLagDemoteSeqs}.
 */
class CatchUpAckDeadlineTest {

    private static final long STORE_SEQ = 9_000L;

    private final FakeClock clock = new FakeClock(1_000L);
    private final RecordingTransportSink out = new RecordingTransportSink();
    private final FanOutBuffer buffer = new FanOutBuffer(64);
    private ConfigSnapshot store;

    CatchUpAckDeadlineTest() {
        buffer.startAfter(STORE_SEQ);
        store = new ConfigSnapshot(HamtMap.<String, VersionedValue>empty()
                .put("/a/k", new VersionedValue(bytes("v"), STORE_SEQ, 0L)), STORE_SEQ, 0L);
    }

    private static long deadlineMs(FanOutConfig config) {
        return config.catchUpAckDeadlineMs();
    }

    /** A lost or never-applied snapshot is re-sent at the deadline, not one millisecond earlier. */
    @Test
    void aCatchUpTheClientNeverAcknowledgesIsSentAgainAtItsDeadline() {
        FanOutConfig config = FanOutConfig.defaults();
        FanOutSessionCore core = core(config);
        core.onSubscribe(new EdgeFrame.Subscribe(true, List.of(), 0L, -1L, "edge-1"));
        long cutoverAt = clock.now();
        core.tick(cutoverAt);
        assertEquals(1, out.sentOfType(EdgeFrame.SnapshotEnd.class).size(), "precondition: the catch-up went out");

        for (long t = cutoverAt + 100; t < cutoverAt + deadlineMs(config); t += 100) {
            core.tick(t);
        }
        core.tick(cutoverAt + deadlineMs(config) - 1);
        assertEquals(0, core.demotionCount(), "demoted before the catch-up's acknowledgement deadline");

        core.tick(cutoverAt + deadlineMs(config));
        assertEquals(1, core.demotionCount(), "a catch-up nobody acknowledged was not re-sent at its deadline");
        assertEquals(DemotionEvent.REASON_ACK_LAG, core.lastDemotion().reason());
        core.tick(cutoverAt + deadlineMs(config) + 1);
        assertEquals(2, out.sentOfType(EdgeFrame.SnapshotEnd.class).size(), "the catch-up was not sent again");
    }

    /** While the catch-up's acknowledgement is pending, what was delivered after it still counts. */
    @Test
    void commitsDeliveredAfterTheCatchUpStillCountWhileItsAckIsPending() {
        FanOutConfig config = new FanOutConfig(64, 80, 64, 262_144, 2L, 250L, 5L, 1_048_576);
        FanOutSessionCore core = core(config);
        core.onSubscribe(new EdgeFrame.Subscribe(true, List.of(), 0L, -1L, "edge-1"));
        core.tick(clock.now()); // the catch-up at 9000
        for (long s = STORE_SEQ + 1; s <= STORE_SEQ + 3; s++) {
            commit(s);
        }
        core.tick(clock.now() + 1); // 9001..9003 go out: 3 past the catch-up, above the bound of 2
        assertEquals(0, core.demotionCount(), "precondition");
        core.tick(clock.now() + 2);
        assertEquals(1, core.demotionCount(), "three commits past an unacknowledged catch-up, with a bound of 2, did "
                + "not demote until the catch-up's deadline");
    }

    /**
     * A catch-up re-sent at its deadline that then goes to no watch (its drain owner was cancelled meanwhile) delivers
     * nothing, so the client has nothing to acknowledge and the session must not demote again on every sweep.
     */
    @Test
    void aCatchUpSentToNoWatchAfterADeadlineDemotionDoesNotDemoteAgain() {
        FanOutConfig config = FanOutConfig.defaults();
        List<ErrorCode> teardowns = new ArrayList<>();
        FanOutConnectionDriver driver = new FanOutConnectionDriver(Map.of(0, buffer),
                Map.of(0, new SnapshotReplaySource(() -> store)), new int[]{0}, t -> new int[]{0},
                WatchCursor.INITIAL_TOPOLOGY_EPOCH, out, config, FanOutSessionMetrics.NOOP, clock,
                new SlowConsumerGovernor(new SlowConsumerPolicyConfig(10_000L, 1_000, 1_000, 60_000L, 60_000L, 3,
                        3_600_000L, 3_600_000L, 4_096), FanOutSessionMetrics.NOOP), "edge-1",
                (c, m) -> teardowns.add(c), (p, r, t) -> true);
        feed(driver, new EdgeFrame.WatchCreate(1L, 0, EdgeFrame.WATCH_TARGET_FULL, new byte[0], WatchCursor.fromNow(),
                EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT));
        feed(driver, new EdgeFrame.WatchCreate(2L, 0, EdgeFrame.WATCH_TARGET_PREFIX, bytes("/a/"),
                WatchCursor.fromNow(), EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT));
        for (int i = 0; i < 3; i++) {
            clock.advance(10);
            driver.sweep(clock.now());
        }
        assertEquals(0, demotionNotices(), "precondition: no demotion before the deadline");

        clock.advance(deadlineMs(config)); // the client never acknowledged
        driver.sweep(clock.now());
        assertEquals(1, demotionNotices(), "precondition: the unacknowledged catch-up was re-sent at its deadline");
        feed(driver, new EdgeFrame.WatchCancel(1L)); // its owner goes before the re-sent catch-up is taken

        for (int i = 0; i < 20; i++) {
            clock.advance(10);
            driver.sweep(clock.now());
        }
        assertEquals(1, demotionNotices(), "a catch-up that went to no watch was charged to the client's ack lag");
        assertEquals(List.of(), teardowns);
        assertTrue(out.sentOfType(EdgeFrame.WatchSnapshotEnd.class).stream().filter(e -> e.watchId() == 2L).count()
                >= 2, "watch 2 was not sent its base again after the drain re-snapshotted");
    }

    /**
     * The same reset where no base follows the swallowed cutover: shard 1's catch-up was served to the drain owner (the
     * whole store), never acknowledged, and re-sent at its deadline; the owner then leaves, and the only other watch is
     * a key on shard 0, so the re-sent catch-up goes to no watch and no base of shard 1 is owed. The demotion set what
     * counts as delivered back to the acknowledged position, so the old catch-up does not stay delivered past its
     * deadline and the shard does not demote on every sweep.
     */
    @Test
    void aCatchUpResentToNoWatchWithNoBaseOwedDoesNotDemoteAgain() {
        Verify9Conn c = new Verify9Conn(2, 0L, FanOutConfig.defaults(), SlowConsumerPolicyConfig.defaults(),
                t -> t.targetKind() == EdgeFrame.WATCH_TARGET_KEY ? new int[]{0} : new int[]{0, 1});
        ConfigSnapshot s1 = c.stores.get(1);
        c.stores.put(1, new ConfigSnapshot(s1.data().put("/b/g1",
                new VersionedValue(bytes("x"), 9_000L, 0L)), 9_000L, 0L));
        c.rings.get(1).startAfter(9_000L);
        c.acking = false; // the catch-up is never acknowledged
        c.create(1L, "", true);
        c.createKey(2L, "/a/g0");
        for (int i = 0; i < 50; i++) {
            c.sweep(10);
        }
        assertTrue(c.basesFor(1L) >= 1, "precondition: the owner was served shard 1's catch-up");
        c.sweep(FanOutConfig.defaults().catchUpAckDeadlineMs()); // past its deadline: demoted and owed again
        assertEquals(1, c.demotionNotices(), "precondition: the unacknowledged catch-up was re-sent at its deadline");
        c.cancel(1L); // the owner leaves before the re-sent catch-up is taken
        for (int i = 0; i < 200; i++) {
            c.sweep(10);
        }
        assertEquals(1, c.demotionNotices(), "a catch-up re-sent to no watch, with no base owed, left the old one "
                + "counted as delivered past its deadline");
        assertEquals(List.of(), c.teardowns);
    }

    private FanOutSessionCore core(FanOutConfig config) {
        return new FanOutSessionCore(buffer, new SnapshotReplaySource(() -> store), out, config,
                FanOutSessionMetrics.NOOP, clock);
    }

    private void commit(long seq) {
        byte[] v = bytes("v" + seq);
        store = new ConfigSnapshot(store.data().put("/a/k", new VersionedValue(v, seq, 0L)), seq, 0L);
        buffer.publish(new CommitNotification(seq, 1_000L + seq, new ConfigDelta(seq - 1, seq,
                List.of(new ConfigMutation.Put("/a/k", v)))));
    }

    private static void feed(FanOutConnectionDriver driver, EdgeFrame frame) {
        driver.onInboundFrame(frame);
        driver.drainInboundCommands();
    }

    private long demotionNotices() {
        return out.sent().stream().filter(f -> f instanceof EdgeFrame.ErrorClose ec
                && ec.code() == ErrorCode.DEMOTED_TO_CATCHUP).count();
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
