package io.configd.distribution.fanout;

import io.configd.distribution.CommitNotification;
import io.configd.distribution.CommitNotificationSource;
import io.configd.distribution.FanOutBuffer;
import io.configd.distribution.ReplaySource;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 8, finding V8-4 (MEDIUM, CONFIRMED): one moment of a full outbound queue quarantines a multi-shard
 * watch connection's identity outright, because every shard core demotes separately and the governor counts each
 * demotion as a distinct distress event.
 *
 * <p><b>Clauses.</b> RFC 02 W8-6: backpressure reuses "the existing {@code CURSOR_ACK} flow-control and
 * {@code SlowConsumerGovernor} ladder (HEALTHY→SLOW→CATCHUP→QUARANTINED→UNHEALTHY)", per connection / identity; a driver
 * "MUST tolerate a {@code DEMOTED_TO_CATCHUP} notice ... and a {@code QUARANTINED} close (re-bootstrap after cooldown)".
 * {@code SlowConsumerPolicyConfig.demoteLimit} (default 3) is documented as "distress demotions ... within
 * {@code demoteWindowMs} that trip QUARANTINED". RFC 02 W6-3: a catch-up is per shard ("Only the lagging shard's
 * substream snapshots").
 *
 * <p><b>Scenario.</b> A FULL watch on a 3-shard connection (the aggregating endpoint, W4-5) with default policy. Every
 * shard commits once; the client is briefly slow, so the transport refuses offers for exactly one session sweep. Each
 * of the three shard cores is refused its {@code NOTIFY} in that sweep and demotes with {@code transport_block}; the
 * driver's demotion listener ({@code onDemotionEvent}) reports each to {@code SlowConsumerGovernor.onDemotion} under the
 * connection's single identity, so the window holds three distress demotions after one congestion episode and the
 * governor quarantines: the connection is torn down {@code QUARANTINED} and the identity is refused for the cooldown
 * (60 s), and three such moments within an hour make it {@code UNHEALTHY} (refused for an hour). Round 7 widened the
 * window in which every shard is refused together: while a refused control frame ({@code WATCH_CREATED},
 * {@code WATCH_CANCELED}) is held, {@code FanOutConnectionDriver.dataSink} refuses every data frame of every shard.
 *
 * <p><b>Consequence.</b> The slow-consumer ladder skips its rungs at {@code N >= demoteLimit} shards: a client that was
 * slow once (one GC pause, one burst) loses every watch on the connection for a minute, and every other connection of
 * the same identity (an edge fleet sharing a certificate) is refused admission meanwhile. At {@code N = 1} the same
 * moment is one demotion. Fix direction: count one distress event per connection per sweep (or per congestion
 * episode), not one per shard core.
 */
class Verify8FanOutQuarantineFindingTest {

    private final FakeClock clock = new FakeClock(1_000L);

    /** A transport that refuses every offer while {@code full}. */
    private static final class CongestibleSink implements TransportSink {
        final List<EdgeFrame> sent = new ArrayList<>();
        boolean full;

        @Override
        public boolean offer(EdgeFrame frame) {
            if (full) {
                return false;
            }
            sent.add(frame);
            return true;
        }

        @Override
        public void close(ErrorCode code, String message) {
        }
    }

    /** A FULL watch on a 3-shard connection under the default slow-consumer policy. */
    private final class Conn {
        static final int N = 3;
        final List<ErrorCode> teardowns = new ArrayList<>();
        final CongestibleSink out = new CongestibleSink();
        final FanOutBuffer[] buffers = new FanOutBuffer[N];
        final ConfigSnapshot[] stores = new ConfigSnapshot[N];
        final FanOutConnectionDriver driver;
        long seq;

        Conn() {
            Map<Integer, CommitNotificationSource> sources = new LinkedHashMap<>();
            Map<Integer, ReplaySource> replays = new LinkedHashMap<>();
            int[] gids = new int[N];
            for (int g = 0; g < N; g++) {
                final int gg = g;
                buffers[g] = new FanOutBuffer(64);
                stores[g] = new ConfigSnapshot(HamtMap.empty(), 0L, 0L);
                sources.put(g, buffers[g]);
                replays.put(g, new SnapshotReplaySource(() -> stores[gg]));
                gids[g] = g;
            }
            int[] all = gids.clone();
            driver = new FanOutConnectionDriver(sources, replays, gids, t -> all.clone(),
                    WatchCursor.INITIAL_TOPOLOGY_EPOCH, out, FanOutConfig.defaults(), FanOutSessionMetrics.NOOP, clock,
                    new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), FanOutSessionMetrics.NOOP), "edge-1",
                    (code, msg) -> teardowns.add(code), (p, r, t) -> true);
            driver.onInboundFrame(new EdgeFrame.WatchCreate(1L, 0, EdgeFrame.WATCH_TARGET_FULL, new byte[0],
                    WatchCursor.fromNow(), 0));
            driver.drainInboundCommands();
            driver.sweep(clock.now());
            assertTrue(out.sent.stream().anyMatch(f -> f instanceof EdgeFrame.WatchCreated), "precondition: created");
        }

        /** One commit per shard, then one sweep during which the client is momentarily not reading, then recovery. */
        void congestOnce() {
            seq++;
            for (int g = 0; g < N; g++) {
                byte[] v = ("v" + seq).getBytes(StandardCharsets.UTF_8);
                stores[g] = new ConfigSnapshot(stores[g].data().put("/g" + g + "/k", new VersionedValue(v, seq, 0L)),
                        seq, 0L);
                buffers[g].publish(new CommitNotification(seq, 1_000L + seq, new ConfigDelta(seq - 1, seq,
                        List.of(new ConfigMutation.Put("/g" + g + "/k", v)))));
            }
            out.full = true;
            clock.advance(10);
            driver.sweep(clock.now());
            out.full = false;
            for (int i = 0; i < 5; i++) {
                clock.advance(10);
                driver.drainInboundCommands();
                driver.sweep(clock.now());
            }
        }

        long demotionNotices() {
            return out.sent.stream().filter(f -> f instanceof EdgeFrame.ErrorClose ec
                    && ec.code() == ErrorCode.DEMOTED_TO_CATCHUP).count();
        }
    }

    @Test
    void oneCongestedSweepDoesNotQuarantineAMultiShardWatchConnection() {
        Conn c = new Conn();
        c.congestOnce();
        long demotionNotices = c.demotionNotices();
        assertTrue(demotionNotices > 0 || !c.teardowns.isEmpty(), "precondition: the congested sweep demoted");
        assertEquals(List.of(), c.teardowns, "one sweep of a full outbound queue (" + demotionNotices + " demotion "
                + "notices, one per shard core) quarantined the connection's identity: the governor counted each shard's "
                + "demotion as a separate distress event (demoteLimit " + SlowConsumerPolicyConfig.defaults().demoteLimit()
                + ")");
        assertEquals(Conn.N, demotionNotices, "every shard core still demotes and re-snapshots on its own");
    }

    /** The ladder still climbs: {@code demoteLimit} separate congested sweeps within the window quarantine. */
    @Test
    void demoteLimitCongestedSweepsStillQuarantineTheConnection() {
        Conn c = new Conn();
        int limit = SlowConsumerPolicyConfig.defaults().demoteLimit();
        for (int i = 1; i < limit; i++) {
            c.congestOnce();
            assertEquals(List.of(), c.teardowns, "quarantined after " + i + " congested sweeps");
        }
        c.congestOnce();
        assertEquals(List.of(ErrorCode.QUARANTINED), c.teardowns,
                limit + " congested sweeps within the demotion window must quarantine");
    }
}
