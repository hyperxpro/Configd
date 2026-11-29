package io.configd.client.edge;

import io.configd.client.Carrier;
import io.configd.client.ConfigdException;
import io.configd.client.CursorStore;
import io.configd.client.ErrorClassifier;
import io.configd.client.GapUnrecoverableException;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.Reaction;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 6, property 1 and 2 for the trusted-edge watch (RFC 02 W2-6, W3-4a, W5-10, W5-10a, W6-1, W6-3,
 * W6-4): a seeded, model-based run of a {@link WatchSession} against an honest server simulated from a genuine
 * multi-shard history (deletes, shards that stay empty, keys moving between present and absent, commits that touch
 * only keys outside the target), under honest faults: a connection reset at any frame boundary, a server restart
 * (its replay window is lost), a retained window that moves past the stream (W6-3 inline catch-up), a
 * {@code GAP_UNRECOVERABLE} (W6-4), and a client process restart from the persisted cursor at a persistence point.
 *
 * <p>The application applies events exactly as {@link WatchEvent} documents: {@code CHANGES} in order, deduplicated by
 * {@code (gid, S)} against its own durable per-shard position, and a {@code BASE} replaces what it holds for the
 * shard. It checks, on every event, that nothing matching the target was skipped and nothing older than what it holds
 * was applied; on every cursor save, that the position saved is one whose events it already has (W6-1); and at the
 * end, that it holds exactly the server's state.
 *
 * <p>The driver runs on the test thread over real {@code EdgeConnection}s ({@link Loopback}), so a seed replays
 * exactly. {@code -Dverify6.seeds=N} runs more seeds; {@code -Dverify6.seed=S} starts elsewhere.
 */
@Timeout(300)
class Verify6TrustedWatchModelTest {

    private static final int SEEDS = Integer.getInteger("verify6.seeds", 8);
    private static final long FIRST_SEED = Long.getLong("verify6.seed", 0x6A11L);
    private static final int[] GIDS = {0, 1, 2};
    private static final String PREFIX = "/w/";

    @Test
    void anAppliedTrustedWatchConvergesAndNeverLosesOrRegressesAnUpdate() throws Exception {
        int restarts = 0;
        int resets = 0;
        int gaps = 0;
        for (int i = 0; i < SEEDS; i++) {
            long seed = FIRST_SEED + i;
            Run run = new Run(seed, Profile.values()[i % Profile.values().length]);
            try {
                run.play();
            } catch (AssertionError | Exception e) {
                AssertionError wrapped = new AssertionError("seed " + seed + " (" + run.profile + "): "
                        + e.getMessage() + "\ntrace: " + run.trace(), e);
                throw wrapped;
            } finally {
                run.close();
            }
            restarts += run.clientRestarts;
            resets += run.resets;
            gaps += run.gapCancels;
        }
        // The faults this test exists for were exercised, so a pass is not vacuous.
        assertTrue(restarts > 0 && resets > 0 && gaps > 0,
                "restarts=" + restarts + " resets=" + resets + " gaps=" + gaps);
    }

    enum Profile {
        /** A from-now PREFIX watch created on an empty server: every commit after creation is its state. */
        FROM_NOW_PREFIX,
        /** A PREFIX watch with the existing state requested, on a server that already holds data. */
        INITIAL_SNAPSHOT_PREFIX,
        /** A from-now KEY watch on an empty server (one covered shard). */
        FROM_NOW_KEY
    }

    // ---- the genuine history ---------------------------------------------------------------------------------

    /** One shard's commits: commit s is commits.get(s - 1), a key to its new value (null: deleted). */
    static final class Shard {
        final int gid;
        final List<Map<String, String>> commits = new ArrayList<>();
        /** The ring's last evicted seq, as FanOutBuffer reports it (-1: nothing evicted). */
        long evicted = -1;

        Shard(int gid) {
            this.gid = gid;
        }

        long latest() {
            return commits.size();
        }

        Map<String, String> stateAt(long s, java.util.function.Predicate<String> filter) {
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

        Map<String, String> matching(long s, java.util.function.Predicate<String> filter) {
            Map<String, String> out = new LinkedHashMap<>();
            commits.get((int) s - 1).forEach((k, v) -> {
                if (filter.test(k)) {
                    out.put(k, v);
                }
            });
            return out;
        }
    }

    static String key(int gid, int i, boolean inTarget) {
        return (inTarget ? PREFIX : "/x/") + "g" + gid + "/k" + i;
    }

    // ---- the application -------------------------------------------------------------------------------------

    /** The application's durable state, built only from the events it was handed. */
    static final class App {
        final Map<Integer, Map<String, String>> state = new HashMap<>();
        final Map<Integer, Long> pos = new HashMap<>();
        /** Set after a client restart: a redelivery at or below pos is allowed (at-least-once), and dropped. */
        boolean redeliveryAllowed;
        int duplicatesDropped;

        App copy() {
            App a = new App();
            state.forEach((g, m) -> a.state.put(g, new TreeMap<>(m)));
            a.pos.putAll(pos);
            return a;
        }
    }

    // ---- one seeded run ---------------------------------------------------------------------------------------

    final class Run implements AutoCloseable {
        final long seed;
        final Profile profile;
        final Random rng;
        final Loopback loop;
        final Map<Integer, Shard> shards = new LinkedHashMap<>();
        final List<String> trace = new ArrayList<>();
        final WatchTarget target;
        final java.util.function.Predicate<String> filter;
        final int[] covered;

        App app = new App();
        Store store;
        WatchSession ws;
        Conn conn;
        int clientRestarts;
        int resets;
        int gapCancels;
        long nextWatchIdHint = 1;

        Run(long seed, Profile profile) throws Exception {
            this.seed = seed;
            this.profile = profile;
            this.rng = new Random(seed);
            this.loop = new Loopback();
            for (int g : GIDS) {
                shards.put(g, new Shard(g));
            }
            switch (profile) {
                case FROM_NOW_PREFIX -> {
                    target = WatchTarget.prefix(PREFIX);
                    covered = GIDS.clone();
                }
                case INITIAL_SNAPSHOT_PREFIX -> {
                    target = WatchTarget.prefix(PREFIX).with(WatchTarget.Flag.WITH_INITIAL_SNAPSHOT);
                    covered = GIDS.clone();
                }
                default -> {
                    target = WatchTarget.key(key(1, 0, true));
                    covered = new int[]{1};
                }
            }
            filter = target::matches;
        }

        String trace() {
            int from = Math.max(0, trace.size() - 60);
            return String.join(" | ", trace.subList(from, trace.size()));
        }

        void note(String s) {
            trace.add(s);
        }

        void play() throws Exception {
            if (profile == Profile.INITIAL_SNAPSHOT_PREFIX) {
                for (int i = 0; i < 6; i++) {
                    commit();
                }
            }
            store = new Store(new InMemoryCursorStore(), null);
            startClient();
            int steps = 160 + rng.nextInt(80);
            for (int step = 0; step < steps; step++) {
                int r = rng.nextInt(100);
                if (r < 22) {
                    commit();
                } else if (r < 70) {
                    sendNext();
                } else if (r < 75) {
                    progress();
                } else if (r < 80) {
                    reset("reset");
                } else if (r < 82) {
                    gapUnrecoverable();
                } else if (r < 85) {
                    evictSome();
                } else if (r < 87) {
                    serverRestart();
                } else if (r < 90) {
                    clientRestart();
                }
                ensureConnected();
            }
            quiesce();
        }

        // ---- server side ---------------------------------------------------------------------------------

        void commit() {
            int g = covered.length == 1 && rng.nextInt(3) == 0 ? covered[0] : GIDS[rng.nextInt(GIDS.length)];
            if (g == 2 && seed % 3 == 0) {
                g = 0; // in a third of the seeds shard 2 is never written: it stays at position 0 throughout
            }
            Shard sh = shards.get(g);
            long s = sh.latest() + 1;
            Map<String, String> muts = new LinkedHashMap<>();
            int n = 1 + rng.nextInt(3);
            for (int i = 0; i < n; i++) {
                boolean inTarget = rng.nextInt(10) < 7;
                String k = key(g, rng.nextInt(3), inTarget);
                muts.put(k, rng.nextInt(10) < 3 ? null : "g" + g + "s" + s + "v" + rng.nextInt(1000));
            }
            sh.commits.add(muts);
            note("commit g" + g + "@" + s + muts.keySet());
        }

        void evictSome() {
            Shard sh = shards.get(GIDS[rng.nextInt(GIDS.length)]);
            if (sh.latest() > 0) {
                sh.evicted = Math.max(sh.evicted, rng.nextLong(sh.latest()) + 1);
                note("evict g" + sh.gid + "<=" + sh.evicted);
            }
        }

        /** An honest restart: the replay ring is gone, the data is not; the connection drops. */
        void serverRestart() throws Exception {
            for (Shard sh : shards.values()) {
                sh.evicted = Math.max(sh.evicted, sh.latest());
            }
            note("server-restart");
            reset("server restart");
        }

        // ---- the connection ------------------------------------------------------------------------------

        final class Conn {
            final Loopback.Link link;
            final long watchId;
            final Map<Integer, Long> pos = new HashMap<>();
            final Map<Integer, ArrayDeque<EdgeFrame>> snapshot = new HashMap<>();
            final Map<Integer, Long> snapshotSeq = new HashMap<>();
            boolean created;

            Conn(Loopback.Link link, long watchId) {
                this.link = link;
                this.watchId = watchId;
            }

            boolean alive() {
                return link.ended == null;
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
            conn = new Conn(link, create.watchId());
            note("create " + create.cursor().components() + (create.withInitialSnapshot() ? " +snap" : ""));
            respond(create);
        }

        /** The honest server's answer (FanOutConnectionDriver.coreCursorFor + FanOutSessionCore.decideMode). */
        void respond(EdgeFrame.WatchCreate create) throws Exception {
            if (rng.nextInt(25) == 0) {
                cancelGap("at create");
                return;
            }
            List<EdgeFrame.ShardMode> modes = new ArrayList<>();
            for (int g : covered) {
                Shard sh = shards.get(g);
                long requested = component(create.cursor(), g);
                long c = create.withInitialSnapshot() ? 0L : requested == 0L ? sh.latest() : requested;
                EdgeFrame.Mode mode;
                if (sh.latest() == 0) {
                    mode = EdgeFrame.Mode.TAIL;
                    conn.pos.put(g, 0L);
                } else if ((sh.evicted >= 0 && c < sh.evicted) || c == 0) {
                    mode = EdgeFrame.Mode.SNAPSHOT_FIRST;
                    queueSnapshot(g);
                } else {
                    mode = EdgeFrame.Mode.TAIL;
                    conn.pos.put(g, c);
                }
                modes.add(new EdgeFrame.ShardMode(g, sh.latest(), mode));
            }
            deliver(new EdgeFrame.WatchCreated(conn.watchId, modes));
            conn.created = true;
        }

        void queueSnapshot(int g) {
            Shard sh = shards.get(g);
            long s = sh.latest();
            conn.snapshot.put(g, new ArrayDeque<>(StreamFixtures.watchSnapshotFrames(conn.watchId, g, s,
                    sh.stateAt(s, filter), 48)));
            conn.snapshotSeq.put(g, s);
            conn.pos.remove(g);
        }

        void sendNext() throws Exception {
            if (!conn.alive() || !conn.created) {
                return;
            }
            List<Integer> ready = new ArrayList<>();
            for (int g : covered) {
                if (conn.snapshot.containsKey(g) || conn.pos.getOrDefault(g, Long.MAX_VALUE)
                        < shards.get(g).latest()) {
                    ready.add(g);
                }
            }
            if (ready.isEmpty()) {
                return;
            }
            int g = ready.get(rng.nextInt(ready.size()));
            sendNextOf(g);
        }

        void sendNextOf(int g) throws Exception {
            ArrayDeque<EdgeFrame> snap = conn.snapshot.get(g);
            if (snap != null) {
                EdgeFrame f = snap.poll();
                if (snap.isEmpty()) {
                    conn.snapshot.remove(g);
                    conn.pos.put(g, conn.snapshotSeq.remove(g));
                }
                deliver(f);
                return;
            }
            Shard sh = shards.get(g);
            long p = conn.pos.get(g);
            if (sh.evicted >= 0 && p < sh.evicted) {
                // W6-3: this shard's drain fell behind the ring; the honest server either catches it up inline
                // or (W6-4) cannot serve it at all.
                if (rng.nextInt(4) == 0) {
                    cancelGap("fell behind g" + g);
                } else {
                    note("inline catch-up g" + g + "@" + sh.latest());
                    queueSnapshot(g);
                    sendNextOf(g);
                }
                return;
            }
            long s = p + 1;
            conn.pos.put(g, s);
            Map<String, String> m = sh.matching(s, filter);
            if (m.isEmpty()) {
                return; // a commit with no matching key produces no WATCH_EVENT (W5-6)
            }
            List<EdgeFrame.WatchChange> changes = new ArrayList<>();
            m.forEach((k, v) -> changes.add(v == null ? EdgeFrame.WatchChange.delete(k)
                    : EdgeFrame.WatchChange.put(k, v.getBytes(StandardCharsets.UTF_8))));
            deliver(new EdgeFrame.WatchEvent(conn.watchId, g, s, 1_000L + s, changes));
        }

        void progress() throws Exception {
            if (!conn.alive() || !conn.created) {
                return;
            }
            List<WatchCursor.Component> comps = new ArrayList<>();
            for (int g : covered) {
                Long p = conn.pos.get(g);
                if (p != null) {
                    comps.add(new WatchCursor.Component(g, p));
                }
            }
            if (!comps.isEmpty()) {
                deliver(new EdgeFrame.WatchProgress(conn.watchId, new WatchCursor(1L, comps), 5_000L));
            }
        }

        void deliver(EdgeFrame f) {
            note("> " + describe(f));
            ws.onFrame(conn.link.conn, f);
        }

        void reset(String why) {
            if (conn != null && conn.alive()) {
                resets++;
                note("reset (" + why + ")");
                conn.link.conn.fail(new UnavailableException("edge connection closed by server (" + why + ")"));
            }
        }

        void gapUnrecoverable() {
            if (conn != null && conn.alive() && conn.created) {
                cancelGap("mid-stream");
            }
        }

        void cancelGap(String why) {
            gapCancels++;
            note("GAP_UNRECOVERABLE " + why);
            Reaction r = ErrorClassifier.classify(ErrorCode.GAP_UNRECOVERABLE, Carrier.WATCH_CANCELED, "gap", 0L);
            ConfigdException e = ((Reaction.PerWatch) r).exception();
            assertTrue(e instanceof GapUnrecoverableException, String.valueOf(e));
            ws.onPerWatch(conn.link.conn, e);
            assertTrue(!conn.alive(), "a per-watch GAP_UNRECOVERABLE on a dedicated connection ends the connection");
        }

        // ---- the client process ---------------------------------------------------------------------------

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
            connect();
        }

        /** A crash right after (or right before) a persistence point; the server keeps its state. */
        void clientRestart() throws Exception {
            // saves.get(0) is the process's own starting point (what it was restored from), never a real save.
            List<Store.Save> saves = store.saves;
            int k = saves.size() - 1 - rng.nextInt(Math.min(saves.size(), 3));
            boolean beforeSave = k >= 1 && rng.nextBoolean();
            App restoredApp = saves.get(k).app.copy();
            WatchCursor durable = saves.get(beforeSave ? k - 1 : k).cursor;
            if (durable == null && !target.withInitialSnapshot()) {
                // Nothing durable: the restarted process starts a brand-new from-now watch, which by definition
                // owes nothing from before it. That is not a resume, so there is no W6-1 claim to check.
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

        // ---- the application's rule and its checks -------------------------------------------------------

        void apply(App a, WatchEvent e) {
            int g = e.gid();
            Shard sh = shards.get(g);
            assertTrue(contains(covered, g), "event for a shard the watch does not cover: " + e);
            Long pos = a.pos.get(g);
            if (e.isBase()) {
                Map<String, String> expected = sh.stateAt(e.s(), filter);
                Map<String, String> got = new TreeMap<>();
                for (ConfigChange c : e.changes()) {
                    got.put(c.key(), new String(c.value(), StandardCharsets.UTF_8));
                }
                assertEquals(expected, got, "BASE of g" + g + " at " + e.s() + " is not the shard's state there");
                if (pos != null && e.s() < pos) {
                    throw new AssertionError("BASE of g" + g + " at " + e.s() + " rolls the application back from "
                            + pos + ": it now applies values older than ones it already applied");
                }
                a.state.put(g, got);
                a.pos.put(g, e.s());
                note("app BASE g" + g + "@" + e.s());
                return;
            }
            if (pos != null && e.s() <= pos) {
                if (!a.redeliveryAllowed) {
                    throw new AssertionError("CHANGES of g" + g + " at " + e.s() + " redelivered at or below "
                            + pos + " on a live watch (the driver dedups by (gid, S))");
                }
                a.duplicatesDropped++;
                return; // the documented dedup by (gid, S): idempotent
            }
            long from = pos == null ? 0L : pos;
            for (long s = from + 1; s < e.s(); s++) {
                if (!sh.matching(s, filter).isEmpty()) {
                    throw new AssertionError("CHANGES of g" + g + " at " + e.s() + " but the application holds g"
                            + g + " only through " + from + ": matching commit " + s + " " + sh.matching(s, filter)
                            + " was never delivered (lost update)");
                }
            }
            Map<String, String> expected = sh.matching(e.s(), filter);
            Map<String, String> got = new LinkedHashMap<>();
            for (ConfigChange c : e.changes()) {
                got.put(c.key(), c.isDelete() ? null : new String(c.value(), StandardCharsets.UTF_8));
            }
            assertEquals(expected, got, "CHANGES of g" + g + " at " + e.s() + " is not the genuine commit");
            Map<String, String> st = a.state.computeIfAbsent(g, x -> new TreeMap<>());
            got.forEach((k, v) -> {
                if (v == null) {
                    st.remove(k);
                } else {
                    st.put(k, v);
                }
            });
            a.pos.put(g, e.s());
            note("app CHANGES g" + g + "@" + e.s());
        }

        /** W6-1: a saved position names only commits whose matching changes the application already has. */
        void checkSave(WatchCursor saved) {
            for (WatchCursor.Component c : saved.components()) {
                Shard sh = shards.get(c.gid());
                long have = app.pos.getOrDefault(c.gid(), 0L);
                for (long s = have + 1; s <= c.s() && s <= sh.latest(); s++) {
                    if (!sh.matching(s, filter).isEmpty()) {
                        throw new AssertionError("cursor saved at g" + c.gid() + "=" + c.s()
                                + " while the application holds g" + c.gid() + " only through " + have
                                + ": a crash now never delivers matching commit " + s + " (W6-1)");
                    }
                }
            }
        }

        void quiesce() throws Exception {
            note("quiesce");
            for (int round = 0; round < 10_000; round++) {
                ensureConnected();
                boolean pending = false;
                for (int g : covered) {
                    if (conn.snapshot.containsKey(g) || conn.pos.getOrDefault(g, Long.MAX_VALUE)
                            < shards.get(g).latest()) {
                        pending = true;
                        sendNextOf(g);
                        break;
                    }
                }
                if (!pending && conn.alive()) {
                    break;
                }
            }
            progress();
            assertTrue(conn.alive(), "the final connection ended: " + conn.link.ended);
            assertTrue(!ws.watchTerminal().isDone(), "the watch ended under honest faults");
            for (int g : covered) {
                Shard sh = shards.get(g);
                Map<String, String> truth = sh.stateAt(sh.latest(), filter);
                Map<String, String> held = app.state.getOrDefault(g, Map.of());
                assertEquals(truth, held, "g" + g + ": the application does not hold the server's state at "
                        + sh.latest());
                long reported = component(ws.cursorVector(), g);
                assertEquals(sh.latest(), reported, "g" + g + ": Watch.cursor() after quiescence");
            }
        }

        @Override
        public void close() throws Exception {
            loop.close();
        }

        /** Records every save with the application state at that instant (a crash point), and checks W6-1. */
        final class Store implements CursorStore {
            record Save(WatchCursor cursor, App app) {
            }

            final InMemoryCursorStore delegate;
            final List<Save> saves = new ArrayList<>();

            /** {@code start}: the cursor this process starts from (null: none), recorded as baseline save 0. */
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

    // ---- helpers ------------------------------------------------------------------------------------------

    static long component(WatchCursor c, int gid) {
        return c.components().stream().filter(x -> x.gid() == gid).mapToLong(WatchCursor.Component::s)
                .findFirst().orElse(0L);
    }

    static boolean contains(int[] a, int v) {
        for (int x : a) {
            if (x == v) {
                return true;
            }
        }
        return false;
    }

    static String describe(EdgeFrame f) {
        return switch (f) {
            case EdgeFrame.WatchEvent e -> "EVENT g" + e.gid() + "@" + e.s();
            case EdgeFrame.WatchCreated c -> "CREATED " + c.shards();
            case EdgeFrame.WatchSnapshotBegin b -> "SNAP_BEGIN g" + b.gid() + "@" + b.snapshotSeq();
            case EdgeFrame.WatchSnapshotChunk c -> "SNAP_CHUNK g" + c.gid() + "#" + c.index();
            case EdgeFrame.WatchSnapshotEnd e -> "SNAP_END g" + e.gid() + "@" + e.snapshotSeq();
            case EdgeFrame.WatchProgress p -> "PROGRESS " + p.cursor().components();
            default -> f.getClass().getSimpleName();
        };
    }
}
