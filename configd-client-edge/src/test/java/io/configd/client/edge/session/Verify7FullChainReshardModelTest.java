package io.configd.client.edge.session;

import io.configd.client.ChainVerificationException;
import io.configd.client.ConfigdException;
import io.configd.client.CursorStore;
import io.configd.client.GapUnrecoverableException;
import io.configd.client.HostileServerLimits;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.StaleTopologyException;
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
 * Verification round 7, {@code full_chain_verify} across a reshard (RFC 02 W3-5, W3-4a, W5-9, W5-10a, W6-1, W8-4a
 * rules 5-10, W8-4b base floors, W8-4c, W8-4d "Topology changes"; RFC 07 E3-3): the round-6 model of a
 * {@link FullChainWatch} against an honest, key-holder-signed multi-shard history, extended with the combinations the
 * round-6 fixes could interact badly on:
 * <ul>
 *   <li>a <b>reshard</b> mid-run from topology epoch 1 (shards {0,1,2}) to epoch 2 (shards {0,1}; the keys of old
 *       shard 2 move to new shard 0), after which every positioned create at epoch 1 is refused
 *       {@code STALE_TOPOLOGY} naming 2 and the old epoch's floors must never be applied to the new shards;</li>
 *   <li>a <b>lagging serving node</b> on some connections (it holds a stale prefix of each shard's history, and
 *       after the reshard may still be at epoch 1, refusing epoch-2 cursors with an unsigned hint naming 1) whose
 *       genuine but older bases must never roll the application back;</li>
 *   <li>an unsigned, <b>forged</b> {@code STALE_TOPOLOGY} naming an epoch no node serves, and forged
 *       {@code GAP_UNRECOVERABLE}s (both a relay can send), forcing re-bootstraps while floors are pending;</li>
 *   <li><b>client process restarts</b> at any persistence point, including between the reshard's empty bases and the
 *       new epoch's first position, with the cursor and epoch stores exactly as they were there.</li>
 * </ul>
 * The new shards carry their signing epochs forward above the old ones (a reshard that restarted them lower would be
 * refused by the kept high-waters, which the RFC mandates; that is a separate, spec-level question).
 *
 * <p>The application keys its state by key and remembers each key's {@code gid} from the latest event that delivered
 * it, applying a base to the keys it holds under that {@code gid}, exactly as W5-10a describes. It checks every event
 * against the genuine history of the epoch it was served at, that nothing is skipped or rolled back, that a saved
 * position names only delivered commits (W6-1) and is never of epoch 2 while it still holds a key of a shard epoch 2
 * dropped, and at the end that it holds exactly the store's state and the watch reports epoch 2's positions.
 */
@Timeout(300)
class Verify7FullChainReshardModelTest {

    private static final int SEEDS = Integer.getInteger("verify7.seeds", 16);
    private static final long FIRST_SEED = Long.getLong("verify7.seed", 0xFC7L);
    private static final String PREFIX = "/w/";
    private static final long E1 = 1L;
    private static final long E2 = 2L;
    private static final long BOGUS = 9L;

    @Test
    void aFullChainVerifyWatchFollowsAReshardUnderLaggingNodesForgedHintsAndRestartsAndNeverEnds() throws Exception {
        KeyPair key = FcvHarness.ed25519();
        int reshards = 0;
        int laggingRefusals = 0;
        int restarts = 0;
        int droppedBases = 0;
        for (int i = 0; i < SEEDS; i++) {
            long seed = FIRST_SEED + i;
            Run run = new Run(seed, key, i % 2 == 0);
            try {
                run.play();
            } catch (AssertionError | Exception e) {
                throw new AssertionError("seed " + seed + (run.withInitial ? " (initial state)" : " (from-now)")
                        + ": " + e.getMessage() + "\ntrace: " + run.trace(), e);
            }
            reshards += run.resharded ? 1 : 0;
            laggingRefusals += run.laggingConnections;
            restarts += run.clientRestarts;
            droppedBases += run.droppedBases;
        }
        assertTrue(reshards > 0 && laggingRefusals > 0 && restarts > 0 && droppedBases > 0,
                "reshards=" + reshards + " lagging=" + laggingRefusals + " restarts=" + restarts
                        + " droppedBases=" + droppedBases);
    }

    static int[] gidsOf(long epoch) {
        return epoch == E1 ? new int[]{0, 1, 2} : new int[]{0, 1};
    }

    /** Where a key lives in epoch 2: old shard 1's keys stay in 1, old shards 0 and 2 merge into 0. */
    static int e2Gid(String key) {
        return key.contains("/g1/") ? 1 : 0;
    }

    static final class Shard {
        final long epoch;
        final int gid;
        final List<Map<String, String>> commits = new ArrayList<>();
        final Map<Long, CommitNotification> signed = new HashMap<>();
        final Map<Long, Long> signingEpoch = new HashMap<>();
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

    /** What the application holds: values by key, each key's gid, and per (epoch, gid) the position it holds. */
    static final class App {
        final Map<String, String> state = new TreeMap<>();
        final Map<String, Integer> gidOf = new HashMap<>();
        final Map<String, Long> pos = new HashMap<>(); // "epoch/gid" -> position
        boolean redeliveryAllowed;

        App copy() {
            App a = new App();
            a.state.putAll(state);
            a.gidOf.putAll(gidOf);
            a.pos.putAll(pos);
            return a;
        }
    }

    final class Run {
        final long seed;
        final Random rng;
        final KeyPair key;
        final boolean withInitial;
        final Map<Long, FcvHistory> signers = new HashMap<>();
        final Map<String, Shard> shards = new LinkedHashMap<>(); // "epoch/gid"
        final WatchTarget target;
        final Predicate<String> filter;
        final List<String> trace = new ArrayList<>();

        long epochNow = E1;
        boolean resharded;
        FcvHarness.ManualExecutor exec;
        FullChainWatch watch;
        App app = new App();
        Store store;
        Verify6FullChainModelTest.MapEpochStore epochs = new Verify6FullChainModelTest.MapEpochStore();
        Conn conn;
        long serverNow = 1_000_000L;
        int links;
        int clientRestarts;
        int laggingConnections;
        int droppedBases;
        /** The epoch whose connection is being served right now: events emitted while it is posted belong to it. */
        long servingEpoch = E1;

        Run(long seed, KeyPair key, boolean withInitial) {
            this.seed = seed;
            this.rng = new Random(seed);
            this.key = key;
            this.withInitial = withInitial;
            signers.put(E1, new FcvHistory(key, E1));
            signers.put(E2, new FcvHistory(key, E2));
            for (int g : gidsOf(E1)) {
                shards.put(E1 + "/" + g, new Shard(E1, g));
            }
            WatchTarget t = WatchTarget.prefix(PREFIX).with(WatchTarget.Flag.FULL_CHAIN_VERIFY);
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
                } else if (r < 71) {
                    progress();
                } else if (r < 75) {
                    reset("reset");
                } else if (r < 77) {
                    forgedGap();
                } else if (r < 79) {
                    forgedStale();
                } else if (r < 82) {
                    evictSome();
                } else if (r < 87) {
                    clientRestart();
                }
                settle();
            }
            quiesce();
        }

        // ---- the genuine history ----------------------------------------------------------------------------

        void commit() {
            int[] gids = gidsOf(epochNow);
            int g = gids[rng.nextInt(gids.length)];
            Map<String, String> muts = new LinkedHashMap<>();
            int n = 1 + rng.nextInt(3);
            for (int i = 0; i < n; i++) {
                int named = epochNow == E1 ? g : (g == 1 ? 1 : (rng.nextBoolean() ? 0 : 2));
                String k = (rng.nextInt(10) < 7 ? PREFIX : "/x/") + "g" + named + "/k" + rng.nextInt(3);
                muts.put(k, rng.nextInt(10) < 3 ? null : "e" + epochNow + "g" + g + "v" + rng.nextInt(1000));
            }
            append(shard(epochNow, g), muts);
        }

        void append(Shard sh, Map<String, String> muts) {
            long s = sh.latest() + 1;
            sh.commits.add(muts);
            List<ConfigMutation> ms = new ArrayList<>();
            muts.forEach((k, v) -> ms.add(v == null ? new ConfigMutation.Delete(k)
                    : new ConfigMutation.Put(k, v.getBytes(StandardCharsets.UTF_8))));
            // Epoch 2's groups carry their signing epochs forward above epoch 1's (see the class comment).
            long signing = (sh.epoch == E2 ? 10_000L : 0L) + s;
            ConfigDelta unbound = new ConfigDelta(s - 1, s, ms, null, signing, new byte[0]);
            byte[] sig = FcvHistory.sign(key, ChainAttestation.shardBoundPayload(sh.gid, sh.epoch, 100L + s, unbound));
            sh.signed.put(s, new CommitNotification(s, 100L + s, ChainAttestation.shardBound(sh.gid, unbound, sig)));
            sh.signingEpoch.put(s, signing);
            note("commit e" + sh.epoch + "g" + sh.gid + "@" + s + muts.keySet());
        }

        /** The topology moves to epoch 2: each new shard starts with the whole state of the keys mapped to it. */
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
                    append(sh, init);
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

        // ---- one connection to a serving node ---------------------------------------------------------------

        final class Conn {
            final FcvHarness.FakeLink link;
            final long watchId;
            final long epoch;
            /** A lagging node: per gid the last commit it holds (null: a caught-up node). */
            final Map<Integer, Long> limit;
            final Map<Integer, Long> pos = new HashMap<>();
            final Map<Integer, ArrayDeque<EdgeFrame>> snapshot = new HashMap<>();
            final Map<Integer, Long> snapshotSeq = new HashMap<>();
            boolean open;

            Conn(FcvHarness.FakeLink link, long watchId, long epoch, Map<Integer, Long> limit) {
                this.link = link;
                this.watchId = watchId;
                this.epoch = epoch;
                this.limit = limit;
            }

            boolean alive() {
                return link.failure == null && !link.closed.isDone();
            }

            long latest(int g) {
                long l = shard(epoch, g).latest();
                return limit == null ? l : Math.min(l, limit.get(g));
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
            long asked = create.cursor().topologyEpoch();
            // Which node answers: a caught-up one at the current epoch, or (one time in five) a lagging one, which
            // after the reshard may still be at epoch 1.
            boolean lagging = rng.nextInt(5) == 0;
            long nodeEpoch = lagging && resharded && rng.nextBoolean() ? E1 : epochNow;
            Map<Integer, Long> limit = null;
            if (lagging) {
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
                    + " -> node e" + nodeEpoch + (lagging ? " lagging " + limit : ""));
            if (asked != nodeEpoch) {
                // FanOutConnectionDriver: any cursor of another epoch, from-now included, is refused STALE_TOPOLOGY
                // naming the node's epoch (W5-9).
                post(new FullChainWatch.PerWatchEnded(link, new StaleTopologyException("stale",
                        ErrorCode.STALE_TOPOLOGY, "stale", nodeEpoch)));
                return;
            }
            if (rng.nextInt(25) == 0) {
                cancelGap("at create");
                return;
            }
            List<EdgeFrame.ShardMode> modes = new ArrayList<>();
            int[] gids = gidsOf(nodeEpoch);
            for (int g : gids) {
                Shard sh = shard(nodeEpoch, g);
                long latest = conn.latest(g);
                long requested = create.cursor().components().stream().filter(c -> c.gid() == g)
                        .mapToLong(WatchCursor.Component::s).findFirst().orElse(0L);
                long c = create.withInitialSnapshot() ? 0L : requested == 0L ? latest : requested;
                EdgeFrame.Mode mode;
                if (latest == 0) {
                    mode = EdgeFrame.Mode.TAIL;
                    conn.pos.put(g, 0L);
                } else if ((sh.evicted >= 0 && c < sh.evicted) || c == 0) {
                    mode = EdgeFrame.Mode.SNAPSHOT_FIRST;
                    queueBase(g);
                } else {
                    mode = EdgeFrame.Mode.TAIL;
                    conn.pos.put(g, Math.min(c, Math.max(c, latest)));
                }
                modes.add(new EdgeFrame.ShardMode(g, latest, mode));
            }
            deliver(new EdgeFrame.WatchCreated(conn.watchId, modes));
            deliver(signers.get(nodeEpoch).coverage(conn.watchId, gids));
            conn.open = true;
        }

        void queueBase(int g) {
            Shard sh = shard(conn.epoch, g);
            long s = conn.latest(g);
            HamtMap<String, VersionedValue> data = HamtMap.empty();
            for (Map.Entry<String, String> e : sh.stateAt(s, k -> true).entrySet()) {
                data = data.put(e.getKey(), new VersionedValue(e.getValue().getBytes(StandardCharsets.UTF_8), s, 0L));
            }
            long signing = s == 0 ? 0L : sh.signingEpoch.get(s);
            conn.snapshot.put(g, new ArrayDeque<>(signers.get(conn.epoch).attestedBase(conn.watchId, g, s, signing,
                    data, 64)));
            conn.snapshotSeq.put(g, s);
            conn.pos.remove(g);
        }

        void sendNext() throws Exception {
            if (conn == null || !conn.alive() || !conn.open) {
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
                    conn.pos.put(g, conn.snapshotSeq.remove(g));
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
                    queueBase(g);
                    sendNextOf(g);
                }
                return;
            }
            List<CommitNotification> batch = new ArrayList<>();
            int max = 1 + rng.nextInt(2);
            while (batch.size() < max && conn.pos.get(g) < conn.latest(g)) {
                long s = conn.pos.get(g) + 1;
                conn.pos.put(g, s);
                batch.add(sh.signed.get(s));
            }
            if (!batch.isEmpty()) {
                deliver(new EdgeFrame.Notify(batch));
            }
        }

        void progress() {
            if (conn == null || !conn.alive() || !conn.open) {
                return;
            }
            for (int g : gidsOf(conn.epoch)) {
                Long p = conn.pos.get(g);
                if (p != null) {
                    deliver(signers.get(conn.epoch).progress(conn.watchId, g, p, ++serverNow));
                }
            }
        }

        void deliver(EdgeFrame f) {
            note("> " + Verify6FullChainModelTest.describe(f));
            servingEpoch = conn.epoch;
            post(new FullChainWatch.Frame(conn.link, f));
        }

        void reset(String why) {
            if (conn != null && conn.alive()) {
                note("reset (" + why + ")");
                conn.link.fail(new UnavailableException("edge connection closed by server (" + why + ")"));
            }
        }

        /** An unsigned WATCH_CANCELED(GAP_UNRECOVERABLE): an honest one, or a relay's forgery. */
        void forgedGap() {
            if (conn != null && conn.alive() && conn.open) {
                cancelGap("mid-stream (honest or forged)");
            }
        }

        /** An unsigned WATCH_CANCELED(STALE_TOPOLOGY) naming an epoch no node serves: only a relay sends it. */
        void forgedStale() {
            if (conn != null && conn.alive() && conn.open) {
                note("forged STALE_TOPOLOGY naming " + BOGUS);
                post(new FullChainWatch.PerWatchEnded(conn.link, new StaleTopologyException("stale",
                        ErrorCode.STALE_TOPOLOGY, "stale", BOGUS)));
            }
        }

        void cancelGap(String why) {
            note("GAP_UNRECOVERABLE " + why);
            post(new FullChainWatch.PerWatchEnded(conn.link,
                    new GapUnrecoverableException("gap", ErrorCode.GAP_UNRECOVERABLE, "gap")));
        }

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
            long[] ids = {seed * 1000 + clientRestarts * 100_000L};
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
            List<Store.Save> saves = store.saves;
            int k = saves.size() - 1 - rng.nextInt(Math.min(saves.size(), 3));
            boolean beforeSave = k >= 1 && rng.nextBoolean();
            Store.Save save = saves.get(k);
            WatchCursor durable = saves.get(beforeSave ? k - 1 : k).cursor;
            if (durable == null && !withInitial) {
                return; // a brand-new from-now watch owes nothing from before it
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
            long ep = servingEpoch;
            Shard sh = shard(ep, g);
            if (e.isBase() && sh == null) {
                // A shard of the old epoch that the new one dropped: its empty base (W5-10a, W8-4d).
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
                    throw new AssertionError("BASE of e" + ep + "g" + g + " at " + e.s()
                            + " rolls the application back from " + pos);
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
                                + "application holds it only through " + have + " (W6-1)");
                    }
                }
            }
            if (ep == E2) {
                for (Map.Entry<String, Integer> en : app.gidOf.entrySet()) {
                    if (en.getValue() == 2) {
                        throw new AssertionError("a position of epoch 2 saved while the application still holds "
                                + en.getKey() + " under shard 2, which epoch 2 dropped: a restart now never removes it"
                                + " (W8-4d: the dropped shards' empty bases come before any position of the new epoch)");
                    }
                }
            }
        }

        void quiesce() throws Exception {
            note("quiesce");
            for (int i = 0; i < 20_000; i++) {
                settle();
                if (conn.limit != null || conn.epoch != epochNow) {
                    reset("drain a lagging node");
                    continue;
                }
                Integer next = null;
                for (int g : gidsOf(conn.epoch)) {
                    if (conn.snapshot.containsKey(g) || conn.pos.getOrDefault(g, Long.MAX_VALUE) < conn.latest(g)) {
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
            Map<String, String> truth = new TreeMap<>();
            for (int g : gidsOf(epochNow)) {
                Shard sh = shard(epochNow, g);
                truth.putAll(sh.stateAt(sh.latest(), filter));
            }
            assertEquals(truth, app.state, "the application does not hold the store's state at epoch " + epochNow);
            WatchCursor reported = watch.cursorVector();
            assertEquals(epochNow, reported.topologyEpoch(), "Watch.cursor()'s topology epoch after quiescence");
            for (int g : gidsOf(epochNow)) {
                long r = reported.components().stream().filter(c -> c.gid() == g)
                        .mapToLong(WatchCursor.Component::s).findFirst().orElse(-1L);
                assertEquals(shard(epochNow, g).latest(), r, "e" + epochNow + "g" + g + ": Watch.cursor()");
            }
            assertEquals(gidsOf(epochNow).length, reported.components().size(),
                    "Watch.cursor() names exactly the current epoch's shards: " + reported);
        }

        final class Store implements CursorStore {
            record Save(WatchCursor cursor, Verify6FullChainModelTest.MapEpochStore epochsBefore, App app) {
            }

            final InMemoryCursorStore delegate;
            final List<Save> saves = new ArrayList<>();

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
}
