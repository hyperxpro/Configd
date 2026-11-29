package io.configd.client.edge;

import io.configd.client.AuthFailedException;
import io.configd.client.ConfigdException;
import io.configd.client.CredentialExpiredException;
import io.configd.client.CursorStore;
import io.configd.client.EpochStore;
import io.configd.client.GapUnrecoverableException;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.ProtocolViolationException;
import io.configd.client.QuarantinedException;
import io.configd.client.StaleTopologyException;
import io.configd.client.UnavailableException;
import io.configd.client.edge.session.SignedChainVerifier;
import io.configd.client.edge.session.SnapshotReassembler;
import io.configd.distribution.CommitNotification;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.ErrorCode;
import io.configd.distribution.wire.WatchCursor;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigMutation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.time.Duration;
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
 * Verification round 6, properties 1, 2 and 5 for the subscribe plane (RFC 06 F6-6b, F10-1c, F10-1f, F6-8a; RFC 07
 * E3-2): a seeded, model-based run of a {@link Subscription} against an honest server simulated from a genuine
 * history (deletes, keys moving between present and absent, commits outside the prefixes), under honest faults: a
 * reset at any frame boundary, a server restart (the replay ring is lost), {@code DEMOTED_TO_CATCHUP} with its
 * snapshot, an {@code ERROR_CLOSE(GAP_UNRECOVERABLE)}, and a client process restart at a persistence point (the
 * cursor and the epoch high-water as they were then; the view is gone).
 *
 * <p>The application keeps only what the stream tells it, as {@link Subscription} documents for state that outlives
 * the driver: a PUT sets a key at its version, a DELETE removes it, and a closing {@code BASE} at {@code s} drops
 * every key whose latest change is below {@code s}. It checks that every change names a key of the subscription
 * (prefix filtering across bases, deltas and the filtered session), that no matching commit is skipped, that no key
 * goes back to an older version, that a base leaves it holding exactly the server's state, and at the end that the
 * subscription is hydrated, alive, and holds the server's state.
 */
@Timeout(300)
class Verify6SubscriptionModelTest {

    private static final int SEEDS = Integer.getInteger("verify6.seeds", 8);
    private static final long FIRST_SEED = Long.getLong("verify6.seed", 0x5B5BL);
    private static final List<String> PREFIXES = List.of("/a/", "/b/");

    enum Profile { FULL_STORE, PREFIX, PREFIX_SERVER_FILTERED }

    @Test
    void anAppliedSubscriptionConvergesAndNeverLosesRegressesOrLeaksAnUpdate() throws Exception {
        KeyPair leader = StreamFixtures.ed25519();
        int restarts = 0;
        int bases = 0;
        for (int i = 0; i < SEEDS; i++) {
            long seed = FIRST_SEED + i;
            Run run = new Run(seed, Profile.values()[i % Profile.values().length], leader);
            try {
                run.play();
            } catch (AssertionError | Exception e) {
                throw new AssertionError("seed " + seed + " (" + run.profile + "): " + e.getMessage()
                        + "\ntrace: " + run.trace(), e);
            } finally {
                run.close();
            }
            restarts += run.clientRestarts;
            bases += run.basesSeen;
        }
        assertTrue(restarts > 0 && bases > 0, "restarts=" + restarts + " bases=" + bases);
    }

    /** The application's durable state: key to (value, version), and tombstones' versions. */
    static final class App {
        final Map<String, String> value = new TreeMap<>();
        final Map<String, Long> version = new HashMap<>();
        long pos;
        boolean redeliveryAllowed;

        App copy() {
            App a = new App();
            a.value.putAll(value);
            a.version.putAll(version);
            a.pos = pos;
            return a;
        }
    }

    final class Run implements AutoCloseable {
        final long seed;
        final Profile profile;
        final Random rng;
        final KeyPair leader;
        final Loopback loop;
        final List<Map<String, String>> commits = new ArrayList<>();
        final Map<Long, ConfigDelta> signed = new HashMap<>();
        final List<String> trace = new ArrayList<>();
        final Predicate<String> filter;
        long evicted = -1;

        App app = new App();
        Store store;
        LongEpochStore epochs = new LongEpochStore(0L);
        Subscription sub;
        Conn conn;
        int clientRestarts;
        int basesSeen;
        /** Changes at one version not yet known to be a delta or part of a base run. */
        final List<ConfigChange> pending = new ArrayList<>();

        Run(long seed, Profile profile, KeyPair leader) throws Exception {
            this.seed = seed;
            this.profile = profile;
            this.rng = new Random(seed);
            this.leader = leader;
            this.loop = new Loopback();
            this.filter = profile == Profile.FULL_STORE ? k -> true : k -> PREFIXES.stream().anyMatch(k::startsWith);
        }

        String trace() {
            return String.join(" | ", trace.subList(Math.max(0, trace.size() - 60), trace.size()));
        }

        void note(String s) {
            trace.add(s);
        }

        void play() throws Exception {
            if (rng.nextBoolean()) {
                for (int i = 0; i < 5; i++) {
                    commit();
                }
            }
            store = new Store(new InMemoryCursorStore(), null);
            startClient();
            int steps = 150 + rng.nextInt(80);
            for (int step = 0; step < steps; step++) {
                int r = rng.nextInt(100);
                if (r < 25) {
                    commit();
                } else if (r < 70) {
                    sendNext();
                } else if (r < 75) {
                    heartbeat();
                } else if (r < 80) {
                    reset("reset");
                } else if (r < 82) {
                    gapClose();
                } else if (r < 85) {
                    demote();
                } else if (r < 87) {
                    serverRestart();
                } else if (r < 91) {
                    clientRestart();
                }
                ensureConnected();
            }
            quiesce();
        }

        long latest() {
            return commits.size();
        }

        void commit() throws Exception {
            long s = latest() + 1;
            Map<String, String> muts = new LinkedHashMap<>();
            int n = 1 + rng.nextInt(3);
            for (int i = 0; i < n; i++) {
                String[] spaces = {"/a/", "/b/", "/x/"};
                String k = spaces[rng.nextInt(3)] + "k" + rng.nextInt(3);
                muts.put(k, rng.nextInt(10) < 3 ? null : "s" + s + "v" + rng.nextInt(1000));
            }
            commits.add(muts);
            List<ConfigMutation> ms = new ArrayList<>();
            muts.forEach((k, v) -> ms.add(v == null ? new ConfigMutation.Delete(k)
                    : new ConfigMutation.Put(k, v.getBytes(StandardCharsets.UTF_8))));
            signed.put(s, StreamFixtures.signed(leader, s - 1, s, s, ms));
            note("commit@" + s + muts.keySet());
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

        boolean matches(long s) {
            return commits.get((int) s - 1).keySet().stream().anyMatch(filter);
        }

        // ---- the connection ------------------------------------------------------------------------------

        final class Conn {
            final Loopback.Link link;
            final boolean serverFiltered;
            long pos = -1; // drained through; -1 while a snapshot is in flight
            ArrayDeque<EdgeFrame> snapshot;
            long snapshotSeq;
            boolean subscribed;

            Conn(Loopback.Link link, boolean serverFiltered) {
                this.link = link;
                this.serverFiltered = serverFiltered;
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
            Subscription s = sub;
            Loopback.Link link = loop.open(err -> {
                s.onTerminal(err);
                if (!retryable(err)) {
                    throw new AssertionError("the subscription failed terminally under honest faults: " + err, err);
                }
            });
            sub.onConnected(link.conn);
            EdgeFrame.Subscribe subscribe = link.next(EdgeFrame.Subscribe.class);
            boolean filtered = subscribe.acceptsFiltered();
            conn = new Conn(link, filtered);
            note("SUBSCRIBE resume=" + subscribe.resumeCursor());
            // FanOutSessionCore.decideMode, with an honest "holds no data" for a never-written store.
            long c = subscribe.resumeCursor();
            EdgeFrame.Mode mode;
            if (latest() == 0) {
                mode = EdgeFrame.Mode.TAIL;
                conn.pos = 0;
            } else if ((evicted >= 0 && c < evicted) || c == 0) {
                mode = EdgeFrame.Mode.SNAPSHOT_FIRST;
            } else {
                mode = EdgeFrame.Mode.TAIL;
                conn.pos = c;
            }
            deliver(new EdgeFrame.SubscribeOk(latest(), mode, filtered));
            if (mode == EdgeFrame.Mode.SNAPSHOT_FIRST) {
                queueSnapshot();
            }
            conn.subscribed = true;
        }

        void queueSnapshot() {
            long s = latest();
            Predicate<String> f = conn.serverFiltered ? filter : k -> true;
            conn.snapshot = new ArrayDeque<>(StreamFixtures.snapshotFrames(s, stateAt(s, f), 40));
            conn.snapshotSeq = s;
            conn.pos = -1;
        }

        void sendNext() throws Exception {
            if (!conn.alive() || !conn.subscribed) {
                return;
            }
            if (conn.snapshot != null) {
                EdgeFrame f = conn.snapshot.poll();
                if (conn.snapshot.isEmpty()) {
                    conn.snapshot = null;
                    conn.pos = conn.snapshotSeq;
                }
                deliver(f);
                return;
            }
            if (conn.pos >= latest()) {
                return;
            }
            if (evicted >= 0 && conn.pos < evicted) {
                demote(); // a session that fell behind the ring is demoted to catch-up (E3-2)
                return;
            }
            List<CommitNotification> batch = new ArrayList<>();
            int max = 1 + rng.nextInt(2);
            while (batch.size() < max && conn.pos < latest()) {
                long s = ++conn.pos;
                if (conn.serverFiltered && !matches(s)) {
                    continue; // the filtered session drops a whole out-of-prefix delta (F6-2a)
                }
                batch.add(new CommitNotification(s, 1_000L + s, signed.get(s)));
            }
            if (!batch.isEmpty()) {
                deliver(new EdgeFrame.Notify(batch));
            }
        }

        void heartbeat() {
            if (conn.alive() && conn.subscribed) {
                long latestSeq = conn.serverFiltered ? Math.max(conn.pos, 0) : latest();
                if (conn.serverFiltered && conn.pos < 0) {
                    return; // a filtered session mid catch-up has no drained position to advertise
                }
                note("> HEARTBEAT " + latestSeq);
                sub.onHeartbeat(new EdgeFrame.Heartbeat(latestSeq, 5_000L));
            }
        }

        void demote() {
            if (conn.alive() && conn.subscribed && conn.snapshot == null && latest() > 0) {
                note("> DEMOTED_TO_CATCHUP");
                sub.onCatchUp();
                queueSnapshot();
            }
        }

        void deliver(EdgeFrame f) {
            note("> " + f.getClass().getSimpleName() + (f instanceof EdgeFrame.Notify n
                    ? n.notifications().stream().map(x -> "@" + x.seq()).toList() : ""));
            sub.onFrame(f);
        }

        void reset(String why) {
            if (conn != null && conn.alive()) {
                note("reset (" + why + ")");
                conn.link.conn.fail(new UnavailableException("edge connection closed by server (" + why + ")"));
            }
        }

        void gapClose() {
            if (conn != null && conn.alive() && conn.subscribed) {
                note("ERROR_CLOSE(GAP_UNRECOVERABLE)");
                conn.link.conn.fail(new GapUnrecoverableException("gap", ErrorCode.GAP_UNRECOVERABLE, "gap"));
            }
        }

        void serverRestart() {
            evicted = Math.max(evicted, latest());
            note("server-restart");
            reset("server restart");
        }

        // ---- the client process ---------------------------------------------------------------------------

        void startClient() throws Exception {
            boolean fullStore = profile == Profile.FULL_STORE;
            List<String> prefixes = fullStore ? List.of() : PREFIXES;
            LocalConfigView view = fullStore ? new LocalConfigView()
                    : new LocalConfigView(k -> prefixes.stream().anyMatch(k::startsWith));
            SubscribeOptions options = SubscribeOptions.defaults()
                    .withAcceptFiltered(profile == Profile.PREFIX_SERVER_FILTERED);
            sub = Subscription.create(options, fullStore, prefixes,
                    SignedChainVerifier.verifying(leader.getPublic(), epochs),
                    new SnapshotReassembler(Loopback.LIMITS), view, store);
            App current = app;
            sub.subscribe(new Flow.Subscriber<>() {
                @Override
                public void onSubscribe(Flow.Subscription s) {
                    s.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(ConfigChange c) {
                    apply(current, c);
                }

                @Override
                public void onError(Throwable t) {
                    throw new AssertionError("the subscription stream failed under honest faults: " + t, t);
                }

                @Override
                public void onComplete() {
                }
            });
            connect();
        }

        void clientRestart() throws Exception {
            flushPending(app);
            List<Store.Save> saves = store.saves;
            // saves.get(0) is the process's own starting point (what it was restored from), never a real save.
            int k = saves.size() - 1 - rng.nextInt(Math.min(saves.size(), 3));
            InMemoryCursorStore restored = new InMemoryCursorStore();
            WatchCursor durable = saves.get(k).cursor;
            if (durable != null) {
                restored.save("sub:" + (profile == Profile.FULL_STORE ? "full" : String.join(",", PREFIXES)), durable);
            }
            note("client-restart at save " + k + " durable=" + durable);
            clientRestarts++;
            if (conn != null) {
                conn.link.conn.close();
            }
            conn = null;
            pending.clear();
            app = saves.get(k).app.copy();
            app.redeliveryAllowed = true;
            epochs = new LongEpochStore(saves.get(k).epoch);
            store = new Store(restored, durable);
            startClient();
        }

        // ---- the application's rule and its checks -------------------------------------------------------

        void apply(App a, ConfigChange c) {
            assertTrue(c.isBase() || filter.test(c.key()), "the stream carries " + c.key()
                    + ", which is outside the subscription's prefixes " + PREFIXES);
            if (c.isBase()) {
                long s = c.version();
                List<ConfigChange> run = new ArrayList<>();
                for (ConfigChange p : pending) {
                    if (p.version() == s) {
                        run.add(p);
                    }
                }
                List<ConfigChange> before = new ArrayList<>(pending);
                before.removeAll(run);
                pending.clear();
                pending.addAll(before);
                flushPending(a);
                if (s < a.pos && !a.redeliveryAllowed) {
                    throw new AssertionError("BASE at " + s + " rolls the application back from " + a.pos);
                }
                // The documented rule: every key whose latest change is below s is gone.
                a.value.keySet().removeIf(key -> a.version.getOrDefault(key, 0L) < s);
                a.pos = Math.max(a.pos, s);
                basesSeen++;
                assertEquals(stateAt(s, filter), a.value, "after the BASE at " + s
                        + " the application does not hold the server's state there (F6-6b)");
                note("app BASE@" + s);
                return;
            }
            Long had = a.version.get(c.key());
            if (had != null && c.version() < had) {
                throw new AssertionError(c + " is older than version " + had + " the application already applied");
            }
            if (!pending.isEmpty() && pending.get(0).version() != c.version()) {
                flushPending(a);
            }
            pending.add(c);
            if (c.isDelete()) {
                a.value.remove(c.key());
            } else {
                a.value.put(c.key(), new String(c.value(), StandardCharsets.UTF_8));
            }
            a.version.put(c.key(), c.version());
        }

        /** The changes held in {@link #pending} were one delta's: check it was the next matching commit, whole. */
        void flushPending(App a) {
            if (pending.isEmpty()) {
                return;
            }
            long v = pending.get(0).version();
            pending.clear();
            if (v <= a.pos) {
                if (!a.redeliveryAllowed) {
                    throw new AssertionError("a delta at " + v + " redelivered at or below " + a.pos);
                }
                return;
            }
            for (long s = a.pos + 1; s < v; s++) {
                if (matches(s)) {
                    throw new AssertionError("a delta at " + v + " follows " + a.pos + ": matching commit " + s
                            + " " + commits.get((int) s - 1) + " was never delivered (lost update)");
                }
            }
            a.pos = v;
        }

        void quiesce() throws Exception {
            note("quiesce");
            for (int i = 0; i < 10_000; i++) {
                ensureConnected();
                if (conn.snapshot == null && conn.pos >= latest()) {
                    break;
                }
                sendNext();
            }
            heartbeat();
            flushPending(app);
            assertTrue(conn.alive(), "the final connection ended: " + conn.link.ended);
            long hydratedAt = sub.awaitHydrated(Duration.ofMillis(1));
            assertTrue(hydratedAt >= 0, "hydrated");
            assertEquals(stateAt(latest(), filter), app.value, "the application does not hold the server's state");
            assertEquals(stateAt(latest(), filter).keySet(), viewKeys(), "the view does not hold the server's state");
            assertEquals(latest(), sub.cursor(), "the subscription's cursor after quiescence");
        }

        java.util.Set<String> viewKeys() {
            java.util.Set<String> keys = new java.util.TreeSet<>();
            for (int i = 0; i < 3; i++) {
                for (String space : List.of("/a/", "/b/", "/x/")) {
                    if (sub.view().containsKey(space + "k" + i)) {
                        keys.add(space + "k" + i);
                    }
                }
            }
            return keys;
        }

        @Override
        public void close() throws Exception {
            loop.close();
        }

        final class Store implements CursorStore {
            record Save(WatchCursor cursor, long epoch, App app) {
            }

            final InMemoryCursorStore delegate;
            final List<Save> saves = new ArrayList<>();

            /** {@code start}: the cursor this process starts from (null: none), recorded as baseline save 0. */
            Store(InMemoryCursorStore delegate, WatchCursor start) {
                this.delegate = delegate;
                saves.add(new Save(start, epochs.value, app.copy()));
            }

            @Override
            public void save(String k, WatchCursor cursor) {
                delegate.save(k, cursor);
                saves.add(new Save(cursor, epochs.value, app.copy()));
            }

            @Override
            public Optional<WatchCursor> load(String k) {
                return delegate.load(k);
            }
        }
    }

    static boolean retryable(ConfigdException e) {
        if (e instanceof AuthFailedException || e instanceof CredentialExpiredException
                || e instanceof UnavailableException || e instanceof QuarantinedException
                || e instanceof GapUnrecoverableException || e instanceof StaleTopologyException) {
            return true;
        }
        return e instanceof ProtocolViolationException p && p.edgeCode().orElse(null) == ErrorCode.FRAME_CORRUPT;
    }

    /** One durable epoch high-water (the subscribe plane persists shard 0's only). */
    static final class LongEpochStore implements EpochStore {
        volatile long value;

        LongEpochStore(long value) {
            this.value = value;
        }

        @Override
        public long load() {
            return value;
        }

        @Override
        public void save(long epoch) {
            value = epoch;
        }
    }
}
