package io.configd.client.edge.session;

import io.configd.client.CursorStore;
import io.configd.client.EpochStore;
import io.configd.client.ForbiddenException;
import io.configd.client.GapUnrecoverableException;
import io.configd.client.StaleStreamException;
import io.configd.client.UnavailableException;
import io.configd.client.edge.ConfigChange;
import io.configd.client.edge.WatchEvent;
import io.configd.client.edge.session.FcvHarness.FakeLink;
import io.configd.client.edge.session.FullChainWatch.Phase;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.ErrorCode;
import io.configd.distribution.wire.WatchCursor;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Seeded random interleavings of everything that can reach a full_chain_verify watch - genuine and hostile frames
 * on the live, a pending and abandoned connections, cancels, connection drops, backoff start and expiry, give-ups,
 * timer ticks, the application's close and failed writes - with the {@link FullChainWatch} invariants checked
 * after every event:
 * <ol>
 *   <li>exactly one terminal, and the application's view matches the state;</li>
 *   <li>nothing is emitted after the terminal, and nothing unsigned is ever emitted;</li>
 *   <li>a terminal within maxStaleness of the last fresh point, whatever the connection state;</li>
 *   <li>the persisted epoch high-water is never ahead of the persisted cursor (cursor before epoch);</li>
 *   <li>a persisted component never moves back, and never back to 0 (a pending floor is persisted as
 *       max(cursor, floor));</li>
 *   <li>every WATCH_CREATE sent while a re-bootstrap or a floor is pending asks for the base;</li>
 *   <li>a normal end only after the application's own close (a cancel-ack never ends the watch);</li>
 *   <li>every base reaches the application as a {@link WatchEvent.Kind#BASE} replacement, every delta as
 *       {@link WatchEvent.Kind#CHANGES};</li>
 *   <li>no WATCH_CREATE on a connection after the watch saw it go down;</li>
 *   <li>after an unreadable persisted cursor, nothing is persisted until every shard's position is known;</li>
 *   <li>no WATCH_CREATE sends a position at a topology epoch the watch does not hold, and one at another epoch asks
 *       for the base (a relay forges STALE_TOPOLOGY refusals naming other epochs; the honest node is at 1);</li>
 *   <li>no base takes a shard below a position the application was already handed for it (an empty base at 0
 *       included: a signed progress at 0 proves a shard empty only while the watch held nothing above 0).</li>
 * </ol>
 * The genuine coverage statement always covers shards 0 and 1 (the server covers every shard); a hostile relay also
 * strips a shard from WATCH_CREATED, forges, replays and withholds coverage. One run in five starts from an
 * unreadable persisted cursor, and one in four watches a target that asks for the existing state, so every shard
 * without a position owes its base from the first connection on.
 * A failure names the seed and the step, so it replays exactly.
 */
class FullChainWatchInterleavingTest {

    private static final int RUNS = 200;
    private static final int STEPS = 150;
    private static final int[] COVERED = {0, 1};

    @Test
    void theInvariantsHoldOnEverySeededInterleaving() throws Exception {
        KeyPair key = FcvHarness.ed25519();
        Map<Phase, Integer> terminalsSeen = new HashMap<>();
        for (long seed = 1; seed <= RUNS; seed++) {
            Run run = new Run(key, seed);
            run.play();
            terminalsSeen.merge(run.h.phase(), 1, Integer::sum);
        }
        // Not vacuous: the generator reaches every kind of end, and also runs that are still going.
        for (Phase p : List.of(Phase.T1_STALE, Phase.T2_FAILED, Phase.C_CLOSED)) {
            assertTrue(terminalsSeen.getOrDefault(p, 0) > 0, "some run ends in " + p + ": " + terminalsSeen);
        }
    }

    private static final class Run {
        final long seed;
        final Random rnd;
        /** One run in three is a hostile relay; the others are mostly honest, so they live long enough to cycle. */
        final boolean hostile;
        final RecordingStore store = new RecordingStore();
        final FcvHarness h;
        final List<FakeLink> links = new ArrayList<>();
        final Map<FakeLink, Long> serverNow = new HashMap<>();
        final Map<Integer, Long> highestSigned = new HashMap<>();
        final Set<Integer> everCovered = new HashSet<>();
        final Map<FakeLink, Integer> createsWhenDown = new HashMap<>();
        /** Per shard, the highest position of an event the application was handed. */
        final Map<Integer, Long> handedUpTo = new HashMap<>();
        int eventsChecked;
        FakeLink cur;
        long maxFreshPoint;
        int eventsAtTerminal = -1;
        boolean closedByApp;
        int step;
        String lastAction = "";

        Run(KeyPair key, long seed) {
            this.seed = seed;
            this.rnd = new Random(seed);
            this.hostile = seed % 3 == 0;
            store.unreadable = seed % 5 == 1;
            this.h = seed % 4 == 2
                    ? new FcvHarness(key, "w", store, store, io.configd.client.HostileServerLimits.defaults(),
                    io.configd.client.edge.WatchTarget.key(FcvHarness.KEY)
                            .with(io.configd.client.edge.WatchTarget.Flag.FULL_CHAIN_VERIFY)
                            .with(io.configd.client.edge.WatchTarget.Flag.WITH_INITIAL_SNAPSHOT), null, Long.MAX_VALUE)
                    : new FcvHarness(key, "w", store, store);
            this.maxFreshPoint = h.now.get();
        }

        void play() throws Exception {
            int afterTerminal = 0;
            for (step = 0; step < STEPS && afterTerminal < 20; step++) {
                act();
                check();
                if (h.phase().terminal()) {
                    afterTerminal++; // a few more events to show they are dropped, then the next seed
                }
            }
            // Whatever state it is left in, time passing past the bound ends it.
            h.now.addAndGet(FcvHarness.MAX_STALE_MS + 1);
            lastAction = "final tick";
            h.post(new FullChainWatch.Tick());
            check();
            assertTrue(h.phase().terminal(), where("left running past maxStaleness"));
        }

        private void act() throws Exception {
            if (!hostile && rnd.nextBoolean() && lifecycleStep()) {
                return;
            }
            if (rnd.nextInt(30) == 0) {
                long named = hostileTurn() ? 1 + rnd.nextInt(9) : WatchCursor.INITIAL_TOPOLOGY_EPOCH;
                post("stale topology naming " + named, new FullChainWatch.PerWatchEnded(cur, stale(named)));
                return;
            }
            int roll = rnd.nextInt(100);
            int gid = rnd.nextInt(2);
            if (h.cursorOf(gid) < 0 && !hostileTurn()) {
                gid = 1 - gid; // an honest server only speaks for shards the watch covers
            }
            long c = Math.max(0L, h.cursorOf(gid));
            long wid = cur == null ? -1L : cur.watchId();
            if (roll < 6) {
                cur = new FakeLink("L" + links.size());
                links.add(cur);
                post("reader starting " + cur, new FullChainWatch.ReaderStarting(cur));
            } else if (roll < 12) {
                if (cur != null) {
                    post("up " + cur, new FullChainWatch.ConnectionUp(cur));
                }
            } else if (roll < 14) {
                EdgeFrame.Mode mode = rnd.nextBoolean() ? EdgeFrame.Mode.TAIL : EdgeFrame.Mode.SNAPSHOT_FIRST;
                int[] gids = hostileTurn() && rnd.nextInt(3) == 0 ? new int[]{1} : COVERED;
                frame("created " + gids.length, FcvHarness.created(wid, mode, gids));
            } else if (roll < 17) {
                coverageFrame(wid);
            } else if (roll < 35) {
                if (!hostileTurn() && h.watch.floorPending() && c == 0) {
                    if (rnd.nextBoolean()) {
                        base(gid, c, wid); // an honest server sends the requested base before any delta
                    }
                    return; // ... and may be slow to
                }
                long to = c + 1;
                signed(gid, to);
                frame("delta " + gid + ":" + c + "->" + to, FcvHarness.notifyOf(h.delta(gid, c, to, to, v(gid, to))));
            } else if (roll < 38) {
                if (c > 0) {
                    frame("redelivery", FcvHarness.notifyOf(h.delta(gid, c - 1, c, c, v(gid, c))));
                }
            } else if (roll < 40) {
                if (!hostileTurn()) {
                    return;
                }
                long to = c + 2;
                signed(gid, to);
                frame("non-linking delta", FcvHarness.notifyOf(h.delta(gid, c + 1, to, to, v(gid, to))));
            } else if (roll < 42) {
                if (!hostileTurn()) {
                    return;
                }
                frame("forged delta", FcvHarness.notifyOf(h.forgedDelta(gid, c, c + 1, c + 1)));
            } else if (roll < 44) {
                if (!hostileTurn()) {
                    return;
                }
                frame("unsigned event", FcvHarness.unsignedEvent(wid));
            } else if (roll < 53) {
                long latest = c == 0 ? rnd.nextInt(4) : c;
                long sn = nextServerNow(cur);
                if (live() && h.phase() != Phase.S1_AWAIT_CREATED && h.phase() != Phase.S1B_AWAIT_COVERAGE) {
                    maxFreshPoint = Math.max(maxFreshPoint, sn); // may mark the shard fresh, now or once caught up
                }
                frame("progress " + gid + "@" + latest, h.progress(wid, gid, latest, latest, sn));
            } else if (roll < 55) {
                if (!hostileTurn()) {
                    return;
                }
                long sn = serverNow.getOrDefault(cur, h.now.get());
                frame("replayed progress", h.progress(wid, gid, c, c, sn));
            } else if (roll < 61) {
                base(gid, c, wid);
            } else if (roll < 62) {
                if (!hostileTurn()) {
                    return;
                }
                for (EdgeFrame f : h.base(wid, gid, c + 1, c + 1, "evil", false)) {
                    frame("unattested base", f);
                }
            } else if (roll < 64) {
                frame("watch progress", new EdgeFrame.WatchProgress(wid, WatchCursor.of(gid, c + 50), h.now.get()));
            } else if (roll < 67) {
                FakeLink old = links.isEmpty() ? null : links.get(rnd.nextInt(links.size()));
                if (old != null && old != cur) {
                    h.post(new FullChainWatch.Frame(old, rnd.nextBoolean() ? FcvHarness.unsignedEvent(old.watchId())
                            : FcvHarness.notifyOf(h.delta(gid, c, c + 1, c + 1, "from-" + old))));
                    lastAction = "frame on " + old;
                }
            } else if (roll < 68) {
                if (!hostileTurn()) {
                    return;
                }
                post("untagged event", new FullChainWatch.Frame(null, FcvHarness.unsignedEvent(wid)));
            } else if (roll < 71) {
                post("gap", new FullChainWatch.PerWatchEnded(cur,
                        new GapUnrecoverableException("gap", ErrorCode.GAP_UNRECOVERABLE, "")));
            } else if (roll < 72) {
                if (!hostileTurn()) {
                    return;
                }
                post("forbidden", new FullChainWatch.PerWatchEnded(cur,
                        new ForbiddenException("forbidden", ErrorCode.NOT_AUTHORIZED, "")));
            } else if (roll < 74) {
                post("cancel ack", new FullChainWatch.CancelAck(cur));
            } else if (roll < 78) {
                FakeLink which = links.isEmpty() || rnd.nextBoolean() ? cur : links.get(rnd.nextInt(links.size()));
                post("down " + which, new FullChainWatch.ConnectionDown(which,
                        rnd.nextInt(4) == 0 ? new GapUnrecoverableException("gap", ErrorCode.GAP_UNRECOVERABLE, "")
                                : new UnavailableException("dropped")));
                if (which != null) {
                    createsWhenDown.putIfAbsent(which, creates(which));
                }
            } else if (roll < 81) {
                post("backoff started", new FullChainWatch.BackoffStarted());
            } else if (roll < 84) {
                post("backoff expired", new FullChainWatch.BackoffExpired());
            } else if (roll < 85) {
                if (rnd.nextInt(3) == 0) {
                    post("gave up", new FullChainWatch.GaveUp(new UnavailableException("gave up")));
                }
            } else if (roll < 96) {
                h.now.addAndGet(rnd.nextInt((int) (FcvHarness.MAX_STALE_MS / 8)));
                post("tick", new FullChainWatch.Tick());
            } else if (roll < 97) {
                if (rnd.nextInt(2) == 0) {
                    if (!h.phase().terminal()) {
                        closedByApp = true;
                    }
                    post("close", new FullChainWatch.Close(new CompletableFuture<>()));
                }
            } else {
                store.failNext = true;
                lastAction = "next write fails";
            }
        }

        /** What an honest session and server do next in this state, so mostly-honest runs cycle through all. */
        private boolean lifecycleStep() throws Exception {
            switch (h.phase()) {
                case S0_CONNECTING -> {
                    cur = new FakeLink("L" + links.size());
                    links.add(cur);
                    post("reader starting " + cur, new FullChainWatch.ReaderStarting(cur));
                }
                case S0B_READER_LIVE -> post("up " + cur, new FullChainWatch.ConnectionUp(cur));
                case S1_AWAIT_CREATED -> {
                    if (createdAtOtherEpoch(cur)) {
                        // the honest node is at epoch 1: it refuses, naming its epoch
                        post("refused at another epoch", new FullChainWatch.PerWatchEnded(cur,
                                stale(WatchCursor.INITIAL_TOPOLOGY_EPOCH)));
                    } else {
                        frame("created", FcvHarness.created(cur.watchId(), EdgeFrame.Mode.TAIL, COVERED));
                    }
                }
                case S1B_AWAIT_COVERAGE -> {
                    if (rnd.nextInt(4) == 0) {
                        return false; // ... an honest server is sometimes slow to
                    }
                    frame("coverage", h.coverage(cur.watchId(), COVERED));
                }
                case S4_REBOOTSTRAP_PENDING -> post("down " + cur, new FullChainWatch.ConnectionDown(cur,
                        new UnavailableException("re-bootstrap")));
                case S5_BACKOFF -> post("backoff expired", new FullChainWatch.BackoffExpired());
                default -> {
                    return false;
                }
            }
            return true;
        }

        /** In S1..S3 the env's current connection is the live one: only frames there can make a shard fresh. */
        private boolean live() {
            Phase p = h.phase();
            return p == Phase.S1_AWAIT_CREATED || p == Phase.S1B_AWAIT_COVERAGE || p == Phase.S2_AWAIT_BASE
                    || p == Phase.S3_STREAMING;
        }

        /** A coverage statement: the genuine one, or (hostile) forged, for a stripped set, or replayed. */
        private void coverageFrame(long wid) throws Exception {
            if (!hostileTurn()) {
                frame("coverage", h.coverage(wid, COVERED));
                return;
            }
            switch (rnd.nextInt(3)) {
                case 0 -> frame("forged coverage", h.forgedCoverage(wid, COVERED));
                case 1 -> frame("stripped coverage", h.coverage(wid, 1));
                default -> {
                    FakeLink old = links.isEmpty() ? cur : links.get(rnd.nextInt(links.size()));
                    long oldId = old == null ? wid : old.watchId();
                    // a statement recorded for another watch_id, relabelled with this connection's watch_id
                    EdgeFrame.WatchSnapshotChunk rec = h.coverage(oldId, COVERED);
                    frame("replayed coverage", new EdgeFrame.WatchSnapshotChunk(wid, rec.gid(), rec.index(),
                            rec.bytes()));
                }
            }
        }

        private boolean hostileTurn() {
            return hostile || rnd.nextInt(25) == 0;
        }

        /** A verifying base around the highest signed position (sometimes a captured older one below it). */
        private void base(int gid, long c, long wid) throws Exception {
            long seq = Math.max(c, highestSigned.getOrDefault(gid, 0L)) + rnd.nextInt(3)
                    - (rnd.nextInt(5) == 0 ? 3 : 0);
            if (seq > 0) {
                signed(gid, seq);
                for (EdgeFrame f : h.base(wid, gid, seq, seq, "b" + gid + "-" + seq, true)) {
                    frame("base " + gid + "@" + seq, f);
                }
            }
        }

        private void check() {
            Phase p = h.phase();
            if (lastAction.equals("coverage") && (p == Phase.S3_STREAMING || p == Phase.S2_AWAIT_BASE)) {
                for (int g : COVERED) {
                    if (everCovered.add(g)) {
                        maxFreshPoint = Math.max(maxFreshPoint, h.now.get()); // a shard's first deadline starts
                    }
                }
            }
            CompletableFuture<Void> t = h.watch.watchTerminal();
            // 1. exactly one terminal
            assertTrue(h.errors.size() <= 1, where("one terminal: " + h.errors));
            switch (p) {
                case T1_STALE, T2_FAILED -> {
                    assertTrue(t.isCompletedExceptionally(), where("terminal is visible"));
                    assertEquals(1, h.errors.size(), where("subscriber told once"));
                    Throwable cause = causeOf(t);
                    assertEquals(p == Phase.T1_STALE, cause instanceof StaleStreamException, where("cause " + cause));
                }
                case C_CLOSED -> {
                    assertTrue(t.isDone() && !t.isCompletedExceptionally(), where("close is a normal end"));
                    assertTrue(h.errors.isEmpty(), where("no error on close"));
                    // 7. only the application's own close ends a watch normally
                    assertTrue(closedByApp, where("ended normally without the application's close"));
                }
                default -> {
                    assertFalse(t.isDone(), where("not terminal yet"));
                    assertTrue(h.errors.isEmpty(), where("no error before the terminal"));
                }
            }
            // 2. nothing after the terminal; nothing unsigned ever
            if (p.terminal()) {
                if (eventsAtTerminal < 0) {
                    eventsAtTerminal = h.events.size();
                }
                assertEquals(eventsAtTerminal, h.events.size(), where("an event after the terminal"));
            }
            for (WatchEvent e : h.events) {
                for (ConfigChange ch : e.changes()) {
                    String value = new String(ch.value(), StandardCharsets.UTF_8);
                    assertTrue(value.startsWith("v") || value.startsWith("b"), where("unverified value " + value));
                }
            }
            // 3. the staleness bound, in every state
            if (h.now.get() > maxFreshPoint + FcvHarness.MAX_STALE_MS) {
                assertTrue(p.terminal(), where("past maxStaleness of the last fresh point but " + p));
            }
            // 4 + 5. persistence order and floors
            assertTrue(store.violations.isEmpty(), where(store.violations.toString()));
            // 6. a reconnect while a re-bootstrap or a floor is pending asks for the base; independently of the
            // machine's own bookkeeping, after an unreadable cursor until both shards' bases visibly landed
            if (p == Phase.S1_AWAIT_CREATED && lastAction.startsWith("up ")) {
                boolean landed = baseLanded(0) && baseLanded(1);
                if (h.watch.baseOwed() || (store.unreadable && !landed)) {
                    assertTrue(cur.lastCreate().withInitialSnapshot(), where("base owed, base not requested"));
                }
            }
            // 8. bases are replacements, deltas are changes
            for (WatchEvent e : h.events) {
                boolean fromBase = e.changes().isEmpty()
                        || e.changes().stream().anyMatch(ch -> !ch.isDelete()
                        && new String(ch.value(), StandardCharsets.UTF_8).startsWith("b"));
                assertEquals(fromBase, e.isBase(), where("event kind " + e));
            }
            // 9. never created on a connection the watch saw go down
            createsWhenDown.forEach((link, n) ->
                    assertEquals(n, creates(link), where("WATCH_CREATE on " + link + " after it went down")));
            // 10. an unreadable cursor is never persisted over while the position is unknown
            if (h.watch.positionUnknown()) {
                assertEquals(0, store.saves, where("persisted while the position is unknown"));
            }
            // 11. positions never cross topology epochs (only epoch 1 is ever signed here)
            for (FakeLink l : links) {
                for (EdgeFrame f : l.sent) {
                    if (f instanceof EdgeFrame.WatchCreate c && c.cursor().topologyEpoch()
                            != WatchCursor.INITIAL_TOPOLOGY_EPOCH) {
                        assertTrue(c.cursor().isFromNow() && c.withInitialSnapshot(),
                                where("a create at epoch " + c.cursor().topologyEpoch() + " sent " + c.cursor()));
                    }
                }
            }
            assertEquals(WatchCursor.INITIAL_TOPOLOGY_EPOCH, h.watch.topologyEpoch(), where("adopted an unsigned epoch"));
            // 12. no base moves a shard back below what the application was handed (one topology epoch here)
            for (; eventsChecked < h.events.size(); eventsChecked++) {
                WatchEvent e = h.events.get(eventsChecked);
                long held = handedUpTo.getOrDefault(e.gid(), 0L);
                if (e.isBase()) {
                    assertTrue(e.s() >= held, where("base " + e + " below the handed position " + held));
                }
                handedUpTo.merge(e.gid(), e.s(), Math::max);
            }
        }

        private static boolean createdAtOtherEpoch(FakeLink link) {
            EdgeFrame.WatchCreate c = link == null ? null : link.lastCreate();
            return c != null && c.cursor().topologyEpoch() != WatchCursor.INITIAL_TOPOLOGY_EPOCH;
        }

        private static io.configd.client.StaleTopologyException stale(long named) {
            return new io.configd.client.StaleTopologyException("stale topology", ErrorCode.STALE_TOPOLOGY, "",
                    named);
        }

        /** A base reached the application for {@code gid}: an attested one, or the empty one at 0 a proof gave. */
        private boolean baseLanded(int gid) {
            return h.events.stream().anyMatch(e -> e.gid() == gid && e.isBase());
        }

        private static int creates(FakeLink link) {
            return (int) link.sent.stream().filter(f -> f instanceof EdgeFrame.WatchCreate).count();
        }

        private void post(String action, FullChainWatch.Event e) {
            lastAction = action;
            h.post(e);
        }

        private void frame(String action, EdgeFrame f) {
            if (cur == null) {
                return; // nothing is connected yet; untagged frames have their own action
            }
            Phase p = h.phase();
            boolean coverage = f instanceof EdgeFrame.WatchSnapshotChunk c
                    && c.index() == io.configd.distribution.wire.ChainAttestation.COVERAGE_CHUNK_INDEX;
            boolean beforeCovered = p == Phase.S0B_READER_LIVE
                    || (p == Phase.S1_AWAIT_CREATED && !(f instanceof EdgeFrame.WatchCreated))
                    || (p == Phase.S1B_AWAIT_COVERAGE && !coverage);
            boolean repeated = (f instanceof EdgeFrame.WatchCreated && p != Phase.S1_AWAIT_CREATED)
                    || (coverage && p != Phase.S1B_AWAIT_COVERAGE);
            if ((beforeCovered || repeated || createdAtOtherEpoch(cur)) && !hostileTurn()) {
                return; // an honest server sends WATCH_CREATED, then the coverage, each once, before anything else
            }
            lastAction = action;
            h.post(new FullChainWatch.Frame(cur, f));
        }

        private long nextServerNow(FakeLink link) {
            long sn = Math.max(h.now.get(), serverNow.getOrDefault(link, 0L) + 1);
            serverNow.put(link, sn);
            return sn;
        }

        private void signed(int gid, long seq) {
            highestSigned.merge(gid, seq, Math::max);
        }

        private static String v(int gid, long seq) {
            return "v" + gid + "-" + seq;
        }

        private String where(String what) {
            return "seed " + seed + " step " + step + " after [" + lastAction + "] in " + h.phase() + ": " + what;
        }

        private static Throwable causeOf(CompletableFuture<Void> f) {
            try {
                f.get();
                return null;
            } catch (ExecutionException e) {
                return e.getCause();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return e;
            }
        }
    }

    /**
     * A cursor and epoch store that checks, at every write, that the epoch high-water is never ahead of the
     * persisted cursor (every accepted statement here has signing epoch == position) and that a persisted component
     * never regresses, nor returns to 0 once positive.
     */
    private static final class RecordingStore implements CursorStore, EpochStore {
        final Map<Integer, Long> cursor = new HashMap<>();
        final Map<Integer, Long> watchEpoch = new HashMap<>();
        final Map<Integer, Long> clientEpoch = new HashMap<>();
        final List<String> violations = new ArrayList<>();
        final Set<String> keys = new HashSet<>();
        boolean failNext;
        boolean unreadable;
        int saves;

        @Override
        public CursorStore.Loaded loadChecked(String key) {
            return unreadable ? CursorStore.Loaded.unreadable("torn record (simulated)") : CursorStore.Loaded.absent();
        }

        @Override
        public void save(String key, WatchCursor c) {
            fail();
            saves++;
            keys.add(key);
            for (WatchCursor.Component x : c.components()) {
                long before = cursor.getOrDefault(x.gid(), 0L);
                if (x.s() < before) {
                    violations.add("persisted shard " + x.gid() + " moved back " + before + " -> " + x.s());
                }
                cursor.put(x.gid(), x.s());
            }
        }

        @Override
        public Optional<WatchCursor> load(String key) {
            return Optional.empty();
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
            return clientEpoch.getOrDefault(gid, 0L);
        }

        @Override
        public void save(int gid, long epoch) {
            fail();
            clientEpoch.merge(gid, epoch, Math::max);
            ahead("client-wide", gid, epoch);
        }

        @Override
        public long load(String watchKey, int gid) {
            return watchEpoch.getOrDefault(gid, 0L);
        }

        @Override
        public void save(String watchKey, int gid, long epoch) {
            fail();
            watchEpoch.merge(gid, epoch, Math::max);
            ahead("watch", gid, epoch);
        }

        private void ahead(String scope, int gid, long epoch) {
            long persisted = cursor.getOrDefault(gid, 0L);
            if (epoch > persisted) {
                violations.add(scope + " epoch " + epoch + " of shard " + gid + " is durable ahead of its cursor "
                        + persisted);
            }
        }

        private void fail() {
            if (failNext) {
                failNext = false;
                throw new IllegalStateException("injected write failure");
            }
        }
    }

    @Test
    void theCheckBites() throws Exception {
        // A store that records an epoch ahead of its cursor is reported: the invariant check is not vacuous.
        RecordingStore s = new RecordingStore();
        s.save("w", WatchCursor.of(0, 3L));
        s.save("w", 0, 4L);
        assertFalse(s.violations.isEmpty());
        s.violations.clear();
        s.save("w", WatchCursor.of(0, 2L));
        assertFalse(s.violations.isEmpty());
        try {
            s.failNext = true;
            s.save(0, 1L);
            fail("injected failure");
        } catch (IllegalStateException expected) {
            assertInstanceOf(IllegalStateException.class, expected);
        }
    }
}
