package io.configd.client.edge;

import io.configd.client.CursorStore;
import io.configd.client.GapUnrecoverableException;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.StaleTopologyException;
import io.configd.client.UnavailableException;
import io.configd.client.edge.session.SignedChainVerifier;
import io.configd.client.edge.session.WatchSession;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.ErrorCode;
import io.configd.distribution.wire.WatchCursor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.Flow;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 7, the trusted-edge watch across a reshard (RFC 02 W3-4a, W3-5, W5-7, W5-9, W5-10a, W6-1, W6-3,
 * W6-5; RFC 07 E3-3): the round-6 model of a {@link WatchSession} on real {@code EdgeConnection}s ({@link Loopback})
 * against an honest multi-shard history, extended with the combinations the round-6 fixes could interact on:
 * <ul>
 *   <li>a <b>reshard</b> from topology epoch 1 (shards {0,1,2}) to epoch 2 (shards {0,1}; old shard 2's keys move to
 *       new shard 0, versions restart), after which any create at epoch 1 is refused {@code STALE_TOPOLOGY} naming 2;</li>
 *   <li><b>lagging serving nodes</b> (a stale prefix of each shard, or after the reshard a node still at epoch 1
 *       whose refusal names 1), whose honest but older bases and TAIL-at-0 answers must never roll the application
 *       back or empty it;</li>
 *   <li><b>bookmarks shaped like the real driver's</b>: {@code WATCH_PROGRESS} names every covered shard at its
 *       drained cursor, including a shard whose catch-up is still on its way (its pre-catch-up position);</li>
 *   <li>W6-3 inline catch-ups, {@code GAP_UNRECOVERABLE}, connection resets and <b>client restarts</b> at any
 *       persistence point.</li>
 * </ul>
 * The application keys its state by key and records each key's {@code gid} from the latest event that delivered it,
 * applying a base to the keys it holds under that {@code gid} (W5-10a). It checks every event against the genuine
 * history of the epoch it was served at, that nothing is skipped or rolled back, that every saved position names
 * only delivered commits and is never of epoch 2 while a key of a dropped shard is still held, and at the end that it
 * holds the store's state and the watch reports epoch 2's positions.
 */
@Timeout(300)
class Verify7TrustedWatchReshardModelTest {

    private static final int SEEDS = Integer.getInteger("verify7.seeds", 16);
    private static final long FIRST_SEED = Long.getLong("verify7.seed", 0x7EA5L);
    private static final String PREFIX = "/w/";
    private static final long E1 = 1L;
    private static final long E2 = 2L;

    @Test
    void aTrustedWatchFollowsAReshardUnderLaggingNodesGapsAndRestartsWithoutLossOrRollback() throws Exception {
        int reshards = 0;
        int lagging = 0;
        int restarts = 0;
        int dropped = 0;
        for (int i = 0; i < SEEDS; i++) {
            long seed = FIRST_SEED + i;
            Run run = new Run(seed, i % 2 == 0);
            try {
                run.play();
            } catch (AssertionError | Exception e) {
                throw new AssertionError("seed " + seed + (run.withInitial ? " (initial state)" : " (from-now)")
                        + ": " + e.getMessage() + "\ntrace: " + run.trace(), e);
            } finally {
                run.close();
            }
            reshards += run.resharded ? 1 : 0;
            lagging += run.laggingConnections;
            restarts += run.clientRestarts;
            dropped += run.droppedBases;
        }
        assertTrue(reshards > 0 && lagging > 0 && restarts > 0 && dropped > 0,
                "reshards=" + reshards + " lagging=" + lagging + " restarts=" + restarts + " dropped=" + dropped);
    }

    static int[] gidsOf(long epoch) {
        return epoch == E1 ? new int[]{0, 1, 2} : new int[]{0, 1};
    }

    static int e2Gid(String key) {
        return key.contains("/g1/") ? 1 : 0;
    }

    static final class Shard {
        final long epoch;
        final int gid;
        final List<Map<String, String>> commits = new ArrayList<>();
        long evicted = -1;

        Shard(long epoch, int gid) {
            this.epoch = epoch;
            this.gid = gid;
        }

        long latest() {
            return commits.size();
        }

        Map<String, String> stateAt(long s, Predicate<String> f) {
            Map<String, String> st = new TreeMap<>();
            for (int i = 0; i < s; i++) {
                commits.get(i).forEach((k, v) -> {
                    if (f.test(k)) {
                        if (v == null) {
                            st.remove(k);
                        } else {
                            st.put(k, v);
                        }
                    }
                });
            }
            return st;
        }

        Map<String, String> matching(long s, Predicate<String> f) {
            Map<String, String> out = new LinkedHashMap<>();
            commits.get((int) s - 1).forEach((k, v) -> {
                if (f.test(k)) {
                    out.put(k, v);
                }
            });
            return out;
        }
    }

    static final class App {
        final Map<String, String> state = new TreeMap<>();
        final Map<String, Integer> gidOf = new HashMap<>();
        final Map<String, Long> pos = new HashMap<>();
        boolean redeliveryAllowed;

        App copy() {
            App a = new App();
            a.state.putAll(state);
            a.gidOf.putAll(gidOf);
            a.pos.putAll(pos);
            return a;
        }
    }

    final class Run implements AutoCloseable {
        final long seed;
        final Random rng;
        final boolean withInitial;
        final Loopback loop;
        final Map<String, Shard> shards = new LinkedHashMap<>();
        final WatchTarget target;
        final Predicate<String> filter;
        final List<String> trace = new ArrayList<>();

        long epochNow = E1;
        boolean resharded;
        App app = new App();
        Store store;
        WatchSession ws;
        Conn conn;
        int clientRestarts;
        int laggingConnections;
        int droppedBases;
        int crashWindowRollbacks;
        long servingEpoch = E1;

        Run(long seed, boolean withInitial) throws Exception {
            this.seed = seed;
            this.rng = new Random(seed);
            this.withInitial = withInitial;
            this.loop = new Loopback();
            for (int g : gidsOf(E1)) {
                shards.put(E1 + "/" + g, new Shard(E1, g));
            }
            WatchTarget t = WatchTarget.prefix(PREFIX);
            target = withInitial ? t.with(WatchTarget.Flag.WITH_INITIAL_SNAPSHOT) : t;
            filter = target::matches;
        }

        Shard shard(long epoch, int gid) {
            return shards.get(epoch + "/" + gid);
        }

        String trace() {
            return String.join(" | ", trace.subList(Math.max(0, trace.size() - 70), trace.size()));
        }

        void note(String s) {
            trace.add(s);
        }

        void play() throws Exception {
            if (withInitial) {
                for (int i = 0; i < 6; i++) {
                    commit();
                }
            }
            store = new Store(new InMemoryCursorStore(), null);
            startClient();
            int steps = 160 + rng.nextInt(80);
            int reshardAt = 30 + rng.nextInt(steps - 60);
            for (int step = 0; step < steps; step++) {
                if (step == reshardAt) {
                    reshard();
                }
                int r = rng.nextInt(100);
                if (r < 22) {
                    commit();
                } else if (r < 64) {
                    sendNext();
                } else if (r < 72) {
                    progress();
                } else if (r < 76) {
                    reset("reset");
                } else if (r < 78) {
                    gap();
                } else if (r < 81) {
                    evictSome();
                } else if (r < 86) {
                    clientRestart();
                }
                ensureConnected();
            }
            quiesce();
        }

        void commit() {
            int[] gids = gidsOf(epochNow);
            int g = gids[rng.nextInt(gids.length)];
            Map<String, String> muts = new LinkedHashMap<>();
            for (int i = 0; i < 1 + rng.nextInt(3); i++) {
                int named = epochNow == E1 ? g : (g == 1 ? 1 : (rng.nextBoolean() ? 0 : 2));
                String k = (rng.nextInt(10) < 7 ? PREFIX : "/x/") + "g" + named + "/k" + rng.nextInt(3);
                muts.put(k, rng.nextInt(10) < 3 ? null : "e" + epochNow + "g" + g + "v" + rng.nextInt(1000));
            }
            Shard sh = shard(epochNow, g);
            sh.commits.add(muts);
            note("commit e" + epochNow + "g" + g + "@" + sh.latest() + muts.keySet());
        }

        void reshard() {
            Map<Integer, Map<String, String>> seedState = new HashMap<>();
            for (int g : gidsOf(E1)) {
                Shard old = shard(E1, g);
                old.stateAt(old.latest(), k -> true).forEach((k, v) ->
                        seedState.computeIfAbsent(e2Gid(k), x -> new LinkedHashMap<>()).put(k, v));
            }
            for (int g : gidsOf(E2)) {
                Shard sh = new Shard(E2, g);
                shards.put(E2 + "/" + g, sh);
                Map<String, String> init = seedState.get(g);
                if (init != null && !init.isEmpty()) {
                    sh.commits.add(init);
                }
            }
            epochNow = E2;
            resharded = true;
            note("RESHARD to epoch 2");
            reset("reshard");
        }

        void evictSome() {
            int[] gids = gidsOf(epochNow);
            Shard sh = shard(epochNow, gids[rng.nextInt(gids.length)]);
            if (sh.latest() > 0) {
                sh.evicted = Math.max(sh.evicted, rng.nextLong(sh.latest()) + 1);
                note("evict e" + sh.epoch + "g" + sh.gid + "<=" + sh.evicted);
            }
        }

        final class Conn {
            final Loopback.Link link;
            final long watchId;
            final long epoch;
            final Map<Integer, Long> limit;
            final Map<Integer, Long> pos = new HashMap<>();
            /** The drained cursor the real driver's bookmark names, which a shard mid catch-up keeps. */
            final Map<Integer, Long> drained = new HashMap<>();
            final Map<Integer, ArrayDeque<EdgeFrame>> snapshot = new HashMap<>();
            final Map<Integer, Long> snapshotSeq = new HashMap<>();
            boolean created;

            Conn(Loopback.Link link, long watchId, long epoch, Map<Integer, Long> limit) {
                this.link = link;
                this.watchId = watchId;
                this.epoch = epoch;
                this.limit = limit;
            }

            boolean alive() {
                return link.ended == null;
            }

            long latest(int g) {
                long l = shard(epoch, g).latest();
                return limit == null ? l : Math.min(l, limit.get(g));
            }
        }

        void ensureConnected() throws Exception {
            if (conn == null || !conn.alive()) {
                connect();
            }
        }

        void connect() throws Exception {
            WatchSession session = ws;
            Loopback.Link link = loop.open(err -> session.onTerminal(null, err));
            ws.onConnected(link.conn);
            EdgeFrame.WatchCreate create = link.next(EdgeFrame.WatchCreate.class);
            long asked = create.cursor().topologyEpoch();
            boolean lag = rng.nextInt(5) == 0;
            long nodeEpoch = lag && resharded && rng.nextBoolean() ? E1 : epochNow;
            Map<Integer, Long> limit = null;
            if (lag) {
                limit = new HashMap<>();
                for (int g : gidsOf(nodeEpoch)) {
                    long l = shard(nodeEpoch, g).latest();
                    limit.put(g, l == 0 ? 0L : rng.nextLong(l + 1));
                }
                laggingConnections++;
            }
            conn = new Conn(link, create.watchId(), nodeEpoch, limit);
            servingEpoch = nodeEpoch;
            note("create e" + asked + " " + create.cursor().components() + (create.withInitialSnapshot() ? " +snap" : "")
                    + " -> node e" + nodeEpoch + (lag ? " lagging " + limit : ""));
            if (asked != nodeEpoch) {
                note("> WATCH_CANCELED(STALE_TOPOLOGY, names " + nodeEpoch + ")");
                ws.onPerWatch(link.conn, new StaleTopologyException("stale", ErrorCode.STALE_TOPOLOGY, "stale",
                        nodeEpoch));
                return;
            }
            if (rng.nextInt(25) == 0) {
                cancelGap("at create");
                return;
            }
            List<EdgeFrame.ShardMode> modes = new ArrayList<>();
            for (int g : gidsOf(nodeEpoch)) {
                Shard sh = shard(nodeEpoch, g);
                long latest = conn.latest(g);
                long requested = create.cursor().components().stream().filter(c -> c.gid() == g)
                        .mapToLong(WatchCursor.Component::s).findFirst().orElse(0L);
                long c = create.withInitialSnapshot() ? 0L : requested == 0L ? latest : requested;
                EdgeFrame.Mode mode;
                if (latest == 0) {
                    mode = EdgeFrame.Mode.TAIL;
                    conn.pos.put(g, 0L);
                    conn.drained.put(g, 0L);
                } else if ((sh.evicted >= 0 && c < sh.evicted && conn.limit == null) || c == 0) {
                    mode = EdgeFrame.Mode.SNAPSHOT_FIRST;
                    conn.drained.put(g, c);
                    queueSnapshot(g);
                } else {
                    mode = EdgeFrame.Mode.TAIL;
                    conn.pos.put(g, c);
                    conn.drained.put(g, c);
                }
                modes.add(new EdgeFrame.ShardMode(g, latest, mode));
            }
            deliver(new EdgeFrame.WatchCreated(conn.watchId, modes));
            conn.created = true;
        }

        void queueSnapshot(int g) {
            Shard sh = shard(conn.epoch, g);
            long s = conn.latest(g);
            conn.snapshot.put(g, new ArrayDeque<>(StreamFixtures.watchSnapshotFrames(conn.watchId, g, s,
                    sh.stateAt(s, filter), 48)));
            conn.snapshotSeq.put(g, s);
            conn.pos.remove(g);
        }

        void sendNext() throws Exception {
            if (conn == null || !conn.alive() || !conn.created) {
                return;
            }
            List<Integer> ready = new ArrayList<>();
            for (int g : gidsOf(conn.epoch)) {
                if (conn.snapshot.containsKey(g) || conn.pos.getOrDefault(g, Long.MAX_VALUE) < conn.latest(g)) {
                    ready.add(g);
                }
            }
            if (!ready.isEmpty()) {
                sendNextOf(ready.get(rng.nextInt(ready.size())));
            }
        }

        void sendNextOf(int g) throws Exception {
            ArrayDeque<EdgeFrame> snap = conn.snapshot.get(g);
            if (snap != null) {
                EdgeFrame f = snap.poll();
                if (snap.isEmpty()) {
                    conn.snapshot.remove(g);
                    long s = conn.snapshotSeq.remove(g);
                    conn.pos.put(g, s);
                    conn.drained.put(g, s);
                }
                deliver(f);
                return;
            }
            Shard sh = shard(conn.epoch, g);
            long p = conn.pos.get(g);
            if (sh.evicted >= 0 && p < sh.evicted && conn.limit == null) {
                if (rng.nextInt(4) == 0) {
                    cancelGap("fell behind g" + g);
                } else {
                    note("inline catch-up e" + conn.epoch + "g" + g + "@" + conn.latest(g));
                    queueSnapshot(g);
                    sendNextOf(g);
                }
                return;
            }
            long s = p + 1;
            conn.pos.put(g, s);
            conn.drained.put(g, s);
            Map<String, String> m = sh.matching(s, filter);
            if (m.isEmpty()) {
                return;
            }
            List<EdgeFrame.WatchChange> changes = new ArrayList<>();
            m.forEach((k, v) -> changes.add(v == null ? EdgeFrame.WatchChange.delete(k)
                    : EdgeFrame.WatchChange.put(k, v.getBytes(StandardCharsets.UTF_8))));
            deliver(new EdgeFrame.WatchEvent(conn.watchId, g, s, 1_000L + s, changes));
        }

        /** The real driver's coalesced bookmark: every covered shard at its drained cursor, mid catch-up included. */
        void progress() throws Exception {
            if (conn == null || !conn.alive() || !conn.created) {
                return;
            }
            List<WatchCursor.Component> comps = new ArrayList<>();
            for (int g : gidsOf(conn.epoch)) {
                comps.add(new WatchCursor.Component(g, conn.drained.getOrDefault(g, 0L)));
            }
            deliver(new EdgeFrame.WatchProgress(conn.watchId, new WatchCursor(conn.epoch, comps), 5_000L));
        }

        void deliver(EdgeFrame f) {
            note("> " + Verify6TrustedWatchModelTest.describe(f));
            servingEpoch = conn.epoch;
            ws.onFrame(conn.link.conn, f);
        }

        void reset(String why) {
            if (conn != null && conn.alive()) {
                note("reset (" + why + ")");
                conn.link.conn.fail(new UnavailableException("edge connection closed by server (" + why + ")"));
            }
        }

        void gap() {
            if (conn != null && conn.alive() && conn.created) {
                cancelGap("mid-stream");
            }
        }

        void cancelGap(String why) {
            note("GAP_UNRECOVERABLE " + why);
            ws.onPerWatch(conn.link.conn, new GapUnrecoverableException("gap", ErrorCode.GAP_UNRECOVERABLE, "gap"));
        }

        void startClient() throws Exception {
            ws = new WatchSession(target, SignedChainVerifier.trustUnverified(), Loopback.LIMITS, store, "w",
                    Optional.empty());
            App current = app;
            ws.subscribe(new Flow.Subscriber<>() {
                @Override
                public void onSubscribe(Flow.Subscription s) {
                    s.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(WatchEvent e) {
                    apply(current, e);
                }

                @Override
                public void onError(Throwable t) {
                    throw new AssertionError("the watch ended under honest faults: " + t, t);
                }

                @Override
                public void onComplete() {
                }
            });
            conn = null;
            connect();
        }

        void clientRestart() throws Exception {
            List<Store.Save> saves = store.saves;
            int k = saves.size() - 1 - rng.nextInt(Math.min(saves.size(), 3));
            boolean beforeSave = k >= 1 && rng.nextBoolean();
            App restoredApp = saves.get(k).app.copy();
            WatchCursor durable = saves.get(beforeSave ? k - 1 : k).cursor;
            if (durable == null && !withInitial) {
                return;
            }
            InMemoryCursorStore restored = new InMemoryCursorStore();
            if (durable != null) {
                restored.save("w", durable);
            }
            note("client-restart at save " + k + (beforeSave ? " (before it)" : "") + " durable=" + durable);
            clientRestarts++;
            if (conn != null) {
                conn.link.conn.close();
            }
            conn = null;
            app = restoredApp;
            app.redeliveryAllowed = true;
            store = new Store(restored, durable);
            startClient();
        }

        void apply(App a, WatchEvent e) {
            int g = e.gid();
            long ep = servingEpoch;
            Shard sh = shard(ep, g);
            if (e.isBase() && sh == null) {
                assertTrue(e.changes().isEmpty() && e.s() == 0L, "a base for g" + g + " which epoch " + ep
                        + " does not have must be the empty base at 0: " + e);
                droppedBases++;
                dropGid(a, g);
                note("app dropped-shard BASE g" + g);
                return;
            }
            assertTrue(sh != null, "an event for g" + g + " which epoch " + ep + " does not have: " + e);
            String pk = ep + "/" + g;
            Long pos = a.pos.get(pk);
            if (e.isBase()) {
                Map<String, String> got = new TreeMap<>();
                for (ConfigChange c : e.changes()) {
                    got.put(c.key(), new String(c.value(), StandardCharsets.UTF_8));
                }
                assertEquals(sh.stateAt(e.s(), filter), got, "BASE of e" + ep + "g" + g + " at " + e.s());
                if (pos != null && e.s() < pos) {
                    if (!a.redeliveryAllowed) {
                        throw new AssertionError("BASE of e" + ep + "g" + g + " at " + e.s()
                                + " rolls the application back from " + pos);
                    }
                    // After a crash between handing a base over and persisting its position, the durable floor is
                    // below what the application holds, so an honest lagging node's older base is accepted: finding
                    // V7-9 (Verify7CrashWindowRollbackFindingTest). Counted, applied, and convergence still checked.
                    crashWindowRollbacks++;
                    note("crash-window rollback e" + ep + "g" + g + " " + pos + " -> " + e.s());
                }
                dropGid(a, g);
                got.forEach((k, v) -> {
                    a.state.put(k, v);
                    a.gidOf.put(k, g);
                });
                a.pos.put(pk, e.s());
                note("app BASE e" + ep + "g" + g + "@" + e.s());
                return;
            }
            if (pos != null && e.s() <= pos) {
                if (!a.redeliveryAllowed) {
                    throw new AssertionError("CHANGES of e" + ep + "g" + g + " at " + e.s() + " redelivered at or "
                            + "below " + pos + " on a live watch");
                }
                return;
            }
            long from = pos == null ? 0L : pos;
            for (long s = from + 1; s < e.s(); s++) {
                if (!sh.matching(s, filter).isEmpty()) {
                    throw new AssertionError("CHANGES of e" + ep + "g" + g + " at " + e.s() + " but the application "
                            + "holds it only through " + from + ": matching commit " + s + " was never delivered");
                }
            }
            Map<String, String> got = new LinkedHashMap<>();
            for (ConfigChange c : e.changes()) {
                got.put(c.key(), c.isDelete() ? null : new String(c.value(), StandardCharsets.UTF_8));
            }
            assertEquals(sh.matching(e.s(), filter), got, "CHANGES of e" + ep + "g" + g + " at " + e.s());
            got.forEach((k, v) -> {
                if (v == null) {
                    a.state.remove(k);
                    a.gidOf.remove(k);
                } else {
                    a.state.put(k, v);
                    a.gidOf.put(k, g);
                }
            });
            a.pos.put(pk, e.s());
        }

        void dropGid(App a, int g) {
            a.gidOf.entrySet().removeIf(en -> {
                if (en.getValue() == g) {
                    a.state.remove(en.getKey());
                    return true;
                }
                return false;
            });
        }

        void checkSave(WatchCursor saved) {
            long ep = saved.topologyEpoch();
            for (WatchCursor.Component c : saved.components()) {
                Shard sh = shard(ep, c.gid());
                assertTrue(sh != null, "a cursor of epoch " + ep + " saved naming g" + c.gid() + " it does not have");
                long have = app.pos.getOrDefault(ep + "/" + c.gid(), 0L);
                for (long s = have + 1; s <= c.s() && s <= sh.latest(); s++) {
                    if (!sh.matching(s, filter).isEmpty()) {
                        throw new AssertionError("cursor saved at e" + ep + "g" + c.gid() + "=" + c.s() + " while the "
                                + "application holds it only through " + have + ": a crash now never delivers "
                                + "matching commit " + s + " (W6-1)");
                    }
                }
            }
            if (ep == E2) {
                for (Map.Entry<String, Integer> en : app.gidOf.entrySet()) {
                    if (en.getValue() == 2) {
                        throw new AssertionError("a position of epoch 2 saved while the application still holds "
                                + en.getKey() + " under shard 2, which epoch 2 dropped (W5-10a)");
                    }
                }
            }
        }

        void quiesce() throws Exception {
            note("quiesce");
            for (int i = 0; i < 20_000; i++) {
                ensureConnected();
                if (conn.limit != null || conn.epoch != epochNow) {
                    reset("drain a lagging node");
                    continue;
                }
                if (!conn.created) {
                    reset("not created");
                    continue;
                }
                Integer next = null;
                for (int g : gidsOf(conn.epoch)) {
                    if (conn.snapshot.containsKey(g) || conn.pos.getOrDefault(g, Long.MAX_VALUE) < conn.latest(g)) {
                        next = g;
                        break;
                    }
                }
                if (next == null && conn.alive()) {
                    break;
                }
                if (next != null) {
                    sendNextOf(next);
                }
            }
            progress();
            assertTrue(conn.alive(), "the final connection ended: " + conn.link.ended);
            assertTrue(!ws.watchTerminal().isDone(), "the watch ended under honest faults");
            Map<String, String> truth = new TreeMap<>();
            for (int g : gidsOf(epochNow)) {
                Shard sh = shard(epochNow, g);
                truth.putAll(sh.stateAt(sh.latest(), filter));
            }
            assertEquals(truth, app.state, "the application does not hold the store's state at epoch " + epochNow);
            WatchCursor reported = ws.cursorVector();
            assertEquals(epochNow, reported.topologyEpoch(), "Watch.cursor()'s topology epoch after quiescence");
            for (int g : gidsOf(epochNow)) {
                long r = reported.components().stream().filter(c -> c.gid() == g)
                        .mapToLong(WatchCursor.Component::s).findFirst().orElse(-1L);
                assertEquals(shard(epochNow, g).latest(), r, "e" + epochNow + "g" + g + ": Watch.cursor()");
            }
        }

        @Override
        public void close() throws Exception {
            loop.close();
        }

        final class Store implements CursorStore {
            record Save(WatchCursor cursor, App app) {
            }

            final InMemoryCursorStore delegate;
            final List<Save> saves = new ArrayList<>();

            Store(InMemoryCursorStore delegate, WatchCursor start) {
                this.delegate = delegate;
                saves.add(new Save(start, app.copy()));
            }

            @Override
            public void save(String k, WatchCursor cursor) {
                checkSave(cursor);
                delegate.save(k, cursor);
                saves.add(new Save(cursor, app.copy()));
            }

            @Override
            public Optional<WatchCursor> load(String k) {
                return delegate.load(k);
            }

            @Override
            public Loaded loadChecked(String k) {
                return delegate.loadChecked(k);
            }
        }
    }
}
