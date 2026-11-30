package io.configd.distribution.fanout;

import io.configd.distribution.CommitNotification;
import io.configd.distribution.CommitNotificationSource;
import io.configd.distribution.FanOutBuffer;
import io.configd.distribution.ReplaySource;
import io.configd.distribution.SnapshotReplaySource;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeSnapshotCodec;
import io.configd.distribution.wire.ErrorCode;
import io.configd.distribution.wire.WatchCursor;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigMutation;
import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import io.configd.store.VersionedValue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 7, server fan-out (RFC 02 W5-5, W5-7, W5-10, W5-10a, W6-1, W6-3, W8-6a; RFC 06 F10-1b, F10-1f):
 * a seeded, model-based run of one {@link FanOutConnectionDriver} carrying several watches on one shared drain, driven
 * on its session-thread seam, against a genuine multi-shard history, under every honest fault the server must absorb
 * at once: tiny replay rings that evict (W6-3 re-snapshot of the drain), a snapshot install that moves a shard's store
 * past its ring with the ring's history floor raised afterwards (and a sweep in between), refused transport offers
 * (demotion mid-base), ack lag, watches joining the drain from-now or asking for the existing state while another
 * watch's base is still on its way, cancels, and connection ends followed by a server restart (an empty ring over a
 * restored store) and a correct client's re-create.
 *
 * <p>Each watch's frames are checked as a conforming client reads them: a base replaces the shard's state and must be
 * the genuine state at its position; an event must be the genuine filtered commit, ascending, never at or below a
 * position the watch was already given (an event, a base, or a {@code WATCH_PROGRESS} bookmark); no matching commit may
 * fall between two positions without a base covering it (no silent gap); a bookmark must never pass a matching commit
 * the watch was not sent (W5-7 upper bound); and no event of a shard may precede the base its {@code WATCH_CREATED}
 * announced. At the end every live watch holds the store's state for its target.
 *
 * <p>Round 10: the same model on the round-9 server (per-watch bookmark cadence, NOTIFYs that reach no watch, bases
 * that start the ack grace, the stall detector), with the clock moving in larger steps so bookmarks fall due while
 * bases, catch-ups and refused offers are in flight. Two checks are added: a bookmark component is never below a
 * position an event of the same connection already gave the watch (W5-7 lower bound), and no bookmark names a shard
 * while a catch-up substream of that shard is open to the watch (W5-7, owed bases).
 *
 * <p>{@code -Dverify10.seeds=N} runs more seeds, {@code -Dverify10.seed=S} starts elsewhere.
 */
@Timeout(240)
class Verify10SharedDrainModelTest {

    private static final int SEEDS = Integer.getInteger("verify10.seeds", 400);
    private static final long FIRST_SEED = Long.getLong("verify10.seed", 0x10A11L);
    private static final int N = 3;

    @Test
    void everyWatchOnASharedDrainGetsEveryMatchingCommitOnceInOrderOrInABase() {
        int bases = 0;
        int siblingBases = 0;
        int installs = 0;
        int restarts = 0;
        int demotions = 0;
        int progressBeforeBase = 0;
        for (int i = 0; i < SEEDS; i++) {
            long seed = FIRST_SEED + i;
            Run run = new Run(seed);
            try {
                run.play();
            } catch (AssertionError e) {
                throw new AssertionError("seed " + seed + ": " + e.getMessage() + "\ntrace: " + run.trace(), e);
            }
            bases += run.basesSeen;
            siblingBases += run.siblingBases;
            installs += run.installs;
            restarts += run.restarts;
            demotions += run.demotions;
            progressBeforeBase += run.progressBeforeBase + run.progressAhead;
        }
        // The faults this model exists for were exercised, so a pass is not vacuous.
        assertTrue(bases > 0 && siblingBases > 0 && installs > 0 && restarts > 0 && demotions > 0,
                "bases=" + bases + " siblingBases=" + siblingBases + " installs=" + installs + " restarts=" + restarts
                        + " demotions=" + demotions);
        // V7-2: these counted the driver's bookmarks naming a shard whose base was still owed. With the bases above
        // exercised, an honest server sends none (W5-7, W6-1).
        assertEquals(0, progressBeforeBase, "bookmarks naming a shard whose base was owed, or passing matching "
                + "commits the watch was not sent");
    }

    // ---- the genuine history -------------------------------------------------------------------------------------

    static final class Shard {
        final int gid;
        final List<Map<String, String>> commits = new ArrayList<>();
        ConfigSnapshot snapshot = new ConfigSnapshot(HamtMap.empty(), 0L, 0L);
        FanOutBuffer buffer;
        final int capacity;

        Shard(int gid, int capacity) {
            this.gid = gid;
            this.capacity = capacity;
            this.buffer = new FanOutBuffer(capacity);
        }

        long seq() {
            return commits.size();
        }

        ConfigSnapshot snapshot() {
            return snapshot;
        }

        /** One commit; {@code publish} false is a commit the store gets without a notification (a snapshot install). */
        void commit(Map<String, String> muts, boolean publish) {
            long s = seq() + 1;
            commits.add(muts);
            HamtMap<String, VersionedValue> data = snapshot.data();
            List<ConfigMutation> list = new ArrayList<>();
            for (Map.Entry<String, String> m : muts.entrySet()) {
                if (m.getValue() == null) {
                    data = data.remove(m.getKey());
                    list.add(new ConfigMutation.Delete(m.getKey()));
                } else {
                    byte[] b = m.getValue().getBytes(StandardCharsets.UTF_8);
                    data = data.put(m.getKey(), new VersionedValue(b, s, 0L));
                    list.add(new ConfigMutation.Put(m.getKey(), b));
                }
            }
            snapshot = new ConfigSnapshot(data, s, 0L);
            if (publish) {
                buffer.publish(new CommitNotification(s, 1_000L + s, new ConfigDelta(s - 1, s, list)));
            }
        }

        Map<String, String> stateAt(long s, Predicate<String> filter) {
            Map<String, String> state = new TreeMap<>();
            for (int i = 0; i < s; i++) {
                for (Map.Entry<String, String> m : commits.get(i).entrySet()) {
                    if (!filter.test(m.getKey())) {
                        continue;
                    }
                    if (m.getValue() == null) {
                        state.remove(m.getKey());
                    } else {
                        state.put(m.getKey(), m.getValue());
                    }
                }
            }
            return state;
        }

        Map<String, String> matching(long s, Predicate<String> filter) {
            Map<String, String> out = new LinkedHashMap<>();
            commits.get((int) s - 1).forEach((k, v) -> {
                if (filter.test(k)) {
                    out.put(k, v);
                }
            });
            return out;
        }

        /** The last seq that changed {@code key}, or 0. */
        long lastChange(String key) {
            for (int i = commits.size() - 1; i >= 0; i--) {
                if (commits.get(i).containsKey(key)) {
                    return i + 1;
                }
            }
            return 0L;
        }
    }

    // ---- one watch, as a conforming client holds it -------------------------------------------------------------

    static final class ShardView {
        Long pos; // null: from-now, no position yet
        long createLatest = -1L; // TAIL from-now: what WATCH_CREATED named
        boolean basePending;
        long progressWhilePending = -1L;
        boolean full; // the state came from a base, so it is the whole target's state in the shard
        /**
         * A bookmark passed matching commits this watch was not sent (-1: none). Safe only if a base at or past it
         * follows (a sibling's base owed after its drain re-snapshotted); a client that advanced on it would drop
         * those commits if they came as events, and lose them if no base came.
         */
        long debt = -1L;
        final Map<String, String> state = new TreeMap<>();
        List<EdgeFrame.SnapshotChunk> assembling;
        /** The highest event position on the current connection (-1: none), the W5-7 lower bound of a bookmark. */
        long eventMaxThisConn = -1L;
    }

    final class ModelWatch {
        final int kind;
        final String path;
        final Predicate<String> filter;
        final int[] covered;
        final Map<Integer, ShardView> views = new HashMap<>();
        boolean live = true;
        boolean initialRequested;
        /** The current connection's WATCH_CREATE asked for the existing state. */
        boolean initialThisCreate;
        long wireId = -1L;
        boolean cancelSent;

        ModelWatch(int kind, String path, int[] covered) {
            this.kind = kind;
            this.path = path;
            this.covered = covered;
            this.filter = kind == EdgeFrame.WATCH_TARGET_FULL ? k -> true
                    : kind == EdgeFrame.WATCH_TARGET_KEY ? k -> k.equals(path) : k -> k.startsWith(path);
            for (int g : covered) {
                views.put(g, new ShardView());
            }
        }

        boolean covers(int g) {
            for (int c : covered) {
                if (c == g) {
                    return true;
                }
            }
            return false;
        }

        String name() {
            return "w" + wireId + "(" + (kind == EdgeFrame.WATCH_TARGET_FULL ? "FULL" : path) + ")";
        }
    }

    // ---- one seeded run -------------------------------------------------------------------------------------

    final class Run {
        final long seed;
        final Random rng;
        final Shard[] shards = new Shard[N];
        final FakeClock clock = new FakeClock(1_000L);
        final List<String> trace = new ArrayList<>();
        final List<ModelWatch> watches = new ArrayList<>();
        final Map<Long, ModelWatch> byWire = new HashMap<>();
        RecordingTransportSink out;
        FanOutConnectionDriver driver;
        int consumed;
        long nextWireId = 1;
        long ownerWireId = -1L;
        boolean connectionEnded;
        int basesSeen;
        int siblingBases;
        int installs;
        int restarts;
        int demotions;
        int progressBeforeBase;
        int progressAhead;
        /** A shard whose store moved past its ring, whose floor is raised on the next step (the install window). */
        int pendingFloor = -1;
        final FanOutConfig config = new FanOutConfig(4, 50, 3, 262_144, 6L, 50L, 5L, 40);

        Run(long seed) {
            this.seed = seed;
            this.rng = new Random(seed);
            for (int g = 0; g < N; g++) {
                shards[g] = new Shard(g, 3 + rng.nextInt(10));
            }
        }

        String trace() {
            int from = Math.max(0, trace.size() - 80);
            return String.join(" | ", trace.subList(from, trace.size()));
        }

        void note(String s) {
            trace.add(s);
        }

        void play() {
            int warm = rng.nextInt(6);
            for (int i = 0; i < warm; i++) {
                commit(true);
            }
            connect(false);
            int steps = 120 + rng.nextInt(120);
            for (int step = 0; step < steps; step++) {
                int r = rng.nextInt(100);
                if (r < 30) {
                    commit(true);
                } else if (r < 33) {
                    install();
                } else if (r < 38) {
                    addWatch();
                } else if (r < 40) {
                    cancelOne();
                } else if (r < 46) {
                    out.blockNextOffers(1 + rng.nextInt(4));
                } else if (r < 48) {
                    endConnection(rng.nextBoolean());
                } else if (r < 70) {
                    clock.advance(20 + rng.nextInt(rng.nextInt(8) == 0 ? 400 : 60));
                }
                if (pendingFloor >= 0 && rng.nextBoolean()) {
                    raiseFloor();
                }
                sweep(rng.nextInt(4) != 0);
                if (connectionEnded) {
                    reconnect(rng.nextInt(3) == 0);
                }
            }
            quiesce();
        }

        // ---- server side --------------------------------------------------------------------------------

        void commit(boolean publish) {
            int g = rng.nextInt(N);
            if (pendingFloor == g) {
                // The apply thread runs the snapshot listener (startAfter) before it applies the next commit: the
                // floor always precedes anything published above it (FanOutBuffer's history-floor contract).
                raiseFloor();
            }
            Shard sh = shards[g];
            Map<String, String> muts = new LinkedHashMap<>();
            int n = 1 + rng.nextInt(2);
            for (int i = 0; i < n; i++) {
                String k = "/g" + g + (rng.nextBoolean() ? "/k" : "/z") + rng.nextInt(3);
                muts.put(k, rng.nextInt(4) == 0 ? null : "g" + g + "s" + (sh.seq() + 1) + "v" + rng.nextInt(100));
            }
            sh.commit(muts, publish);
            note((publish ? "commit g" : "installed g") + g + "@" + sh.seq() + muts.keySet());
        }

        /** A follower installs a snapshot: its store jumps past its ring, then the ring's history floor follows. */
        void install() {
            if (pendingFloor >= 0) {
                return;
            }
            int g = rng.nextInt(N);
            if (shards[g].buffer.latestSeq() < 0) {
                // A ring that has never recorded anything over a store that jumps: the window between the store
                // install and its floor is the separate finding V7-5 (Verify7FanOutFindingTest), kept out of here.
                return;
            }
            int k = 1 + rng.nextInt(3);
            for (int i = 0; i < k; i++) {
                Shard sh = shards[g];
                Map<String, String> muts = new LinkedHashMap<>();
                String key = "/g" + g + "/k" + rng.nextInt(3);
                muts.put(key, rng.nextInt(3) == 0 ? null : "inst" + (sh.seq() + 1));
                sh.commit(muts, false);
                note("installed g" + g + "@" + sh.seq() + muts.keySet());
            }
            installs++;
            pendingFloor = g;
        }

        void raiseFloor() {
            shards[pendingFloor].buffer.startAfter(shards[pendingFloor].seq());
            note("floor g" + pendingFloor + "=" + shards[pendingFloor].seq());
            pendingFloor = -1;
        }

        void connect(boolean afterRestart) {
            out = new RecordingTransportSink();
            consumed = 0;
            ownerWireId = -1L;
            connectionEnded = false;
            Map<Integer, CommitNotificationSource> sources = new LinkedHashMap<>();
            Map<Integer, ReplaySource> replays = new LinkedHashMap<>();
            int[] gids = new int[N];
            for (int g = 0; g < N; g++) {
                Shard sh = shards[g];
                sources.put(g, sh.buffer);
                replays.put(g, new SnapshotReplaySource(sh::snapshot));
                gids[g] = g;
            }
            int[] all = gids.clone();
            ShardResolver resolver = t -> t.targetKind() == EdgeFrame.WATCH_TARGET_KEY
                    ? new int[]{Integer.parseInt(t.path().substring(2, 3))} : all.clone();
            driver = new FanOutConnectionDriver(sources, replays, gids, resolver, WatchCursor.INITIAL_TOPOLOGY_EPOCH,
                    out, config, FanOutSessionMetrics.NOOP, clock,
                    new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), FanOutSessionMetrics.NOOP),
                    "edge-1", (code, msg) -> {
                        note("teardown " + code + " " + msg);
                        connectionEnded = true;
                    }, (p, r, t) -> true);
            if (watches.isEmpty()) {
                ModelWatch first = newWatch();
                first.initialRequested = rng.nextBoolean();
                create(first, WatchCursor.fromNow(), first.initialRequested);
            } else {
                // A conforming client's re-create: the first live watch positions the drain from its own cursor when
                // every covered shard has a non-zero position (W3-4a), else asks for its bases; every other live watch
                // keeps its application state and asks for its bases (W8-6a: a base is not a resume).
                boolean firstDone = false;
                for (ModelWatch w : watches) {
                    if (!w.live) {
                        continue;
                    }
                    if (!firstDone) {
                        firstDone = true;
                        List<WatchCursor.Component> comps = new ArrayList<>();
                        boolean allKnown = true;
                        for (int g : w.covered) {
                            Long p = w.views.get(g).pos;
                            if (p == null || p == 0L || w.views.get(g).basePending) {
                                allKnown = false;
                            } else {
                                comps.add(new WatchCursor.Component(g, p));
                            }
                        }
                        if (allKnown) {
                            create(w, new WatchCursor(WatchCursor.INITIAL_TOPOLOGY_EPOCH, comps), false);
                        } else {
                            create(w, WatchCursor.fromNow(), true);
                        }
                    } else {
                        create(w, WatchCursor.fromNow(), true);
                    }
                }
            }
            note("connected" + (afterRestart ? " after server restart" : ""));
        }

        ModelWatch newWatch() {
            int r = rng.nextInt(5);
            ModelWatch w = switch (r) {
                case 0 -> new ModelWatch(EdgeFrame.WATCH_TARGET_FULL, "", new int[]{0, 1, 2});
                case 1 -> new ModelWatch(EdgeFrame.WATCH_TARGET_PREFIX, "/g", new int[]{0, 1, 2});
                case 2 -> new ModelWatch(EdgeFrame.WATCH_TARGET_PREFIX, "/g1/", new int[]{0, 1, 2});
                case 3 -> new ModelWatch(EdgeFrame.WATCH_TARGET_PREFIX, "/g0/k", new int[]{0, 1, 2});
                default -> {
                    int g = rng.nextInt(N);
                    yield new ModelWatch(EdgeFrame.WATCH_TARGET_KEY, "/g" + g + "/k1", new int[]{g});
                }
            };
            watches.add(w);
            return w;
        }

        void create(ModelWatch w, WatchCursor cursor, boolean initial) {
            out.blockNextOffers(0); // a refused WATCH_CREATED is dropped by the driver: finding V7-8, not modelled here
            long id = nextWireId++;
            if (w.wireId >= 0) {
                byWire.remove(w.wireId);
            }
            if (ownerWireId < 0) {
                ownerWireId = id; // the first watch of a connection positions (owns) its drains
            }
            w.wireId = id;
            byWire.put(id, w);
            for (ShardView v : w.views.values()) {
                v.eventMaxThisConn = -1L;
                v.basePending = false;
                v.progressWhilePending = -1L;
                v.assembling = null;
                if (initial) {
                    v.createLatest = -1L;
                }
            }
            w.initialRequested |= initial;
            w.initialThisCreate = initial;
            int flags = initial ? EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT : 0;
            note("create " + w.name() + " cursor=" + cursor.components() + (initial ? " +snap" : ""));
            driver.onInboundFrame(new EdgeFrame.WatchCreate(id, 0, w.kind,
                    w.path.getBytes(StandardCharsets.UTF_8), cursor, flags));
            driver.drainInboundCommands();
            consume();
        }

        void addWatch() {
            if (watches.stream().filter(x -> x.live).count() >= 4) {
                return;
            }
            ModelWatch w = newWatch();
            boolean initial = rng.nextBoolean();
            create(w, WatchCursor.fromNow(), initial);
        }

        void cancelOne() {
            consume();
            List<ModelWatch> live = watches.stream().filter(x -> x.live).toList();
            if (live.size() <= 1) {
                return;
            }
            ModelWatch w = live.get(rng.nextInt(live.size()));
            w.live = false;
            w.cancelSent = true;
            note("cancel " + w.name());
            out.blockNextOffers(0);
            driver.onInboundFrame(new EdgeFrame.WatchCancel(w.wireId));
            driver.drainInboundCommands();
        }

        /** The connection ends (the client sees a reset); optionally the serving node restarts with an empty ring. */
        void endConnection(boolean serverRestart) {
            note("connection ends" + (serverRestart ? " + server restart" : ""));
            connectionEnded = true;
            if (serverRestart) {
                if (pendingFloor >= 0) {
                    raiseFloor();
                }
                for (Shard sh : shards) {
                    // Restored at its store's version, the ring empty: commits below it are in the store, not the ring.
                    sh.buffer = new FanOutBuffer(sh.capacity);
                    sh.buffer.startAfter(sh.seq());
                }
                restarts++;
            }
        }

        void reconnect(boolean serverRestart) {
            if (serverRestart) {
                endConnection(true);
            }
            consume();
            connect(serverRestart);
        }

        void sweep(boolean ack) {
            if (connectionEnded) {
                return; // the transport is gone: nothing more reaches the client on it
            }
            driver.sweep(clock.now());
            consume();
            if (ack) {
                long max = 0L;
                for (ModelWatch w : watches) {
                    for (ShardView v : w.views.values()) {
                        if (v.pos != null) {
                            max = Math.max(max, v.pos);
                        }
                    }
                }
                driver.onInboundFrame(new EdgeFrame.CursorAck(max));
                driver.drainInboundCommands();
            }
            if (out.closed()) {
                note("sink closed " + out.closeCode());
                connectionEnded = true;
            }
            if (anyCoreClosed()) {
                // runSessionLoop returns on a CLOSED core (a refused control frame reads as transport-gone) and
                // tears the connection down; the client reconnects.
                note("a core closed: the session loop tears the connection down");
                connectionEnded = true;
            }
        }

        @SuppressWarnings("unchecked")
        boolean anyCoreClosed() {
            try {
                java.lang.reflect.Field f = FanOutConnectionDriver.class.getDeclaredField("cores");
                f.setAccessible(true);
                for (FanOutSessionCore c : ((Map<Integer, FanOutSessionCore>) f.get(driver)).values()) {
                    if (c.state() == FanOutSessionCore.SessionState.CLOSED) {
                        return true;
                    }
                }
                return false;
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }

        void quiesce() {
            note("quiesce");
            if (pendingFloor >= 0) {
                raiseFloor();
            }
            if (connectionEnded) {
                reconnect(false);
            }
            for (int i = 0; i < 400; i++) {
                clock.advance(60);
                sweep(true);
                if (connectionEnded) {
                    reconnect(false);
                }
            }
            for (ModelWatch w : watches) {
                if (!w.live) {
                    continue;
                }
                for (int g : w.covered) {
                    ShardView v = w.views.get(g);
                    Shard sh = shards[g];
                    assertTrue(!v.basePending, w.name() + " g" + g + ": an announced base never arrived");
                    assertEquals(-1L, v.debt, w.name() + " g" + g + ": a WATCH_PROGRESS passed matching commits this "
                            + "watch was never sent and no base ever covered them (W5-7: a silent gap)");
                    Map<String, String> truth = sh.stateAt(sh.seq(), w.filter);
                    if (v.full) {
                        assertEquals(truth, v.state, w.name() + " g" + g + ": the watch does not hold the store's state");
                    } else {
                        long from = v.createLatest;
                        Map<String, String> expect = new TreeMap<>();
                        Map<String, String> held = new TreeMap<>();
                        for (Map.Entry<String, String> e : truth.entrySet()) {
                            if (sh.lastChange(e.getKey()) > from) {
                                expect.put(e.getKey(), e.getValue());
                            }
                        }
                        for (Map.Entry<String, String> e : v.state.entrySet()) {
                            if (sh.lastChange(e.getKey()) > from) {
                                held.put(e.getKey(), e.getValue());
                            }
                        }
                        assertEquals(expect, held, w.name() + " g" + g + ": a from-now watch is missing changes made "
                                + "after it was created (from " + from + ")");
                    }
                }
            }
        }

        // ---- the client's reading of the wire ----------------------------------------------------------

        void consume() {
            List<EdgeFrame> sent = out.sent();
            while (consumed < sent.size()) {
                EdgeFrame f = sent.get(consumed++);
                read(f);
            }
        }

        void read(EdgeFrame f) {
            switch (f) {
                case EdgeFrame.ErrorClose ec -> {
                    if (ec.code() == ErrorCode.DEMOTED_TO_CATCHUP) {
                        demotions++;
                        note("DEMOTED " + ec.message());
                    }
                }
                case EdgeFrame.WatchCreated wc -> created(wc);
                case EdgeFrame.WatchEvent we -> event(we);
                case EdgeFrame.WatchProgress wp -> progress(wp);
                case EdgeFrame.WatchSnapshotBegin b -> {
                    ShardView v = viewFor(b.watchId(), b.gid());
                    if (v != null) {
                        v.assembling = new ArrayList<>();
                    }
                }
                case EdgeFrame.WatchSnapshotChunk c -> {
                    ShardView v = viewFor(c.watchId(), c.gid());
                    if (v != null && v.assembling != null) {
                        v.assembling.add(new EdgeFrame.SnapshotChunk(c.index(), c.bytes()));
                    }
                }
                case EdgeFrame.WatchSnapshotEnd e -> snapshotEnd(e);
                case EdgeFrame.WatchCanceled c -> {
                    ModelWatch w = byWire.get(c.watchId());
                    if (w != null && !w.cancelSent) {
                        throw new AssertionError(w.name() + " was canceled by the server under honest faults: "
                                + c.code() + " " + c.message());
                    }
                }
                default -> {
                }
            }
        }

        /** The view of a live watch's covered shard, or null for a canceled watch / an uncovered shard. */
        ShardView viewFor(long wireId, int gid) {
            ModelWatch w = byWire.get(wireId);
            if (w == null || !w.live || !w.covers(gid)) {
                return null;
            }
            return w.views.get(gid);
        }

        void created(EdgeFrame.WatchCreated wc) {
            ModelWatch w = byWire.get(wc.watchId());
            if (w == null) {
                return;
            }
            note("> CREATED " + w.name() + " " + wc.shards());
            assertEquals(w.covered.length, wc.shards().size(), w.name() + ": WATCH_CREATED covers the target's shards");
            for (EdgeFrame.ShardMode sm : wc.shards()) {
                ShardView v = w.views.get(sm.gid());
                if (sm.mode() == EdgeFrame.Mode.SNAPSHOT_FIRST) {
                    v.basePending = true;
                    v.progressWhilePending = -1L;
                } else if (w.initialThisCreate) {
                    // Asked for its base and served TAIL: only a shard that holds no data is (its base is empty at 0).
                    assertEquals(0L, sm.latestSeq(), w.name() + " g" + sm.gid() + ": a shard asked for its base is "
                            + "served TAIL only at 0");
                    if (shards[sm.gid()].seq() > 0) {
                        throw new AssertionError(w.name() + " g" + sm.gid() + ": served TAIL at 0, which a client "
                                + "takes as the shard's empty base (W5-10a), while its store holds data at "
                                + shards[sm.gid()].seq());
                    }
                    v.state.clear();
                    v.full = true;
                    v.pos = 0L;
                } else if (v.pos == null && v.createLatest < 0) {
                    v.createLatest = sm.latestSeq();
                } else if (v.pos != null && sm.latestSeq() < v.pos && !w.initialRequested) {
                    // A resumed drain on a node behind the watch: its tail links up once it passes the position.
                    note("lagging TAIL " + w.name() + " g" + sm.gid());
                }
            }
        }

        void event(EdgeFrame.WatchEvent we) {
            ModelWatch w = byWire.get(we.watchId());
            if (w == null) {
                return;
            }
            if (!w.live) {
                throw new AssertionError("WATCH_EVENT for " + w.name() + " after its cancel was processed (W5-8)");
            }
            assertTrue(w.covers(we.gid()), w.name() + ": event for an uncovered shard " + we.gid());
            ShardView v = w.views.get(we.gid());
            Shard sh = shards[we.gid()];
            String at = w.name() + " g" + we.gid() + "@" + we.s();
            note("> EVENT " + at);
            if (v.basePending) {
                throw new AssertionError(at + ": an event of a shard before the base its WATCH_CREATED announced "
                        + "(W5-10: cutover only after END)");
            }
            Map<String, String> expected = sh.matching(we.s(), w.filter);
            Map<String, String> got = new LinkedHashMap<>();
            for (EdgeFrame.WatchChange ch : we.changes()) {
                got.put(ch.key(), ch.isDelete() ? null : new String(ch.value(), StandardCharsets.UTF_8));
            }
            assertEquals(expected, got, at + ": not the genuine filtered commit");
            long from;
            if (v.pos != null) {
                if (we.s() <= v.pos) {
                    throw new AssertionError(at + ": at or below the position " + v.pos + " the watch already holds "
                            + "(a duplicate, or a commit a bookmark already told the client it passed: lost by dedup)");
                }
                from = v.pos;
            } else {
                from = Math.max(0L, v.createLatest);
            }
            for (long s = from + 1; s < we.s(); s++) {
                if (!sh.matching(s, w.filter).isEmpty()) {
                    throw new AssertionError(at + ": matching commit " + s + " " + sh.matching(s, w.filter)
                            + " fell between position " + from + " and this event (silent gap)");
                }
            }
            got.forEach((k, val) -> {
                if (val == null) {
                    v.state.remove(k);
                } else {
                    v.state.put(k, val);
                }
            });
            v.pos = we.s();
            v.eventMaxThisConn = Math.max(v.eventMaxThisConn, we.s());
        }

        void progress(EdgeFrame.WatchProgress wp) {
            ModelWatch w = byWire.get(wp.watchId());
            if (w == null || !w.live) {
                return;
            }
            for (WatchCursor.Component c : wp.cursor().components()) {
                assertTrue(w.covers(c.gid()), w.name() + ": progress names an uncovered shard " + c.gid());
                ShardView v = w.views.get(c.gid());
                Shard sh = shards[c.gid()];
                if (c.s() < v.eventMaxThisConn) {
                    throw new AssertionError(w.name() + " g" + c.gid() + ": WATCH_PROGRESS component " + c.s()
                            + " is below the event at " + v.eventMaxThisConn + " this connection already sent the watch "
                            + "(W5-7 lower bound)");
                }
                if (v.assembling != null) {
                    throw new AssertionError(w.name() + " g" + c.gid() + ": WATCH_PROGRESS names the shard at " + c.s()
                            + " while a catch-up of it is open to the watch (W5-7: no component for an owed base)");
                }
                if (v.basePending) {
                    v.progressWhilePending = Math.max(v.progressWhilePending, c.s());
                    if (c.s() > 0) {
                        progressBeforeBase++; // reachability of V7-2: a bookmark naming a shard whose base is owed
                    }
                    continue;
                }
                long from = v.pos != null ? v.pos : Math.max(0L, v.createLatest);
                for (long s = from + 1; s <= c.s() && s <= sh.seq(); s++) {
                    if (!sh.matching(s, w.filter).isEmpty()) {
                        v.debt = Math.max(v.debt, c.s());
                        progressAhead++; // reachability of V7-2: the bookmark is ahead of what the watch holds
                        note("progress ahead " + w.name() + " g" + c.gid() + "@" + c.s() + " past " + s);
                        break;
                    }
                }
                if (v.pos == null || c.s() > v.pos) {
                    v.pos = c.s(); // a client advances its idle component on a bookmark (W4-4)
                }
            }
        }

        void snapshotEnd(EdgeFrame.WatchSnapshotEnd e) {
            ModelWatch w = byWire.get(e.watchId());
            if (w == null || !w.live || !w.covers(e.gid())) {
                return; // a canceled watch's or an uncovered shard's snapshot: a conforming client drops it
            }
            ShardView v = w.views.get(e.gid());
            String at = w.name() + " g" + e.gid() + " base@" + e.snapshotSeq();
            note("> " + at);
            assertTrue(v.assembling != null, at + ": WATCH_SNAPSHOT_END without its BEGIN");
            ConfigSnapshot s = EdgeSnapshotCodec.deserialize(EdgeSnapshotCodec.reassemble(v.assembling));
            v.assembling = null;
            assertEquals(e.snapshotSeq(), s.version(), at + ": the END seq is the body's");
            Map<String, String> got = new TreeMap<>();
            s.data().forEach((k, vv) -> got.put(k, new String(vv.valueUnsafe(), StandardCharsets.UTF_8)));
            Shard sh = shards[e.gid()];
            assertEquals(sh.stateAt(e.snapshotSeq(), w.filter), got, at + ": not the genuine filtered state there");
            if (v.pos != null && e.snapshotSeq() < v.pos) {
                throw new AssertionError(at + ": behind the position " + v.pos + " the watch holds (rollback)");
            }
            if (v.debt > e.snapshotSeq()) {
                throw new AssertionError(at + ": a WATCH_PROGRESS already named " + v.debt + " past matching commits "
                        + "this watch was not sent, and this base does not reach it (W5-7)");
            }
            v.debt = -1L;
            if (v.progressWhilePending > e.snapshotSeq()) {
                throw new AssertionError(at + ": a WATCH_PROGRESS while this base was owed already named "
                        + v.progressWhilePending + "; a client that advanced on it now holds a position the base does "
                        + "not cover (W5-7)");
            }
            if (!v.basePending && e.watchId() != ownerWireId) {
                siblingBases++; // a base the drain owes a sibling of its owner (W6-3 on a shared drain)
            }
            basesSeen++;
            v.basePending = false;
            v.progressWhilePending = -1L;
            v.state.clear();
            v.state.putAll(got);
            v.full = true;
            v.pos = e.snapshotSeq();
        }
    }
}
