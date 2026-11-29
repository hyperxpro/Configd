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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 7, server fan-out findings (failing on purpose), each driven on the driver's session-thread seam
 * ({@code drainInboundCommands} + {@code sweep}) so the schedule is exact.
 *
 * <ul>
 *   <li><b>V7-3 (LOW, CONFIRMED)</b> {@link #noFrameForACanceledWatchAfterItsCancelWasProcessed}: RFC 02 W5-8 "The
 *       server MUST stop emitting frames for that {@code watch_id} after it processes the cancel". Scenario: the drain
 *       owner (watch 1) cancels and is acknowledged; a sibling keeps the drain alive; the shard then falls behind its
 *       ring (W6-3). {@code WatchMultiplexSink} tags the drain's re-snapshot with the fixed
 *       {@code snapshotOwnerWatchId} (by design, see its Javadoc), so a whole {@code WATCH_SNAPSHOT_*} substream,
 *       filtered to the canceled watch's target, goes out for a {@code watch_id} that was canceled long before.
 *       Consequence: bandwidth and client buffering for a watch nobody holds (the client drops it), on every
 *       re-snapshot for the rest of the connection; with a FULL owner that is the whole shard each time. Fix
 *       direction: when the owner is gone, skip the core's snapshot frames (the siblings already get their own
 *       bases from {@code flushBases}), or re-home ownership to a live watch and owe it a base.</li>
 *   <li><b>V7-4 (LOW, CONFIRMED)</b> {@link #noSnapshotIsTaggedWithAWatchForAShardItDoesNotCover}: RFC 02 W2-8 ("tag
 *       every server→client watch frame with the {@code watch_id} it belongs to"), W5-5/W5-10 (a catch-up substream
 *       is for a covered shard in {@code SNAPSHOT_FIRST}). Scenario: the drain owner is a KEY watch on shard 0; a PREFIX
 *       sibling covers shards 0 and 1; shard 1 falls behind its ring. Shard 1's core re-snapshots and its sink tags
 *       the substream with the KEY watch's id and gid 1, a shard that watch never covered. Consequence: the reference
 *       client ({@code WatchSession.handleWatchSnapshotEnd}) does not check coverage, so it emits a {@code BASE} event
 *       for shard 1 to an application that watches one key of shard 0 and adds a gid-1 component to the cursor it
 *       persists and reports. Fix direction: only tag a shard's core snapshot with an owner that covers the shard
 *       (else drop it), and have the client refuse a substream for an uncovered gid.</li>
 *   <li><b>V7-5 (LOW, CONFIRMED for the schedule, PLAUSIBLE in the field)</b>
 *       {@link #aShardThatHoldsDataIsNeverServedTailAtZeroToABaseRequest}: RFC 02 W5-10a ("A shard with no data has
 *       no snapshot to send: asked for its base, it is served {@code TAIL} at {@code latest_seq = 0}") and W6-1 ("a
 *       shard's buffer holds only what it recorded: after ... a snapshot install that moved its store past it, it
 *       answers every cursor below that version with {@code Gap}"). Scenario: a node whose ring has never recorded
 *       a commit installs a snapshot (its store jumps from 0 to 3); before the state machine's snapshot listener
 *       raises the ring's history floor, a client's first watch asks {@code with_initial_snapshot}.
 *       {@code FanOutSessionCore.decideMode} sees {@code latestSeq() < 0} (an empty ring, floor 0) and answers TAIL at
 *       0. Consequence: a conforming client takes that as the shard's empty base and tells the application every key
 *       it held in the shard is gone (spurious deletes: a credential revoked, a route withdrawn); the real base
 *       arrives a sweep later once the floor rises and the drain demotes. The window is the gap between
 *       {@code restoreSnapshot}'s store swap and {@code notifySnapshotListeners} on the apply thread, so it needs that
 *       interleaving with the session thread. Fix direction: decide "holds data" from the store
 *       ({@code ReplaySource}), as {@code emitSubsequentWatchCreated} already does, not from the ring.</li>
 *   <li><b>V7-8 (MEDIUM, CONFIRMED)</b> {@link #aWatchCreatedIsNeverLostToAFullTransport} and
 *       {@link #aRevocationIsNeverLostToAFullTransport}: RFC 02 W5-5 ("A successful, authorized {@code WATCH_CREATE}
 *       is acknowledged by exactly one {@code WATCH_CREATED}, which MUST be the first frame the server emits for that
 *       {@code watch_id}"), W7-5/W7-7 (an unauthorized or revoked watch MUST be terminated by a
 *       {@code WATCH_CANCELED(NOT_AUTHORIZED)}), W5-9. {@code FanOutConnectionDriver} offers every router-originated
 *       frame ({@code WATCH_CREATED}, every {@code WATCH_CANCELED}: rejects, {@code STALE_TOPOLOGY}, revocations,
 *       cancel acks) with {@code transportSink.offer(...)} and ignores the result, and both transports' offers are
 *       bounded and non-blocking ({@code FanOutServer} 64 frames, {@code NettyFanOutServer} the same bound), so a full
 *       outbound queue drops it silently while the driver's state moves on. Scenarios: (1) a watch created on a shared
 *       connection whose queue is momentarily full is registered and served (its base, its events) but never
 *       acknowledged, so the client's {@code awaitCreated} never completes, its covered-shard set is never recorded,
 *       and an empty shard's base (TAIL at 0 in {@code WATCH_CREATED}) never reaches the application; a refused
 *       create's {@code WATCH_CANCELED} lost the same way leaves the client waiting forever; (2) a revocation whose
 *       {@code WATCH_CANCELED(NOT_AUTHORIZED)} is refused removes the watch from the registry anyway: the client is
 *       never told, receives nothing more for it, and cannot tell it from an idle watch (no progress either). Fix
 *       direction: queue router frames in the driver and retry them ahead of data on the next sweep (as the core
 *       does for its demotion notice), or tear the connection down when one is refused, never drop it.</li>
 * </ul>
 */
@Tag("verify7-finding")
class Verify7FanOutFindingTest {

    private final FakeClock clock = new FakeClock(1_000L);
    private final RecordingTransportSink out = new RecordingTransportSink();
    private Shard[] shards;
    private FanOutConnectionDriver driver;

    private void setup(int n, int capacity) {
        setup(n, capacity, (p, r, t) -> true);
    }

    private void setup(int n, int capacity, WatchAuthorizer authorizer) {
        shards = new Shard[n];
        Map<Integer, CommitNotificationSource> sources = new LinkedHashMap<>();
        Map<Integer, ReplaySource> replays = new LinkedHashMap<>();
        int[] gids = new int[n];
        for (int g = 0; g < n; g++) {
            shards[g] = new Shard(capacity);
            sources.put(g, shards[g].buffer);
            replays.put(g, new SnapshotReplaySource(shards[g]::snapshot));
            gids[g] = g;
        }
        int[] all = gids.clone();
        ShardResolver resolver = t -> t.targetKind() == EdgeFrame.WATCH_TARGET_KEY
                ? new int[]{Integer.parseInt(t.path().substring(2, 3))} : all.clone();
        driver = new FanOutConnectionDriver(sources, replays, gids, resolver, WatchCursor.INITIAL_TOPOLOGY_EPOCH, out,
                FanOutConfig.defaults(), FanOutSessionMetrics.NOOP, clock,
                new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), FanOutSessionMetrics.NOOP), "edge-1",
                (c, m) -> { }, authorizer);
    }

    @Test
    void noFrameForACanceledWatchAfterItsCancelWasProcessed() {
        setup(1, 4);
        feed(create(1, EdgeFrame.WATCH_TARGET_FULL, "", 0));
        shards[0].put("/g0/a", "a1");
        sweep();
        feed(create(2, EdgeFrame.WATCH_TARGET_PREFIX, "/g0/", 0)); // the sibling keeps the drain alive
        sweep();
        feed(new EdgeFrame.WatchCancel(1));
        int ackAt = out.sent().size();
        assertTrue(out.sent().stream().anyMatch(f -> f instanceof EdgeFrame.WatchCanceled c && c.watchId() == 1
                && c.code() == ErrorCode.SERVER_SHUTDOWN), "precondition: the cancel was processed and acknowledged");

        for (int i = 0; i < 10; i++) {
            shards[0].put("/g0/n" + i, "x"); // past the ring: the drain falls behind (W6-3)
        }
        for (int i = 0; i < 6; i++) {
            sweep();
        }
        List<EdgeFrame> after = out.sent().subList(ackAt, out.sent().size());
        assertTrue(after.stream().anyMatch(f -> idOf(f) == 2L), "precondition: the sibling is still served");
        List<String> forCanceled = after.stream().filter(f -> idOf(f) == 1L).map(f -> f.type().toString()).toList();
        assertEquals(List.of(), forCanceled, "frames for watch 1 after its WATCH_CANCEL was processed and acknowledged"
                + " (W5-8): the drain's re-snapshot is still tagged with the canceled owner's watch_id");
    }

    @Test
    void noSnapshotIsTaggedWithAWatchForAShardItDoesNotCover() {
        setup(2, 4);
        feed(create(1, EdgeFrame.WATCH_TARGET_KEY, "/g0/a", 0)); // covers shard 0 only, owns every drain
        feed(create(2, EdgeFrame.WATCH_TARGET_PREFIX, "/g", 0)); // covers shards 0 and 1
        sweep();
        EdgeFrame.WatchCreated created = out.sentOfType(EdgeFrame.WatchCreated.class).get(0);
        assertEquals(List.of(0), created.shards().stream().map(EdgeFrame.ShardMode::gid).toList(),
                "precondition: watch 1 covers shard 0 only");
        for (int i = 0; i < 10; i++) {
            shards[1].put("/g1/n" + i, "x"); // shard 1's drain falls behind its ring
        }
        for (int i = 0; i < 6; i++) {
            sweep();
        }
        List<String> uncovered = out.sent().stream()
                .filter(f -> idOf(f) == 1L && gidOf(f) == 1)
                .map(f -> f.type().toString()).toList();
        assertEquals(List.of(), uncovered, "watch 1 (a KEY on shard 0) was sent a WATCH_SNAPSHOT_* substream for "
                + "shard 1, which it does not cover (W2-8, W5-10)");
    }

    @Test
    void aShardThatHoldsDataIsNeverServedTailAtZeroToABaseRequest() {
        setup(1, 16);
        // A snapshot install on a node whose ring never recorded anything: the store jumps to 3, the floor follows
        // on the snapshot listener, which has not run yet.
        shards[0].install("/g0/a", "a1");
        shards[0].install("/g0/b", "b2");
        shards[0].install("/g0/c", "c3");
        feed(create(1, EdgeFrame.WATCH_TARGET_PREFIX, "/g0/", EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT));
        EdgeFrame.WatchCreated created = out.sentOfType(EdgeFrame.WatchCreated.class).get(0);
        shards[0].buffer.startAfter(shards[0].seq); // the listener runs
        for (int i = 0; i < 4; i++) {
            sweep();
        }
        assertEquals(EdgeFrame.Mode.SNAPSHOT_FIRST, created.shards().get(0).mode(),
                "a shard whose store holds data at 3 was served " + created.shards().get(0)
                        + ", which a client takes as the shard's EMPTY base (W5-10a) and deletes every key it held there;"
                        + " the real base follows at " + out.sentOfType(EdgeFrame.WatchSnapshotEnd.class).stream()
                        .map(EdgeFrame.WatchSnapshotEnd::snapshotSeq).toList());
    }

    @Test
    void aWatchCreatedIsNeverLostToAFullTransport() {
        setup(1, 64);
        feed(create(1, EdgeFrame.WATCH_TARGET_FULL, "", 0));
        shards[0].put("/g0/a", "a1");
        sweep();
        out.blockNextOffers(1); // the bounded outbound queue is full for one offer, as under a busy shared drain
        feed(create(2, EdgeFrame.WATCH_TARGET_PREFIX, "/g0/", EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT));
        shards[0].put("/g0/b", "b2");
        for (int i = 0; i < 4; i++) {
            sweep();
        }
        List<String> forTwo = out.sent().stream().filter(f -> idOf(f) == 2L).map(f -> f.type().toString()).toList();
        assertTrue(!forTwo.isEmpty(), "precondition: watch 2 is being served");
        assertEquals("WATCH_CREATED", forTwo.get(0), "the first frame for watch 2 must be its WATCH_CREATED (W5-5); "
                + "the driver dropped the refused one and served the watch anyway: " + forTwo);
    }

    @Test
    void aRevocationIsNeverLostToAFullTransport() {
        java.util.concurrent.atomic.AtomicLong version = new java.util.concurrent.atomic.AtomicLong(1);
        java.util.concurrent.atomic.AtomicBoolean grantB = new java.util.concurrent.atomic.AtomicBoolean(true);
        setup(1, 64, new WatchAuthorizer() {
            @Override
            public boolean authorizeWatch(String principal, java.util.Set<String> roles, WatchTarget target) {
                return !target.path().startsWith("/g0/b") || grantB.get();
            }

            @Override
            public long policyVersion() {
                return version.get();
            }
        });
        feed(create(1, EdgeFrame.WATCH_TARGET_PREFIX, "/g0/a", 0));
        feed(create(2, EdgeFrame.WATCH_TARGET_PREFIX, "/g0/b", 0));
        sweep();
        grantB.set(false);
        version.incrementAndGet(); // an ACL reload revokes watch 2's grant
        out.blockNextOffers(1);
        driver.maybeReauthorizeWatches();
        shards[0].put("/g0/b1", "x");
        shards[0].put("/g0/a1", "y");
        for (int i = 0; i < 4; i++) {
            sweep();
            driver.maybeReauthorizeWatches();
        }
        assertTrue(out.sent().stream().anyMatch(f -> f instanceof EdgeFrame.WatchEvent e && e.watchId() == 1L),
                "precondition: the connection and watch 1 stream on");
        assertTrue(out.sent().stream().anyMatch(f -> f instanceof EdgeFrame.WatchCanceled c && c.watchId() == 2L
                        && c.code() == ErrorCode.NOT_AUTHORIZED),
                "watch 2 was revoked (removed from the registry, sent nothing more) but its WATCH_CANCELED("
                        + "NOT_AUTHORIZED) was refused by the full transport and never re-sent: the client holds a watch "
                        + "that silently streams nothing (W7-7)");
    }

    // ---------------------------------------------------------------------------------------------------

    private void feed(EdgeFrame frame) {
        driver.onInboundFrame(frame);
        driver.drainInboundCommands();
    }

    private void sweep() {
        driver.sweep(clock.now());
    }

    private static EdgeFrame.WatchCreate create(long id, int kind, String path, int flags) {
        return new EdgeFrame.WatchCreate(id, 0, kind, path.getBytes(StandardCharsets.UTF_8), WatchCursor.fromNow(),
                flags);
    }

    private static long idOf(EdgeFrame f) {
        return switch (f) {
            case EdgeFrame.WatchCreated c -> c.watchId();
            case EdgeFrame.WatchEvent e -> e.watchId();
            case EdgeFrame.WatchProgress p -> p.watchId();
            case EdgeFrame.WatchSnapshotBegin b -> b.watchId();
            case EdgeFrame.WatchSnapshotChunk c -> c.watchId();
            case EdgeFrame.WatchSnapshotEnd e -> e.watchId();
            case EdgeFrame.WatchCanceled c -> -2L; // the ack itself is the last frame the cancel allows
            default -> -1L;
        };
    }

    private static int gidOf(EdgeFrame f) {
        return switch (f) {
            case EdgeFrame.WatchSnapshotBegin b -> b.gid();
            case EdgeFrame.WatchSnapshotChunk c -> c.gid();
            case EdgeFrame.WatchSnapshotEnd e -> e.gid();
            case EdgeFrame.WatchEvent e -> e.gid();
            default -> -1;
        };
    }

    /** One shard's store and ring; {@link #install} moves the store without a notification. */
    private static final class Shard {
        final FanOutBuffer buffer;
        private ConfigSnapshot snapshot = new ConfigSnapshot(HamtMap.empty(), 0L, 0L);
        long seq;

        Shard(int capacity) {
            buffer = new FanOutBuffer(capacity);
        }

        ConfigSnapshot snapshot() {
            return snapshot;
        }

        void put(String k, String v) {
            apply(k, v);
            buffer.publish(new CommitNotification(seq, 1_000L + seq, new ConfigDelta(seq - 1, seq,
                    List.of(new ConfigMutation.Put(k, v.getBytes(StandardCharsets.UTF_8))))));
        }

        void install(String k, String v) {
            apply(k, v);
        }

        private void apply(String k, String v) {
            seq++;
            byte[] b = v.getBytes(StandardCharsets.UTF_8);
            snapshot = new ConfigSnapshot(snapshot.data().put(k, new VersionedValue(b, seq, 0L)), seq, 0L);
        }
    }
}
