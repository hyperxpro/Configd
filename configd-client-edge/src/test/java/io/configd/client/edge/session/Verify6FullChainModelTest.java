package io.configd.client.edge.session;

import io.configd.client.ChainVerificationException;
import io.configd.client.ConfigdException;
import io.configd.client.CursorStore;
import io.configd.client.EpochStore;
import io.configd.client.GapUnrecoverableException;
import io.configd.client.HostileServerLimits;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.UnavailableException;
import io.configd.client.edge.ConfigChange;
import io.configd.client.edge.WatchEvent;
import io.configd.client.edge.WatchTarget;
import io.configd.distribution.CommitNotification;
import io.configd.distribution.wire.ChainAttestation;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.ErrorCode;
import io.configd.distribution.wire.WatchCursor;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigMutation;
import io.configd.store.HamtMap;
import io.configd.store.VersionedValue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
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
 * Verification round 6, properties 1 and 2 for {@code full_chain_verify} under honest faults only (RFC 02 W3-4a,
 * W5-10a, W6-1, W6-3, W6-4, W8-4a rules 5-10, W8-4b, W8-4c, W8-4d): a seeded, model-based run of a
 * {@link FullChainWatch} on the manual-executor harness against an honest serving node simulated from a genuine,
 * key-holder-signed multi-shard history with several keys per shard (deletes, a shard that may stay empty, keys that
 * come and go, commits outside the target). Honest faults: a reset at any frame boundary, a server restart (the
 * replay ring is lost), the ring moving past a live shard (W6-3 catch-up, an attested base), a
 * {@code GAP_UNRECOVERABLE}, and a client process restart at a persistence point, with the cursor and epoch stores
 * exactly as they were at that point.
 *
 * <p>An honest run must never end the watch. The application applies events as {@link WatchEvent} documents, and
 * checks what {@link Verify6FullChainModelTest} states in each assertion message: nothing skipped, nothing older
 * than what it holds, every saved position already delivered (W6-1), and the server's state at the end.
 */
@Timeout(300)
class Verify6FullChainModelTest {

    private static final int SEEDS = Integer.getInteger("verify6.seeds", 8);
    private static final long FIRST_SEED = Long.getLong("verify6.seed", 0xFC6L);
    private static final int[] GIDS = {0, 1, 2};
    private static final String PREFIX = "/w/";

    @Test
    void aFullChainVerifyWatchConvergesUnderHonestFaultsAndNeverEnds() throws Exception {
        KeyPair key = FcvHarness.ed25519();
        int restarts = 0;
        int bases = 0;
        int gaps = 0;
        for (int i = 0; i < SEEDS; i++) {
            long seed = FIRST_SEED + i;
            Run run = new Run(seed, key, i % 2 == 0);
            try {
                run.play();
            } catch (AssertionError | Exception e) {
                throw new AssertionError("seed " + seed + (run.withInitial ? " (initial state)" : " (from-now)")
                        + ": " + e.getMessage() + "\ntrace: " + run.trace(), e);
            }
            restarts += run.clientRestarts;
            bases += run.basesSeen;
            gaps += run.gaps;
        }
        assertTrue(restarts > 0 && bases > 0 && gaps > 0, "restarts=" + restarts + " bases=" + bases + " gaps=" + gaps);
    }

    static String key(int gid, int i, boolean inTarget) {
        return (inTarget ? PREFIX : "/x/") + "g" + gid + "/k" + i;
    }

    static final class Shard {
        final int gid;
        final List<Map<String, String>> commits = new ArrayList<>();
        final Map<Long, CommitNotification> signed = new HashMap<>();
        long evicted = -1;

        Shard(int gid) {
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
        final Map<Integer, Map<String, String>> state = new HashMap<>();
        final Map<Integer, Long> pos = new HashMap<>();
        boolean redeliveryAllowed;

        App copy() {
            App a = new App();
            state.forEach((g, m) -> a.state.put(g, new TreeMap<>(m)));
            a.pos.putAll(pos);
            return a;
        }
    }

    /** A durable epoch store whose whole content can be captured at a persistence point. */
    static final class MapEpochStore implements EpochStore {
        final Map<String, Long> m = new HashMap<>();

        MapEpochStore copy() {
            MapEpochStore c = new MapEpochStore();
            c.m.putAll(m);
            return c;
        }

        @Override
        public long load() {
            return load(0);
        }

        @Override
        public void save(long epoch) {
            save(0, epoch);
        }

        @Override
        public long load(int gid) {
            return m.getOrDefault("client/" + gid, 0L);
        }

        @Override
        public void save(int gid, long epoch) {
            m.put("client/" + gid, epoch);
        }

        @Override
        public long load(String watchKey, int gid) {
            return m.getOrDefault(watchKey + "/" + gid, 0L);
        }

        @Override
        public void save(String watchKey, int gid, long epoch) {
            m.put(watchKey + "/" + gid, epoch);
        }
    }

    final class Run {
        final long seed;
        final Random rng;
        final KeyPair key;
        final boolean withInitial;
        final FcvHistory signer;
        final Map<Integer, Shard> shards = new LinkedHashMap<>();
        final WatchTarget target;
        final Predicate<String> filter;
        final List<String> trace = new ArrayList<>();

        FcvHarness.ManualExecutor exec;
        FullChainWatch watch;
        App app = new App();
        Store store;
        MapEpochStore epochs = new MapEpochStore();
        Conn conn;
        long serverNow = 1_000_000L;
        int links;
        int clientRestarts;
        int basesSeen;
        int gaps;

        Run(long seed, KeyPair key, boolean withInitial) {
            this.seed = seed;
            this.rng = new Random(seed);
            this.key = key;
            this.withInitial = withInitial;
            this.signer = new FcvHistory(key);
            for (int g : GIDS) {
                shards.put(g, new Shard(g));
            }
            WatchTarget t = WatchTarget.prefix(PREFIX).with(WatchTarget.Flag.FULL_CHAIN_VERIFY);
            target = withInitial ? t.with(WatchTarget.Flag.WITH_INITIAL_SNAPSHOT) : t;
            filter = target::matches;
        }

        String trace() {
            return String.join(" | ", trace.subList(Math.max(0, trace.size() - 60), trace.size()));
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
            int steps = 150 + rng.nextInt(80);
            for (int step = 0; step < steps; step++) {
                int r = rng.nextInt(100);
                if (r < 22) {
                    commit();
                } else if (r < 68) {
                    sendNext();
                } else if (r < 75) {
                    progress();
                } else if (r < 80) {
                    reset("reset");
                } else if (r < 82) {
                    gap();
                } else if (r < 85) {
                    evictSome();
                } else if (r < 87) {
                    serverRestart();
                } else if (r < 90) {
                    clientRestart();
                }
                settle();
            }
            quiesce();
        }

        void commit() {
            int g = GIDS[rng.nextInt(GIDS.length)];
            if (g == 2 && seed % 3 == 0) {
                g = 0; // shard 2 stays empty in a third of the seeds
            }
            Shard sh = shards.get(g);
            long s = sh.latest() + 1;
            Map<String, String> muts = new LinkedHashMap<>();
            int n = 1 + rng.nextInt(3);
            for (int i = 0; i < n; i++) {
                muts.put(key(g, rng.nextInt(3), rng.nextInt(10) < 7),
                        rng.nextInt(10) < 3 ? null : "g" + g + "s" + s + "v" + rng.nextInt(1000));
            }
            sh.commits.add(muts);
            List<ConfigMutation> ms = new ArrayList<>();
            muts.forEach((k, v) -> ms.add(v == null ? new ConfigMutation.Delete(k)
                    : new ConfigMutation.Put(k, v.getBytes(StandardCharsets.UTF_8))));
            ConfigDelta unbound = new ConfigDelta(s - 1, s, ms, null, s, new byte[0]);
            byte[] sig = FcvHistory.sign(key, ChainAttestation.shardBoundPayload(g,
                    WatchCursor.INITIAL_TOPOLOGY_EPOCH, 100L + s, unbound));
            sh.signed.put(s, new CommitNotification(s, 100L + s, ChainAttestation.shardBound(g, unbound, sig)));
            note("commit g" + g + "@" + s + muts.keySet());
        }

        void evictSome() {
            Shard sh = shards.get(GIDS[rng.nextInt(GIDS.length)]);
            if (sh.latest() > 0) {
                sh.evicted = Math.max(sh.evicted, rng.nextLong(sh.latest()) + 1);
                note("evict g" + sh.gid + "<=" + sh.evicted);
            }
        }

        void serverRestart() {
            for (Shard sh : shards.values()) {
                sh.evicted = Math.max(sh.evicted, sh.latest());
            }
            note("server-restart");
            reset("server restart");
        }

        // ---- the connection and the session around it -----------------------------------------------------

        final class Conn {
            final FcvHarness.FakeLink link;
            final long watchId;
            final Map<Integer, Long> pos = new HashMap<>();
            final Map<Integer, ArrayDeque<EdgeFrame>> snapshot = new HashMap<>();
            final Map<Integer, Long> snapshotSeq = new HashMap<>();
            boolean open;

            Conn(FcvHarness.FakeLink link, long watchId) {
                this.link = link;
                this.watchId = watchId;
            }

            boolean alive() {
                return link.failure == null && !link.closed.isDone();
            }
        }

        void post(FullChainWatch.Event e) {
            watch.post(e);
            exec.runAll();
        }

        void connect() throws Exception {
            FcvHarness.FakeLink link = new FcvHarness.FakeLink("c" + (++links));
            post(new FullChainWatch.ReaderStarting(link));
            post(new FullChainWatch.ConnectionUp(link));
            EdgeFrame.WatchCreate create = link.lastCreate();
            assertTrue(create != null, "no WATCH_CREATE on a fresh authenticated connection, phase " + watch.phase());
            conn = new Conn(link, create.watchId());
            note("create " + create.cursor().components() + (create.withInitialSnapshot() ? " +snap" : ""));
            if (rng.nextInt(25) == 0) {
                cancelGap("at create");
                return;
            }
            List<EdgeFrame.ShardMode> modes = new ArrayList<>();
            for (int g : GIDS) {
                Shard sh = shards.get(g);
                long requested = create.cursor().components().stream().filter(c -> c.gid() == g)
                        .mapToLong(WatchCursor.Component::s).findFirst().orElse(0L);
                long c = create.withInitialSnapshot() ? 0L : requested == 0L ? sh.latest() : requested;
                EdgeFrame.Mode mode;
                if (sh.latest() == 0) {
                    mode = EdgeFrame.Mode.TAIL;
                    conn.pos.put(g, 0L);
                } else if ((sh.evicted >= 0 && c < sh.evicted) || c == 0) {
                    mode = EdgeFrame.Mode.SNAPSHOT_FIRST;
                    queueBase(g);
                } else {
                    mode = EdgeFrame.Mode.TAIL;
                    conn.pos.put(g, c);
                }
                modes.add(new EdgeFrame.ShardMode(g, sh.latest(), mode));
            }
            deliver(new EdgeFrame.WatchCreated(conn.watchId, modes));
            deliver(signer.coverage(conn.watchId, GIDS));
            conn.open = true;
        }

        void queueBase(int g) {
            Shard sh = shards.get(g);
            long s = sh.latest();
            HamtMap<String, VersionedValue> data = HamtMap.empty();
            for (Map.Entry<String, String> e : sh.stateAt(s, k -> true).entrySet()) {
                data = data.put(e.getKey(), new VersionedValue(e.getValue().getBytes(StandardCharsets.UTF_8), s, 0L));
            }
            conn.snapshot.put(g, new ArrayDeque<>(signer.attestedBase(conn.watchId, g, s, s, data, 64)));
            conn.snapshotSeq.put(g, s);
            conn.pos.remove(g);
        }

        void sendNext() throws Exception {
            if (conn == null || !conn.alive() || !conn.open) {
                return;
            }
            List<Integer> ready = new ArrayList<>();
            for (int g : GIDS) {
                if (conn.snapshot.containsKey(g) || conn.pos.getOrDefault(g, Long.MAX_VALUE)
                        < shards.get(g).latest()) {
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
                    conn.pos.put(g, conn.snapshotSeq.remove(g));
                }
                deliver(f);
                return;
            }
            Shard sh = shards.get(g);
            long p = conn.pos.get(g);
            if (sh.evicted >= 0 && p < sh.evicted) {
                if (rng.nextInt(4) == 0) {
                    cancelGap("fell behind g" + g);
                } else {
                    note("inline catch-up g" + g + "@" + sh.latest());
                    queueBase(g);
                    sendNextOf(g);
                }
                return;
            }
            List<CommitNotification> batch = new ArrayList<>();
            int max = 1 + rng.nextInt(2);
            while (batch.size() < max && conn.pos.get(g) < sh.latest()) {
                long s = conn.pos.get(g) + 1;
                conn.pos.put(g, s);
                batch.add(sh.signed.get(s));
            }
            deliver(new EdgeFrame.Notify(batch));
        }

        void progress() {
            if (conn == null || !conn.alive() || !conn.open) {
                return;
            }
            for (int g : GIDS) {
                Long p = conn.pos.get(g);
                if (p != null) { // a shard mid catch-up is skipped until its snapshot is fully sent (W8-4c)
                    deliver(signer.progress(conn.watchId, g, p, ++serverNow));
                }
            }
        }

        void deliver(EdgeFrame f) {
            note("> " + describe(f));
            post(new FullChainWatch.Frame(conn.link, f));
        }

        void reset(String why) {
            if (conn != null && conn.alive()) {
                note("reset (" + why + ")");
                conn.link.fail(new UnavailableException("edge connection closed by server (" + why + ")"));
            }
        }

        void gap() {
            if (conn != null && conn.alive() && conn.open) {
                cancelGap("mid-stream");
            }
        }

        void cancelGap(String why) {
            gaps++;
            note("GAP_UNRECOVERABLE " + why);
            post(new FullChainWatch.PerWatchEnded(conn.link,
                    new GapUnrecoverableException("gap", ErrorCode.GAP_UNRECOVERABLE, "gap")));
        }

        /** The session around the watch: a connection that failed goes down, backs off and is replaced. */
        void settle() throws Exception {
            assertTrue(!watch.isEnded(), "the watch ended under honest faults: phase " + watch.phase()
                    + ", last failure " + (conn == null ? null : conn.link.failure));
            if (conn == null) {
                connect();
                return;
            }
            if (!conn.alive()) {
                ConfigdException why = conn.link.failure;
                if (why == null) {
                    why = new UnavailableException("closed");
                }
                assertTrue(!(why instanceof ChainVerificationException), "a verification failure under honest "
                        + "faults: " + why);
                post(new FullChainWatch.ConnectionDown(conn.link, why));
                post(new FullChainWatch.BackoffStarted());
                post(new FullChainWatch.BackoffExpired());
                assertTrue(!watch.isEnded(), "the watch ended after " + why);
                connect();
            }
        }

        // ---- the client process ---------------------------------------------------------------------------

        void startClient() throws Exception {
            exec = new FcvHarness.ManualExecutor();
            long[] ids = {seed * 1000};
            watch = new FullChainWatch(target, SignedChainVerifier.verifying(key.getPublic(), epochs),
                    HostileServerLimits.defaults(), store, "w", Optional.empty(), exec, () -> ++ids[0]);
            App current = app;
            watch.subscribe(new Flow.Subscriber<>() {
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
                    throw new AssertionError("the watch failed under honest faults: " + t, t);
                }

                @Override
                public void onComplete() {
                }
            });
            post(new FullChainWatch.Arm(60_000L, () -> 1_000_000L));
            conn = null;
            connect();
        }

        void clientRestart() throws Exception {
            // saves.get(0) is the process's own starting point (what it was restored from), never a real save. A
            // save's epochsBefore is the epoch store as that write found it (its own epochs not yet written), which
            // is also what is durable just before it.
            List<Store.Save> saves = store.saves;
            int k = saves.size() - 1 - rng.nextInt(Math.min(saves.size(), 3));
            boolean beforeSave = k >= 1 && rng.nextBoolean();
            Store.Save save = saves.get(k);
            WatchCursor durable = saves.get(beforeSave ? k - 1 : k).cursor;
            if (durable == null && !withInitial) {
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
                conn.link.closed.complete(null);
            }
            app = save.app.copy();
            app.redeliveryAllowed = true;
            epochs = save.epochsBefore.copy();
            store = new Store(restored, durable);
            startClient();
        }

        // ---- the application ------------------------------------------------------------------------------

        void apply(App a, WatchEvent e) {
            int g = e.gid();
            Shard sh = shards.get(g);
            Long pos = a.pos.get(g);
            if (e.isBase()) {
                basesSeen++;
                Map<String, String> got = new TreeMap<>();
                for (ConfigChange c : e.changes()) {
                    got.put(c.key(), new String(c.value(), StandardCharsets.UTF_8));
                }
                assertEquals(sh.stateAt(e.s(), filter), got, "BASE of g" + g + " at " + e.s());
                if (pos != null && e.s() < pos) {
                    throw new AssertionError("BASE of g" + g + " at " + e.s() + " rolls the application back from "
                            + pos);
                }
                a.state.put(g, got);
                a.pos.put(g, e.s());
                note("app BASE g" + g + "@" + e.s());
                return;
            }
            if (pos != null && e.s() <= pos) {
                if (!a.redeliveryAllowed) {
                    throw new AssertionError("CHANGES of g" + g + " at " + e.s() + " redelivered at or below " + pos
                            + " on a live watch");
                }
                return;
            }
            long from = pos == null ? 0L : pos;
            for (long s = from + 1; s < e.s(); s++) {
                if (!sh.matching(s, filter).isEmpty()) {
                    throw new AssertionError("CHANGES of g" + g + " at " + e.s() + " but the application holds g" + g
                            + " only through " + from + ": matching commit " + s + " was never delivered");
                }
            }
            Map<String, String> got = new LinkedHashMap<>();
            for (ConfigChange c : e.changes()) {
                got.put(c.key(), c.isDelete() ? null : new String(c.value(), StandardCharsets.UTF_8));
            }
            assertEquals(sh.matching(e.s(), filter), got, "CHANGES of g" + g + " at " + e.s());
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

        void checkSave(WatchCursor saved) {
            for (WatchCursor.Component c : saved.components()) {
                Shard sh = shards.get(c.gid());
                long have = app.pos.getOrDefault(c.gid(), 0L);
                for (long s = have + 1; s <= c.s() && s <= sh.latest(); s++) {
                    if (!sh.matching(s, filter).isEmpty()) {
                        throw new AssertionError("cursor saved at g" + c.gid() + "=" + c.s() + " while the "
                                + "application holds g" + c.gid() + " only through " + have + " (W6-1)");
                    }
                }
            }
        }

        void quiesce() throws Exception {
            note("quiesce");
            for (int i = 0; i < 10_000; i++) {
                settle();
                Integer next = null;
                for (int g : GIDS) {
                    if (conn.snapshot.containsKey(g) || conn.pos.getOrDefault(g, Long.MAX_VALUE)
                            < shards.get(g).latest()) {
                        next = g;
                        break;
                    }
                }
                if (next == null && conn.alive() && conn.open) {
                    break;
                }
                if (next != null) {
                    sendNextOf(next);
                }
            }
            progress();
            settle();
            for (int g : GIDS) {
                Shard sh = shards.get(g);
                assertEquals(sh.stateAt(sh.latest(), filter), app.state.getOrDefault(g, Map.of()),
                        "g" + g + ": the application does not hold the server's state at " + sh.latest());
                long reported = watch.cursorVector().components().stream().filter(c -> c.gid() == g)
                        .mapToLong(WatchCursor.Component::s).findFirst().orElse(-1L);
                assertEquals(sh.latest(), reported, "g" + g + ": Watch.cursor() after quiescence");
            }
        }

        final class Store implements CursorStore {
            record Save(WatchCursor cursor, MapEpochStore epochsBefore, App app) {
            }

            final InMemoryCursorStore delegate;
            final List<Save> saves = new ArrayList<>();

            /** {@code start}: the cursor this process starts from (null: none), recorded as baseline save 0. */
            Store(InMemoryCursorStore delegate, WatchCursor start) {
                this.delegate = delegate;
                saves.add(new Save(start, epochs.copy(), app.copy()));
            }

            @Override
            public void save(String k, WatchCursor cursor) {
                checkSave(cursor);
                delegate.save(k, cursor);
                saves.add(new Save(cursor, epochs.copy(), app.copy()));
            }

            @Override
            public Optional<WatchCursor> load(String k) {
                return delegate.load(k);
            }
        }
    }

    static String describe(EdgeFrame f) {
        return switch (f) {
            case EdgeFrame.Notify n -> "NOTIFY " + n.notifications().stream()
                    .map(x -> "g" + ChainAttestation.shardHintGid(x.delta().nonce()) + "@" + x.seq()).toList();
            case EdgeFrame.WatchCreated c -> "CREATED " + c.shards();
            case EdgeFrame.WatchSnapshotBegin b -> "SNAP_BEGIN g" + b.gid() + "@" + b.snapshotSeq();
            case EdgeFrame.WatchSnapshotChunk c when c.index() == ChainAttestation.PROGRESS_CHUNK_INDEX ->
                    "PROGRESS g" + c.gid() + " " + ChainAttestation.SignedProgress.decodeValue(c.bytes()).latestSeq();
            case EdgeFrame.WatchSnapshotChunk c when c.index() == ChainAttestation.COVERAGE_CHUNK_INDEX -> "COVERAGE";
            case EdgeFrame.WatchSnapshotChunk c -> "SNAP_CHUNK g" + c.gid() + "#" + c.index();
            case EdgeFrame.WatchSnapshotEnd e -> "SNAP_END g" + e.gid() + "@" + e.snapshotSeq();
            default -> f.getClass().getSimpleName();
        };
    }
}
