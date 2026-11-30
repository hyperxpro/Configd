package io.configd.distribution.fanout;

import io.configd.distribution.FanOutBuffer;
import io.configd.distribution.SnapshotReplaySource;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.ErrorCode;
import io.configd.distribution.wire.WatchCursor;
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
 * Verification round 8, finding V8-5 (MEDIUM, CONFIRMED; found by {@code Verify8EndToEndWatchModelTest} seed 9317895):
 * once a shard's drain owner is gone, the shard's catch-up is swallowed but still counted as delivered, so the core
 * ack-lag-demotes again in the same tick, forever, and the bases its other watches are owed are never sent.
 *
 * <p><b>Clauses.</b> RFC 02 W5-10: "the drain's own catch-up goes to the watch that started the drain, if that watch is
 * live and covers the shard, and every other watch that covers the shard is sent a base of its own"; W8-6a: "a
 * subsequent watch that sets {@code with_initial_snapshot} still gets one ... the serving node sends it a
 * {@code WATCH_SNAPSHOT_*} substream of its own per such shard"; W8-6 (the slow-consumer ladder demotes a consumer that
 * does not ack, not one that was sent nothing).
 *
 * <p><b>Scenario.</b> One shard whose store is at 9000 (past the default {@code ackLagDemoteSeqs} of 8192; any shard
 * that has seen that many commits). Two watches share a connection, both asking for their initial state (an
 * application's own request, or the shared-connection reconnect of round 7, which re-creates every watch with
 * {@code with_initial_snapshot}): watch 1 starts the drain ({@code SNAPSHOT_FIRST}, the core's catch-up is its base);
 * watch 2 is owed a base of its own ({@code WatchMultiplexSink.oweBase}). Watch 1 is cancelled before the catch-up is
 * sent. Then, every tick: the core's catch-up goes to no watch ({@code ownerServedHere} is false, round 7) but its
 * cutover sets {@code highestDeliveredSeq = 9000} while {@code lastAckedSeq} stays 0 (the client was sent nothing, so
 * it cannot ack), the ack-lag check in {@code drainStreaming} demotes again in the same tick, and the core is back in
 * {@code CATCHUP} before the next sweep; {@code FanOutConnectionDriver.sweep} flushes owed bases only while the core
 * is {@code STREAMING} at the start of a sweep, so watch 2's base is never sent.
 *
 * <p><b>Consequence.</b> Under the default slow-consumer policy the third demotion quarantines the identity: the
 * connection is torn down {@code QUARANTINED} and every watch of the identity is refused for the 60 s cooldown, though
 * the client was never slow (it was cancelling a watch). Under a policy with a higher demote limit the connection
 * stays up and watch 2 is wedged for good: no base, no event, and every bookmark omits the shard. Fix direction: a
 * swallowed catch-up delivers nothing, so do not count it in {@code highestDeliveredSeq} (or treat it as acknowledged),
 * and let owed bases go out between a catch-up's cutover and the core's next drain.
 */
class Verify8OwnerlessCatchUpFindingTest {

    @Test
    void aSiblingGetsItsBaseAfterTheDrainOwnerIsCancelledUnderTheDefaultPolicy() {
        Run run = new Run(SlowConsumerPolicyConfig.defaults());
        run.play();
        assertEquals(List.of(), run.teardowns, "the connection was torn down although the client never fell behind: "
                + "the swallowed catch-up of a cancelled owner kept ack-lag-demoting the shard ("
                + run.demotionNotices() + " demotions)");
        assertTrue(run.baseEndedFor(2L), "watch 2 never got the base it is owed: " + run.out.sent().size() + " frames");
        assertEquals(0, run.demotionNotices(), "a catch-up that went to no watch was charged to the client's ack lag");
    }

    /**
     * The other half of the fix: a base owed when a catch-up cuts over goes out before the shard's drain moves on. Here
     * the drain owner's own catch-up is sent (to watch 1) and lands past the ack-lag bound, as on a shared connection's
     * reconnect where every watch asks for its initial state; the client acks nothing yet. Watch 2's base must be on the
     * wire before the drain runs again, whatever that drain then decides.
     */
    @Test
    void aBaseOwedAtACutoverGoesOutBeforeTheDrainMovesOn() {
        Run run = new Run(new SlowConsumerPolicyConfig(10_000L, 1_000, 1_000, 60_000L, 60_000L, 3, 3_600_000L,
                3_600_000L, 4_096));
        run.feed(new EdgeFrame.WatchCreate(1L, 0, EdgeFrame.WATCH_TARGET_FULL, new byte[0], WatchCursor.fromNow(),
                EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT));
        run.feed(new EdgeFrame.WatchCreate(2L, 0, EdgeFrame.WATCH_TARGET_PREFIX,
                "/a/".getBytes(StandardCharsets.UTF_8), WatchCursor.fromNow(),
                EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT));
        for (int i = 0; i < 4; i++) {
            run.clock.advance(20);
            run.driver.sweep(run.clock.now());
        }
        List<EdgeFrame> sent = run.out.sent();
        int ownerEnd = indexOf(sent, f -> f instanceof EdgeFrame.WatchSnapshotEnd e && e.watchId() == 1L);
        int siblingEnd = indexOf(sent, f -> f instanceof EdgeFrame.WatchSnapshotEnd e && e.watchId() == 2L);
        int demoted = indexOf(sent, f -> f instanceof EdgeFrame.ErrorClose ec
                && ec.code() == ErrorCode.DEMOTED_TO_CATCHUP);
        assertTrue(ownerEnd >= 0, "precondition: the drain owner's catch-up went out");
        assertTrue(siblingEnd > ownerEnd && (demoted < 0 || siblingEnd < demoted), "watch 2's owed base did not go out "
                + "between the catch-up's cutover and the drain's next run (owner END at " + ownerEnd + ", watch 2 END at "
                + siblingEnd + ", demotion notice at " + demoted + ")");
    }

    private static int indexOf(List<EdgeFrame> frames, java.util.function.Predicate<EdgeFrame> p) {
        for (int i = 0; i < frames.size(); i++) {
            if (p.test(frames.get(i))) {
                return i;
            }
        }
        return -1;
    }

    @Test
    void aSiblingGetsItsBaseAfterTheDrainOwnerIsCancelledUnderALenientPolicy() {
        Run run = new Run(new SlowConsumerPolicyConfig(10_000L, 1_000, 1_000, 60_000L, 60_000L, 3, 3_600_000L,
                3_600_000L, 4_096));
        run.play();
        assertTrue(run.baseEndedFor(2L), "watch 2 never got the base it is owed after " + Run.SWEEPS + " sweeps ("
                + run.demotionNotices() + " demotion notices, teardowns " + run.teardowns + "): the shard re-snapshots "
                + "for a cancelled owner forever and owed bases wait for a STREAMING core");
    }

    private static final class Run {
        static final int SWEEPS = 60;
        final FakeClock clock = new FakeClock(1_000L);
        final RecordingTransportSink out = new RecordingTransportSink();
        final List<ErrorCode> teardowns = new ArrayList<>();
        final FanOutConnectionDriver driver;

        Run(SlowConsumerPolicyConfig policy) {
            FanOutBuffer buffer = new FanOutBuffer(64);
            buffer.startAfter(9_000L); // a node restarted with its store at 9000: the ring starts after it
            HamtMap<String, VersionedValue> data = HamtMap.<String, VersionedValue>empty()
                    .put("/a/k", new VersionedValue("v".getBytes(StandardCharsets.UTF_8), 9_000L, 0L))
                    .put("/b/k", new VersionedValue("w".getBytes(StandardCharsets.UTF_8), 8_000L, 0L));
            ConfigSnapshot store = new ConfigSnapshot(data, 9_000L, 0L);
            driver = new FanOutConnectionDriver(Map.of(0, buffer), Map.of(0, new SnapshotReplaySource(() -> store)),
                    new int[]{0}, t -> new int[]{0}, WatchCursor.INITIAL_TOPOLOGY_EPOCH, out, FanOutConfig.defaults(),
                    FanOutSessionMetrics.NOOP, clock, new SlowConsumerGovernor(policy, FanOutSessionMetrics.NOOP),
                    "edge-1", (code, msg) -> teardowns.add(code), (p, r, t) -> true);
        }

        void play() {
            feed(new EdgeFrame.WatchCreate(1L, 0, EdgeFrame.WATCH_TARGET_FULL, new byte[0], WatchCursor.fromNow(),
                    EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT));
            feed(new EdgeFrame.WatchCreate(2L, 0, EdgeFrame.WATCH_TARGET_PREFIX,
                    "/a/".getBytes(StandardCharsets.UTF_8), WatchCursor.fromNow(),
                    EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT));
            feed(new EdgeFrame.WatchCancel(1L)); // the application closes watch 1
            assertTrue(out.sent().stream().anyMatch(f -> f instanceof EdgeFrame.WatchCreated c && c.watchId() == 2L
                    && c.shards().get(0).mode() == EdgeFrame.Mode.SNAPSHOT_FIRST), "precondition: watch 2 is owed a base");
            for (int i = 0; i < SWEEPS && teardowns.isEmpty(); i++) {
                clock.advance(20);
                driver.sweep(clock.now());
                // A conforming client acks the highest position it holds: watch 2 holds nothing until its base.
                long ack = baseEndedFor(2L) ? 9_000L : 0L;
                feed(new EdgeFrame.CursorAck(ack));
            }
        }

        void feed(EdgeFrame frame) {
            driver.onInboundFrame(frame);
            driver.drainInboundCommands();
        }

        boolean baseEndedFor(long watchId) {
            return out.sent().stream().anyMatch(f -> f instanceof EdgeFrame.WatchSnapshotEnd e && e.watchId() == watchId);
        }

        long demotionNotices() {
            return out.sent().stream().filter(f -> f instanceof EdgeFrame.ErrorClose ec
                    && ec.code() == ErrorCode.DEMOTED_TO_CATCHUP).count();
        }
    }
}
