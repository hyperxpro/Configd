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
