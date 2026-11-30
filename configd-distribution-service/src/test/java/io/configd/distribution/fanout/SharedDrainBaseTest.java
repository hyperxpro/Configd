package io.configd.distribution.fanout;

import io.configd.distribution.CommitNotification;
import io.configd.distribution.CommitNotificationSource;
import io.configd.distribution.FanOutBuffer;
import io.configd.distribution.ReplaySource;
import io.configd.distribution.SnapshotReplaySource;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeSnapshotCodec;
import io.configd.distribution.wire.WatchCursor;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigMutation;
import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import io.configd.store.VersionedValue;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A watch on a shared drain gets a base whenever it is owed one (W5-10, W5-10a, W6-3): a watch that asks for
 * {@code with_initial_snapshot} on a connection whose drains another watch already positioned (an initial-state
 * request, or a client re-bootstrapping it there after a gap), and every sibling of the drain owner when a shard's
 * drain re-snapshots. The base is the watch's own (filtered to its target, tagged with its id and the shard's gid),
 * and the shard is not drained while it is on its way, so the watch sees every commit exactly once: in the base, or
 * after it. Driven on the session-thread seam ({@code drainInboundCommands} + {@code sweep}).
 */
class SharedDrainBaseTest {

    private static final WatchAuthorizer ALLOW = (p, r, t) -> true;

    private final FakeClock clock = new FakeClock(1_000L);
    private final RecordingTransportSink out = new RecordingTransportSink();
    private Shard[] shards;
    private FanOutConnectionDriver driver;

    private void setup(int n, int capacity) {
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
        int[] all = gids;
        ShardResolver resolver = t -> t.targetKind() == EdgeFrame.WATCH_TARGET_KEY
                ? new int[]{shardOf(t.path())} : all.clone();
        driver = new FanOutConnectionDriver(sources, replays, gids, resolver, WatchCursor.INITIAL_TOPOLOGY_EPOCH, out,
                FanOutConfig.defaults(), FanOutSessionMetrics.NOOP, clock,
                new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), FanOutSessionMetrics.NOOP), "edge-1",
                (c, m) -> { }, ALLOW);
    }

    @Test
    void aWatchAskingForTheExistingStateOnAPositionedDrainGetsABaseOfEveryCoveredShard() {
        setup(2, 64);
        feed(full(1, 0));
        shards[0].put("/g0/a", "a1");
        shards[1].put("/g1/b", "b1");
        shards[0].put("/g0/other", "o2");
        sweep();

        feed(prefix(2, "/g", EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT));
        EdgeFrame.WatchCreated created = createdOf(2);
        assertEquals(List.of(EdgeFrame.Mode.SNAPSHOT_FIRST, EdgeFrame.Mode.SNAPSHOT_FIRST),
                created.shards().stream().map(EdgeFrame.ShardMode::mode).toList());
        sweep();
        App w2 = App.of(out.sent(), 2);
        assertEquals(Map.of(0, 2L, 1, 1L), w2.baseSeqs, "a base of each covered shard at its drained position");
        assertEquals(Map.of("/g0/a", "a1", "/g0/other", "o2", "/g1/b", "b1"), w2.state());

        shards[0].put("/g0/a", "a3");
        shards[1].delete("/g1/b");
        sweep();
        App after = App.of(out.sent(), 2);
        assertEquals(Map.of("/g0/a", "a3", "/g0/other", "o2"), after.state());
        assertEquals(List.of("0@3", "1@2"), after.eventPositions, "only commits past the base, each once");
    }

    @Test
    void theBaseIsFilteredToTheWatchsOwnTarget() {
        setup(1, 64);
        feed(full(1, 0));
        shards[0].put("/g0/a", "a1");
        shards[0].put("/g0/secret", "s2");
        sweep();
        feed(key(2, "/g0/a", EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT));
        sweep();
        assertEquals(Map.of("/g0/a", "a1"), App.of(out.sent(), 2).state(),
                "a narrow watch's base holds only its target, never the drain owner's");
    }

    @Test
    void aShardThatWasNeverWrittenIsTailAtZeroAndStreamsFromItsFirstCommit() {
        setup(2, 64);
        feed(full(1, 0));
        shards[0].put("/g0/a", "a1");
        sweep();
        feed(prefix(2, "/g", EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT));
        EdgeFrame.WatchCreated created = createdOf(2);
        assertEquals(new EdgeFrame.ShardMode(1, 0, EdgeFrame.Mode.TAIL), created.shards().get(1),
                "an empty shard has no snapshot: TAIL at 0 is its empty base");
        sweep();
        shards[1].put("/g1/b", "b1");
        sweep();
        App w2 = App.of(out.sent(), 2);
        assertEquals(Map.of(0, 1L), w2.baseSeqs);
        assertEquals(Map.of("/g0/a", "a1", "/g1/b", "b1"), w2.state());
    }

    /**
     * Commits that land while the base waits for transport space neither fall between the base and the tail nor
     * reach the watch twice, under every pattern of refused offers.
     */
    @Test
    void commitsLandingWhileTheBaseWaitsForTheTransportAreNeitherLostNorDuplicated() {
        for (long seed = 1; seed <= 200; seed++) {
            Random rnd = new Random(seed);
            out.clear();
            setup(2, 1024);
            feed(full(1, 0));
            for (int i = 0; i < 1 + rnd.nextInt(5); i++) {
                commit(rnd);
            }
            sweep();
            feed(prefix(2, "/g", EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT));
            for (int step = 0; step < 40; step++) {
                if (rnd.nextInt(3) == 0) {
                    out.blockNextOffers(1 + rnd.nextInt(3));
                }
                if (rnd.nextBoolean()) {
                    commit(rnd);
                }
                sweep();
            }
            for (int i = 0; i < 5; i++) {
                sweep(); // drain whatever is left
            }
            App w1 = App.of(out.sent(), 1);
            App w2 = App.of(out.sent(), 2);
            Map<String, String> truth = new TreeMap<>();
            for (Shard s : shards) {
                truth.putAll(s.state);
            }
            assertEquals(truth, w2.state(), "seed " + seed + ": the late watch converges to the store");
            assertTrue(w2.duplicates.isEmpty(), "seed " + seed + ": a commit reached the late watch twice or "
                    + "at or below its base: " + w2.duplicates);
            assertEquals(truth, w1.state(), "seed " + seed + ": the drain owner is not perturbed");
        }
    }

    /**
     * W6-3 on a shared drain: shard 0 falls behind its buffer, so its drain re-snapshots for the drain owner (whose
     * target it is filtered to) and jumps past the commits it folds in, a delete among them. The sibling gets a
     * base of its own, so the deleted key leaves its state too.
     */
    @Test
    void aSiblingGetsItsOwnBaseWhenTheDrainReSnapshots() {
        setup(1, 4);
        feed(full(1, 0));
        shards[0].put("/g0/a", "a1");
        shards[0].put("/g0/b", "b2");
        sweep();
        feed(prefix(2, "/g0/", 0)); // rides the drain from now
        sweep();
        shards[0].put("/g0/c", "c3");
        sweep();
        assertEquals(Map.of("/g0/c", "c3"), App.of(out.sent(), 2).state());

        shards[0].delete("/g0/c");
        for (int i = 0; i < 10; i++) {
            shards[0].put("/g0/n" + i, "x"); // past the ring: the delete is evicted before the drain reads it
        }
        for (int i = 0; i < 4; i++) {
            sweep(); // GAP and demotion, the owner's re-snapshot and cutover, then the sibling's base
        }
        assertTrue(out.sentOfType(EdgeFrame.WatchSnapshotEnd.class).stream().anyMatch(e -> e.watchId() == 1L),
                "precondition: the drain re-snapshotted for its owner");
        App w2 = App.of(out.sent(), 2);
        assertEquals(1, w2.baseSeqs.size(), "the sibling was given a base of its own");
        assertEquals(new TreeMap<>(shards[0].state), w2.state(), "the delete inside the gap reached the sibling");
        assertTrue(w2.duplicates.isEmpty(), w2.duplicates.toString());
    }

    @Test
    void aWatchCanceledWhileItsBaseIsOwedIsSentNothingMore() {
        setup(1, 64);
        feed(full(1, 0));
        shards[0].put("/g0/a", "a1");
        sweep();
        out.blockNextOffers(1000);
        feed(prefix(2, "/g0/", EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT));
        sweep();
        out.blockNextOffers(0);
        feed(new EdgeFrame.WatchCancel(2));
        int before = out.sent().size();
        shards[0].put("/g0/a", "a2");
        sweep();
        assertTrue(out.sent().subList(before, out.sent().size()).stream().noneMatch(f -> watchIdOf(f) == 2L),
                "nothing for the canceled watch after its cancel");
        assertEquals(Map.of("/g0/a", "a2"), App.of(out.sent(), 1).state(), "the drain resumed for the owner");
    }


    /**
     * W5-7 / W6-1: a bookmark component is a position the watch holds. While a watch is owed a shard's base (here its
     * base waits on a full transport), the coalesced WATCH_PROGRESS names no component for that shard; once the base
     * is on the wire it does again.
     */
    @Test
    void noBookmarkNamesAShardWhoseBaseIsStillOwed() {
        setup(2, 64);
        feed(full(1, 0));
        shards[0].put("/g0/a", "a1");
        sweep(); // also anchors shard 1's idle cadence
        feed(prefix(2, "/g", EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT)); // shard 0 owes a base, shard 1 is empty
        clock.advance(FanOutConfig.defaults().heartbeatMs() + 1);
        out.blockNextOffers(1); // the base's BEGIN is refused; shard 1's idle heartbeat then sends the bookmarks
        sweep();
        List<EdgeFrame.WatchProgress> owed = progressOf(2);
        assertTrue(!owed.isEmpty(), "precondition: a bookmark went out while the base was owed");
        assertTrue(out.sentOfType(EdgeFrame.WatchSnapshotEnd.class).isEmpty(), "precondition: the base is not sent");
        for (EdgeFrame.WatchProgress p : owed) {
            assertEquals(List.of(1), p.cursor().components().stream().map(WatchCursor.Component::gid).toList(),
                    "a bookmark named shard 0 before its base: " + p.cursor());
        }
        assertEquals(List.of(0, 1), progressOf(1).get(0).cursor().components().stream()
                .map(WatchCursor.Component::gid).toList(), "the drain owner holds both shards");

        sweep(); // the base goes out
        assertEquals(Map.of(0, 1L), App.of(out.sent(), 2).baseSeqs);
        int before = progressOf(2).size();
        clock.advance(FanOutConfig.defaults().heartbeatMs() + 1);
        sweep();
        List<EdgeFrame.WatchProgress> later = progressOf(2);
        assertTrue(later.size() > before, "precondition: a later bookmark");
        assertEquals(List.of(new WatchCursor.Component(0, 1L), new WatchCursor.Component(1, 0L)),
                later.get(later.size() - 1).cursor().components(), "after its base the shard is named again");
    }

    /**
     * W5-7 (owed bases) for the drain owner itself: while a shard's catch-up for the watch that positioned the drain
     * is on its way (here its chunks wait on the transport), that watch's bookmark names no component for the shard,
     * since the drained cursor is no position the watch holds yet; once the catch-up's END is on the wire it does.
     */
    @Test
    void noBookmarkNamesTheDrainOwnersShardWhileItsCatchUpIsOnItsWay() {
        setup(2, 64);
        shards[1].put("/g1/b", "b1"); // shard 0 never written: TAIL at 0; shard 1 holds data: SNAPSHOT_FIRST
        out.refuse(f -> f instanceof EdgeFrame.WatchSnapshotChunk);
        feed(full(1, EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT));
        assertEquals(List.of(new EdgeFrame.ShardMode(0, 0L, EdgeFrame.Mode.TAIL),
                new EdgeFrame.ShardMode(1, 1L, EdgeFrame.Mode.SNAPSHOT_FIRST)), createdOf(1).shards());
        sweep(); // shard 1's catch-up begins and its chunk waits; shard 0 anchors its idle cadence
        clock.advance(FanOutConfig.defaults().heartbeatMs() + 1);
        sweep(); // shard 0's idle heartbeat: a bookmark goes out mid catch-up
        List<EdgeFrame.WatchProgress> during = progressOf(1);
        assertTrue(!during.isEmpty(), "precondition: a bookmark went out while the catch-up was on its way");
        assertTrue(out.sentOfType(EdgeFrame.WatchSnapshotEnd.class).isEmpty(), "precondition: no END yet");
        for (EdgeFrame.WatchProgress p : during) {
            assertEquals(List.of(new WatchCursor.Component(0, 0L)), p.cursor().components(),
                    "a bookmark named the shard whose catch-up its drain owner has not got yet: " + p.cursor());
        }

        out.refuse(null);
        sweep(); // the catch-up finishes
        assertEquals(Map.of(1, 1L), App.of(out.sent(), 1).baseSeqs);
        int before = progressOf(1).size();
        clock.advance(FanOutConfig.defaults().heartbeatMs() + 1);
        sweep();
        List<EdgeFrame.WatchProgress> after = progressOf(1);
        assertTrue(after.size() > before, "precondition: a later bookmark");
        assertEquals(List.of(new WatchCursor.Component(0, 0L), new WatchCursor.Component(1, 1L)),
                after.get(after.size() - 1).cursor().components(), "after its END the shard is named again");
    }

    /**
     * W6-1 on a shared drain: a watch that joins while the shard's drain is mid catch-up (its demotion notice waits on
     * a full transport) would be acked TAIL at the shard's latest, yet the drain then jumps to the catch-up's
     * position and a commit in between goes only to the drain owner, inside its snapshot. The joiner is owed a base
     * of its own instead.
     */
    @Test
    void aWatchJoiningADrainMidCatchUpGetsTheCommitsTheCatchUpFoldsIn() {
        setup(1, 4);
        feed(full(1, 0));
        shards[0].put("/g0/a", "a1");
        sweep();
        for (int i = 0; i < 10; i++) {
            shards[0].put("/g0/n" + i, "x"); // past the ring: the drain falls behind (W6-3)
        }
        out.blockNextOffers(1); // the DEMOTED_TO_CATCHUP notice is refused, so the catch-up is not taken yet
        sweep();
        assertEquals(FanOutSessionCore.SessionState.CATCHUP, driver.session().state(), "precondition: mid catch-up");

        feed(prefix(2, "/g0/", 0)); // from-now, acked TAIL at the shard's latest
        long acked = createdOf(2).shards().get(0).latestSeq();
        shards[0].put("/g0/late", "z"); // after the ack, before the catch-up is taken
        for (int i = 0; i < 4; i++) {
            sweep();
        }
        App w2 = App.of(out.sent(), 2);
        assertEquals("z", w2.state().get("/g0/late"), "the commit after the watch's TAIL position " + acked
                + " reached it (in its base or as an event): " + w2.state());
        assertTrue(w2.duplicates.isEmpty(), w2.duplicates.toString());
        shards[0].put("/g0/after", "y");
        sweep();
        assertEquals(new TreeMap<>(shards[0].state), App.of(out.sent(), 2).state(), "and it streams on");
    }

    /**
     * RFC 02 W5-5 / W6-1 in the window between a snapshot install and the history floor it raises: a from-now watch
     * is placed at the state the store holds, not at an unrecorded ring's 0, so it is TAIL there, gets no snapshot it
     * did not ask for, and streams the next commit.
     */
    @Test
    void aFromNowWatchInTheInstallWindowTailsFromTheStoresPosition() {
        setup(2, 64);
        shards[0].install("/g0/a", "a1");
        shards[0].install("/g0/b", "b2"); // the store is at 2, the ring has recorded nothing, no floor yet
        feed(prefix(1, "/g", 0));
        assertEquals(List.of(new EdgeFrame.ShardMode(0, 2L, EdgeFrame.Mode.TAIL),
                        new EdgeFrame.ShardMode(1, 0L, EdgeFrame.Mode.TAIL)), createdOf(1).shards());
        feed(key(2, "/g0/a", 0));
        assertEquals(List.of(new EdgeFrame.ShardMode(0, 2L, EdgeFrame.Mode.TAIL)), createdOf(2).shards(),
                "a subsequent from-now watch names the same position");
        shards[0].buffer.startAfter(2); // the snapshot listener runs
        shards[0].put("/g0/a", "a3");
        for (int i = 0; i < 3; i++) {
            sweep();
        }
        assertTrue(out.sentOfType(EdgeFrame.WatchSnapshotBegin.class).isEmpty(), "no snapshot nobody asked for");
        assertEquals(List.of("0@3"), App.of(out.sent(), 1).eventPositions);
        assertEquals(List.of("0@3"), App.of(out.sent(), 2).eventPositions);
    }

    // ---------------------------------------------------------------------------------------------------

    private void commit(Random rnd) {
        int g = rnd.nextInt(shards.length);
        String k = "/g" + g + "/k" + rnd.nextInt(4);
        if (rnd.nextInt(4) == 0) {
            shards[g].delete(k);
        } else {
            shards[g].put(k, "v" + rnd.nextInt(1000));
        }
    }

    private void feed(EdgeFrame frame) {
        driver.onInboundFrame(frame);
        driver.drainInboundCommands();
    }

    private void sweep() {
        driver.sweep(clock.now());
    }

    private List<EdgeFrame.WatchProgress> progressOf(long watchId) {
        return out.sentOfType(EdgeFrame.WatchProgress.class).stream().filter(p -> p.watchId() == watchId).toList();
    }

    private EdgeFrame.WatchCreated createdOf(long watchId) {
        return out.sentOfType(EdgeFrame.WatchCreated.class).stream().filter(c -> c.watchId() == watchId)
                .findFirst().orElseThrow();
    }

    private static int shardOf(String path) {
        int slash = path.indexOf('/', 1);
        return Integer.parseInt(path.substring(2, slash < 0 ? path.length() : slash));
    }

    private static EdgeFrame.WatchCreate full(long id, int flags) {
        return new EdgeFrame.WatchCreate(id, 0, EdgeFrame.WATCH_TARGET_FULL, new byte[0], WatchCursor.fromNow(),
                flags);
    }

    private static EdgeFrame.WatchCreate prefix(long id, String path, int flags) {
        return new EdgeFrame.WatchCreate(id, 0, EdgeFrame.WATCH_TARGET_PREFIX, path.getBytes(StandardCharsets.UTF_8),
                WatchCursor.fromNow(), flags);
    }

    private static EdgeFrame.WatchCreate key(long id, String path, int flags) {
        return new EdgeFrame.WatchCreate(id, 0, EdgeFrame.WATCH_TARGET_KEY, path.getBytes(StandardCharsets.UTF_8),
                WatchCursor.fromNow(), flags);
    }

    private static long watchIdOf(EdgeFrame f) {
        return switch (f) {
            case EdgeFrame.WatchCreated c -> c.watchId();
            case EdgeFrame.WatchEvent e -> e.watchId();
            case EdgeFrame.WatchProgress p -> p.watchId();
            case EdgeFrame.WatchSnapshotBegin b -> b.watchId();
            case EdgeFrame.WatchSnapshotChunk c -> c.watchId();
            case EdgeFrame.WatchSnapshotEnd e -> e.watchId();
            case EdgeFrame.WatchCanceled c -> c.watchId();
            default -> -1L;
        };
    }

    /** One shard's store and fan-out buffer: every commit updates both, as the state machine's apply does. */
    private static final class Shard {
        final FanOutBuffer buffer;
        final Map<String, String> state = new HashMap<>();
        private ConfigSnapshot snapshot = new ConfigSnapshot(HamtMap.empty(), 0L, 0L);
        long seq;

        Shard(int capacity) {
            buffer = new FanOutBuffer(capacity);
        }

        ConfigSnapshot snapshot() {
            return snapshot;
        }

        void put(String k, String v) {
            seq++;
            state.put(k, v);
            byte[] b = v.getBytes(StandardCharsets.UTF_8);
            publish(new ConfigMutation.Put(k, b), snapshot.data().put(k, new VersionedValue(b, seq, 0L)));
        }

        void delete(String k) {
            seq++;
            state.remove(k);
            publish(new ConfigMutation.Delete(k), snapshot.data().remove(k));
        }

        /** A snapshot install: the store moves, the ring records nothing. */
        void install(String k, String v) {
            seq++;
            state.put(k, v);
            byte[] b = v.getBytes(StandardCharsets.UTF_8);
            snapshot = new ConfigSnapshot(snapshot.data().put(k, new VersionedValue(b, seq, 0L)), seq, 0L);
        }

        private void publish(ConfigMutation m, HamtMap<String, VersionedValue> data) {
            snapshot = new ConfigSnapshot(data, seq, 0L);
            buffer.publish(new CommitNotification(seq, 1_000L + seq, new ConfigDelta(seq - 1, seq, List.of(m))));
        }
    }

    /**
     * What a client does with one watch's frames: per gid, a base replaces the shard's state and sets its position,
     * and an event at or below the position is a duplicate (recorded) and dropped.
     */
    private static final class App {
        final Map<Integer, Map<String, String>> byShard = new TreeMap<>();
        final Map<Integer, Long> position = new HashMap<>();
        final Map<Integer, Long> baseSeqs = new TreeMap<>();
        final Map<Integer, List<EdgeFrame.SnapshotChunk>> assembling = new HashMap<>();
        final List<String> eventPositions = new ArrayList<>();
        final List<String> duplicates = new ArrayList<>();

        static App of(List<EdgeFrame> frames, long watchId) {
            App a = new App();
            for (EdgeFrame f : frames) {
                if (watchIdOf(f) == watchId) {
                    a.apply(f);
                }
            }
            return a;
        }

        private void apply(EdgeFrame f) {
            switch (f) {
                case EdgeFrame.WatchSnapshotBegin b -> assembling.put(b.gid(), new ArrayList<>());
                case EdgeFrame.WatchSnapshotChunk c when c.index() >= 0 && c.index() < 0x7FFFFFFE ->
                        assembling.get(c.gid()).add(new EdgeFrame.SnapshotChunk(c.index(), c.bytes()));
                case EdgeFrame.WatchSnapshotEnd e -> {
                    ConfigSnapshot s = EdgeSnapshotCodec.deserialize(EdgeSnapshotCodec.reassemble(
                            assembling.remove(e.gid())));
                    Map<String, String> st = new TreeMap<>();
                    s.data().forEach((k, v) -> st.put(k, new String(v.valueUnsafe(), StandardCharsets.UTF_8)));
                    byShard.put(e.gid(), st);
                    position.put(e.gid(), e.snapshotSeq());
                    baseSeqs.put(e.gid(), e.snapshotSeq());
                }
                case EdgeFrame.WatchEvent e -> {
                    if (e.s() <= position.getOrDefault(e.gid(), 0L)) {
                        duplicates.add(e.gid() + "@" + e.s());
                        return;
                    }
                    position.put(e.gid(), e.s());
                    eventPositions.add(e.gid() + "@" + e.s());
                    Map<String, String> st = byShard.computeIfAbsent(e.gid(), g -> new TreeMap<>());
                    for (EdgeFrame.WatchChange ch : e.changes()) {
                        if (ch.isDelete()) {
                            st.remove(ch.key());
                        } else {
                            st.put(ch.key(), new String(ch.value(), StandardCharsets.UTF_8));
                        }
                    }
                }
                default -> {
                }
            }
        }

        Map<String, String> state() {
            Map<String, String> all = new TreeMap<>();
            byShard.values().forEach(all::putAll);
            return all;
        }
    }
}
