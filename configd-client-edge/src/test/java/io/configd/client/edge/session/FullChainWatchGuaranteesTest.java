package io.configd.client.edge.session;

import io.configd.client.ChainVerificationException;
import io.configd.client.CursorStore;
import io.configd.client.EpochStore;
import io.configd.client.GapUnrecoverableException;
import io.configd.client.HostileServerLimits;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.InMemoryEpochStore;
import io.configd.client.StaleStreamException;
import io.configd.client.UnavailableException;
import io.configd.client.edge.WatchEvent;
import io.configd.client.edge.WatchTarget;
import io.configd.client.edge.session.FcvHarness.FakeLink;
import io.configd.client.edge.session.FullChainWatch.Phase;
import io.configd.distribution.wire.ChainAttestation;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.WatchCursor;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-5 verification of the full_chain_verify watch against RFC 02 W5-5, W5-10a, W8-4a, W8-4c and W8-4d, with the
 * edge relay as the adversary: it drops, reorders, duplicates, delays and replays genuine frames, rewrites unsigned
 * ones and closes connections, but holds no key. Every case here passed on the reviewed tip; each pins a guarantee
 * the existing suites did not state directly. Driven on {@link FcvHarness}'s manual executor and clock.
 */
class FullChainWatchGuaranteesTest {

    private static final int[] SHARDS = {0, 1};
    private static KeyPair key;
    private static FcvHistory hist;

    @BeforeAll
    static void keys() throws Exception {
        key = FcvHarness.ed25519();
        hist = new FcvHistory(key);
    }

    private static WatchTarget prefix(boolean initialSnapshot) {
        WatchTarget t = WatchTarget.prefix(FcvHistory.PREFIX).with(WatchTarget.Flag.FULL_CHAIN_VERIFY);
        return initialSnapshot ? t.with(WatchTarget.Flag.WITH_INITIAL_SNAPSHOT) : t;
    }

    private static FcvHarness harness(String cursorKey, CursorStore cursors, EpochStore epochs, WatchTarget target) {
        return new FcvHarness(key, cursorKey, cursors, epochs, HostileServerLimits.defaults(), target, null,
                Long.MAX_VALUE);
    }

    private static FakeLink connect(FcvHarness h, String name) {
        FakeLink link = new FakeLink(name);
        h.post(new FullChainWatch.ReaderStarting(link));
        h.post(new FullChainWatch.ConnectionUp(link));
        return link;
    }

    private static void down(FcvHarness h, FakeLink link, io.configd.client.ConfigdException why) {
        h.post(new FullChainWatch.ConnectionDown(link, why));
        h.post(new FullChainWatch.BackoffStarted());
        h.post(new FullChainWatch.BackoffExpired());
    }

    private static void frames(FcvHarness h, FakeLink link, List<EdgeFrame> fs) {
        for (EdgeFrame f : fs) {
            h.post(new FullChainWatch.Frame(link, f));
        }
    }

    private static <T extends Throwable> T terminal(FcvHarness h, Class<T> cause) {
        assertTrue(h.watch.watchTerminal().isDone(), "the watch ended (phase " + h.phase() + ")");
        ExecutionException ee = assertThrows(ExecutionException.class, () -> h.watch.watchTerminal().get());
        return assertInstanceOf(cause, ee.getCause());
    }

    private static long component(WatchCursor c, int gid) {
        return c.components().stream().filter(x -> x.gid() == gid).mapToLong(WatchCursor.Component::s)
                .findFirst().orElse(0L);
    }

    // ---- 1. the coverage statement (W8-4d) ----------------------------------------------------------------------

    /**
     * A genuine statement is bound to (topology epoch, gid set, watch_id). One recorded on an earlier connection of
     * the same watch, one for another watch, and one for another topology epoch never create the watch on this
     * connection, whether the relay keeps the frame's watch_id or rewrites it to the current one.
     */
    @Test
    void aCoverageStatementFromAnotherConnectionWatchOrTopologyEpochIsNeverAccepted() {
        List<String> cases = List.of("earlier-connection-verbatim", "earlier-connection-relabelled",
                "other-watch-verbatim", "other-watch-relabelled", "topology-epoch-2", "topology-epoch-2-first");
        FcvHistory epoch2 = new FcvHistory(key, 2L);
        for (String c : cases) {
            FcvHarness h = harness(null, new InMemoryCursorStore(), new InMemoryEpochStore(), prefix(false));
            FakeLink l1 = connect(h, "l1");
            long w1 = l1.watchId();
            EdgeFrame.WatchSnapshotChunk recorded = hist.coverage(w1, SHARDS);
            FakeLink live = l1;
            if (!c.equals("topology-epoch-2-first")) {
                h.post(new FullChainWatch.Frame(l1, FcvHistory.created(w1, EdgeFrame.Mode.TAIL, SHARDS)));
                h.post(new FullChainWatch.Frame(l1, recorded));
                assertEquals(Phase.S3_STREAMING, h.phase(), c + ": control, the genuine statement creates the watch");
                down(h, l1, new UnavailableException("relay closed the connection"));
                live = connect(h, "l2");
            }
            long w = live.watchId();
            assertNotEquals(w1, c.equals("topology-epoch-2-first") ? 0L : w, c + ": a fresh nonce per connection");
            h.post(new FullChainWatch.Frame(live, FcvHistory.created(w, EdgeFrame.Mode.TAIL, SHARDS)));
            EdgeFrame.WatchSnapshotChunk replay = switch (c) {
                case "earlier-connection-verbatim" -> recorded;
                case "earlier-connection-relabelled" -> relabel(recorded, w);
                case "other-watch-verbatim" -> hist.coverage(w + 17, SHARDS);
                case "other-watch-relabelled" -> relabel(hist.coverage(w + 17, SHARDS), w);
                default -> epoch2.coverage(w, SHARDS);
            };
            h.post(new FullChainWatch.Frame(live, replay));
            terminal(h, ChainVerificationException.class);
            assertEquals(Phase.T2_FAILED, h.phase(), c);
            assertTrue(h.events.isEmpty(), c + ": nothing delivered");
        }
    }

    /**
     * W8-4a rule 3: the production minter (the constructor without one, as {@link WatchSession} uses) draws every
     * connection's watch_id from {@code SecureRandom}: across thousands of reconnects of one watch no value repeats
     * and consecutive values are not a counter. (Within one process a repeat has probability ~n^2/2^65.)
     */
    @Test
    void theProductionWatchIdIsFreshAndUnpredictableOnEveryConnection() {
        FcvHarness.ManualExecutor exec = new FcvHarness.ManualExecutor();
        FullChainWatch watch = new FullChainWatch(prefix(false),
                SignedChainVerifier.verifying(key.getPublic(), new InMemoryEpochStore()), HostileServerLimits.defaults(),
                new InMemoryCursorStore(), null, Optional.empty(), exec);
        Set<Long> ids = new HashSet<>();
        int sequential = 0;
        long prev = 0;
        int n = 5_000;
        for (int i = 0; i < n; i++) {
            FakeLink link = new FakeLink("c" + i);
            watch.post(new FullChainWatch.ReaderStarting(link));
            watch.post(new FullChainWatch.ConnectionUp(link));
            exec.runAll();
            long id = link.watchId();
            ids.add(id);
            if (i > 0 && Math.abs(id - prev) <= 1) {
                sequential++;
            }
            prev = id;
            watch.post(new FullChainWatch.ConnectionDown(link, new UnavailableException("drop")));
            watch.post(new FullChainWatch.BackoffExpired());
            exec.runAll();
        }
        assertEquals(n, ids.size(), "no watch_id (the W8-4c/W8-4d client nonce) repeats across " + n + " connections");
        assertEquals(0, sequential, "consecutive watch_ids are not a counter");
    }

    /**
     * What a repeated watch_id would cost: a statement recorded on the earlier connection verifies again, but the
     * freshness it grants is anchored to its own signed serverNowMillis, so the replay never keeps the watch fresh
     * past the original statement's deadline (and the covered set it replays is the deployment constant anyway).
     */
    @Test
    void aRepeatedWatchIdLetsARecordedStatementVerifyButNeverExtendsFreshness() {
        FcvHarness h = new FcvHarness(key, null, new InMemoryCursorStore(), new InMemoryEpochStore(),
                HostileServerLimits.defaults(), prefix(false), () -> 42L, Long.MAX_VALUE);
        FakeLink l1 = connect(h, "l1");
        long signedAt = FcvHarness.T0 + 500;
        List<EdgeFrame> recorded = List.of(FcvHistory.created(42L, EdgeFrame.Mode.TAIL, SHARDS),
                hist.coverage(42L, SHARDS), hist.progress(42L, 0, 0, signedAt), hist.progress(42L, 1, 0, signedAt));
        frames(h, l1, recorded);
        assertEquals(Phase.S3_STREAMING, h.phase());
        down(h, l1, new UnavailableException("relay closed the connection"));
        FakeLink l2 = connect(h, "l2");
        assertEquals(42L, l2.watchId(), "precondition: the nonce repeats");
        h.now.set(signedAt + FcvHarness.MAX_STALE_MS - 100);
        frames(h, l2, recorded);
        assertEquals(Phase.S3_STREAMING, h.phase(), "the recorded statements verify under the repeated nonce (the "
                + "shards were at position 0, so this connection asked for their bases, W3-4a, and a progress at 0 "
                + "proves each base empty, W5-10a)");
        assertEquals(List.of(true, true), h.events.stream().map(e -> e.isBase() && e.s() == 0L
                && e.changes().isEmpty()).toList(), "the bases it proves are the state the watch held: empty at 0");
        h.now.set(signedAt + FcvHarness.MAX_STALE_MS + 1);
        h.post(new FullChainWatch.Tick());
        terminal(h, StaleStreamException.class);
    }

    /**
     * A malformed coverage body (empty set, a count that disagrees with the length, unsorted or duplicate gids) is
     * rejected by the decoder before it allocates anything sized by the declared count, and through the watch it is
     * terminal. An oversized but self-consistent set (as large as a frame allows) allocates in proportion to the
     * bytes actually received, not more, and without a key holder's signature it is terminal too.
     */
    @Test
    void malformedOrOversizedCoverageIsRejectedWithoutAllocationBeyondTheFrame() {
        byte[] sig = new byte[64];
        Map<String, byte[]> bad = new java.util.LinkedHashMap<>();
        bad.put("empty", ByteBuffer.allocate(4 + 64).putInt(0).put(sig).array());
        bad.put("count 2^32-1, no gids", ByteBuffer.allocate(4 + 64).putInt(-1).put(sig).array());
        bad.put("count 2^31-1, no gids", ByteBuffer.allocate(4 + 64).putInt(Integer.MAX_VALUE).put(sig).array());
        bad.put("count 1, three gids", ByteBuffer.allocate(4 + 12 + 64).putInt(1).putInt(0).putInt(1).putInt(2)
                .put(sig).array());
        bad.put("count 3, one gid", ByteBuffer.allocate(4 + 4 + 64).putInt(3).putInt(0).put(sig).array());
        bad.put("unsorted", ByteBuffer.allocate(4 + 8 + 64).putInt(2).putInt(1).putInt(0).put(sig).array());
        bad.put("duplicate", ByteBuffer.allocate(4 + 8 + 64).putInt(2).putInt(1).putInt(1).put(sig).array());
        bad.put("unsigned order broken", ByteBuffer.allocate(4 + 8 + 64).putInt(2).putInt(0x80000000).putInt(1)
                .put(sig).array());
        bad.put("truncated", new byte[4 + 63]);
        for (int warm = 0; warm < 3; warm++) { // one-time costs (string-concat bootstrap, class init) are not the decoder's
            for (byte[] b : bad.values()) {
                try {
                    ChainAttestation.SignedCoverage.decodeValue(b);
                } catch (IllegalArgumentException expected) {
                    // warming
                }
            }
        }
        for (Map.Entry<String, byte[]> e : bad.entrySet()) {
            assertThrows(IllegalArgumentException.class,
                    () -> ChainAttestation.SignedCoverage.decodeValue(e.getValue()), e.getKey());
            long allocated = Long.MAX_VALUE;
            for (int i = 0; i < 5; i++) {
                allocated = Math.min(allocated, allocatedBy(() -> {
                    try {
                        ChainAttestation.SignedCoverage.decodeValue(e.getValue());
                    } catch (IllegalArgumentException expected) {
                        // rejected, as asserted above
                    }
                    return null;
                }));
            }
            assertTrue(allocated < 64 * 1024, e.getKey() + ": allocated " + allocated + " bytes for a "
                    + e.getValue().length + "-byte body");
            FcvHarness h = harness(null, new InMemoryCursorStore(), new InMemoryEpochStore(), prefix(false));
            FakeLink l = connect(h, "l");
            h.post(new FullChainWatch.Frame(l, FcvHistory.created(l.watchId(), EdgeFrame.Mode.TAIL, SHARDS)));
            h.post(new FullChainWatch.Frame(l, new EdgeFrame.WatchSnapshotChunk(l.watchId(),
                    ChainAttestation.COVERAGE_CHUNK_GID, ChainAttestation.COVERAGE_CHUNK_INDEX, e.getValue())));
            terminal(h, ChainVerificationException.class);
            assertFalse(h.watch.created().isDone() && !h.watch.created().isCompletedExceptionally(), e.getKey());
        }

        int n = 400_000; // 1.6 MB of gids: as large as one 2 MiB frame allows
        ByteBuffer big = ByteBuffer.allocate(4 + 4 * n + 64).putInt(n);
        for (int i = 0; i < n; i++) {
            big.putInt(i);
        }
        byte[] body = big.put(sig).array();
        long allocated = allocatedBy(() -> ChainAttestation.SignedCoverage.decodeValue(body));
        assertTrue(allocated < 4L * body.length, "decoding a " + body.length + "-byte set allocated " + allocated);
        FcvHarness h = harness(null, new InMemoryCursorStore(), new InMemoryEpochStore(), prefix(false));
        FakeLink l = connect(h, "l");
        h.post(new FullChainWatch.Frame(l, FcvHistory.created(l.watchId(), EdgeFrame.Mode.TAIL, SHARDS)));
        h.post(new FullChainWatch.Frame(l, new EdgeFrame.WatchSnapshotChunk(l.watchId(),
                ChainAttestation.COVERAGE_CHUNK_GID, ChainAttestation.COVERAGE_CHUNK_INDEX, body)));
        terminal(h, ChainVerificationException.class);
    }

    private static long allocatedBy(Supplier<?> body) {
        com.sun.management.ThreadMXBean mx = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long before = mx.getCurrentThreadAllocatedBytes();
        body.get();
        return mx.getCurrentThreadAllocatedBytes() - before;
    }

    private static EdgeFrame.WatchSnapshotChunk relabel(EdgeFrame.WatchSnapshotChunk c, long watchId) {
        return new EdgeFrame.WatchSnapshotChunk(watchId, c.gid(), c.index(), c.bytes());
    }

    // ---- 2. BASE semantics (W5-10a) ----------------------------------------------------------------------------

    /**
     * Seeded hostile relays over a genuine two-shard history: honest tailing interleaved with replayed old deltas,
     * replayed old and current bases, duplicated frames, forged GAP_UNRECOVERABLE, connection drops, withheld
     * coverage and the clock running. After every event the application's view is checked by
     * {@link FcvHistory.AppModel}: after a BASE at s it never gets a CHANGES at or below s, never a CHANGES that jumps
     * over a commit, every base is exactly its shard's genuine state at s and names only that shard's key, and a
     * base for one shard never touches the other's.
     */
    @Test
    void aSeededRelayNeverMakesTheApplicationSeeChangesBelowABaseOrAcrossAGap() {
        int basesThenChanges = 0;
        int bases = 0;
        int rebootstraps = 0;
        int longRuns = 0;
        for (long seed = 1; seed <= 300; seed++) {
            RelayRun run = new RelayRun(seed);
            run.play(160);
            basesThenChanges += run.app.basesFollowedByChanges;
            bases += run.app.bases;
            rebootstraps += run.rebootstrapBases;
            if (run.h.events.size() >= 20) {
                longRuns++;
            }
        }
        // Not vacuous: bases were followed by tails, re-bootstraps delivered bases, many runs lived long.
        assertTrue(basesThenChanges > 50, "bases followed by CHANGES: " + basesThenChanges);
        assertTrue(bases > 200, "bases delivered: " + bases);
        assertTrue(rebootstraps > 20, "bases delivered after a forced re-bootstrap: " + rebootstraps);
        assertTrue(longRuns > 50, "runs with >= 20 events: " + longRuns);
    }

    private static final class RelayRun {
        final long seed;
        final Random rnd;
        final FcvHarness h;
        final FcvHistory.AppModel app = new FcvHistory.AppModel();
        final long[] head = new long[2];
        final long[] served = new long[2];
        FakeLink cur;
        boolean downDelivered;
        EdgeFrame last;
        long serverNow;
        int links;
        int rebootstrapBases;
        String action = "";
        int step;

        RelayRun(long seed) {
            this.seed = seed;
            this.rnd = new Random(seed);
            this.h = harness(seed % 2 == 0 ? "w" : null, new InMemoryCursorStore(), new InMemoryEpochStore(),
                    prefix(seed % 3 == 0));
            head[0] = rnd.nextInt(4);
            head[1] = rnd.nextInt(4);
            serverNow = h.now.get();
        }

        void play(int steps) {
            for (step = 0; step < steps && !h.phase().terminal(); step++) {
                act();
                app.consume(h.events, false, "seed " + seed + " step " + step + " (" + action + ")");
            }
        }

        private void act() {
            Phase p = h.phase();
            if (cur != null && cur.failure != null && !downDelivered) {
                action = "session sees the link fail: " + cur.failure.getClass().getSimpleName();
                downDelivered = true;
                down(h, cur, cur.failure);
                return;
            }
            if (p == Phase.S0_CONNECTING || p == Phase.S5_BACKOFF) {
                if (p == Phase.S5_BACKOFF) {
                    h.post(new FullChainWatch.BackoffExpired());
                }
                connectAndServe();
                return;
            }
            if (p == Phase.S1B_AWAIT_COVERAGE) {
                action = "relay closes the connection whose coverage it withheld";
                downDelivered = true;
                down(h, cur, new UnavailableException("closed by the relay"));
                return;
            }
            int g = rnd.nextInt(2);
            int r = rnd.nextInt(100);
            long w = cur.watchId();
            if (r < 22) {
                action = "commit on " + g;
                if (head[g] < 400) {
                    head[g]++;
                }
            } else if (r < 47) {
                action = "deliver next of " + g;
                if (served[g] < head[g]) {
                    served[g]++;
                    send(FcvHistory.notifyOf(hist.delta(g, served[g])));
                }
            } else if (r < 58) {
                action = "progress of " + g + " at " + served[g];
                serverNow = Math.max(serverNow + 1, h.now.get());
                send(hist.progress(w, g, served[g], serverNow));
            } else if (r < 65) {
                if (served[g] >= 1) {
                    long s = 1 + rnd.nextInt((int) served[g]);
                    action = "replay old delta " + g + "@" + s;
                    send(FcvHistory.notifyOf(hist.delta(g, s)));
                }
            } else if (r < 71) {
                long s = rnd.nextInt((int) head[g] + 1);
                if (s >= 1) {
                    action = "replay base " + g + "@" + s;
                    served[g] = Math.max(served[g], s);
                    hist.base(w, g, s).forEach(this::send);
                }
            } else if (r < 75) {
                action = "duplicate last frame";
                if (last != null) {
                    send(last);
                }
            } else if (r < 79) {
                action = "forged GAP_UNRECOVERABLE";
                h.post(new FullChainWatch.PerWatchEnded(cur, new GapUnrecoverableException("forged by the relay")));
            } else if (r < 83) {
                action = "relay closes the connection";
                downDelivered = true;
                down(h, cur, new UnavailableException("closed by the relay"));
            } else {
                action = "time passes";
                h.now.addAndGet(50 + rnd.nextInt(1500));
                h.post(new FullChainWatch.Tick());
            }
        }

        private void send(EdgeFrame f) {
            last = f;
            h.post(new FullChainWatch.Frame(cur, f));
        }

        private void connectAndServe() {
            boolean owed = h.watch.baseOwed();
            cur = connect(h, "c" + (links++));
            downDelivered = false;
            EdgeFrame.WatchCreate create = cur.lastCreate();
            action = "connect (base asked " + create.withInitialSnapshot() + ")";
            if (owed) {
                assertTrue(create.withInitialSnapshot(), "seed " + seed + ": an owed base is asked for on reconnect");
            }
            long w = create.watchId();
            List<EdgeFrame.ShardMode> modes = new ArrayList<>();
            for (int g : SHARDS) {
                boolean snap = create.withInitialSnapshot() && head[g] > 0;
                modes.add(new EdgeFrame.ShardMode(g, head[g], snap ? EdgeFrame.Mode.SNAPSHOT_FIRST
                        : EdgeFrame.Mode.TAIL));
            }
            send(new EdgeFrame.WatchCreated(w, modes));
            if (rnd.nextInt(10) == 0) {
                action += ", coverage withheld";
                return;
            }
            send(hist.coverage(w, SHARDS));
            for (int g : SHARDS) {
                if (create.withInitialSnapshot()) {
                    served[g] = head[g];
                    if (head[g] > 0) {
                        int before = h.events.size();
                        hist.base(w, g, head[g]).forEach(this::send);
                        if (owed && h.events.size() > before) {
                            rebootstrapBases++;
                        }
                    }
                } else {
                    long c = component(create.cursor(), g);
                    served[g] = c == 0 ? head[g] : c;
                }
            }
        }
    }

    /** A genuine base relabelled to another covered shard is terminal; each shard's base touches only its keys. */
    @Test
    void aBaseNeverCrossesShards() {
        FcvHarness h = harness(null, new InMemoryCursorStore(), new InMemoryEpochStore(), prefix(true));
        FakeLink l = connect(h, "l");
        long w = l.watchId();
        h.post(new FullChainWatch.Frame(l, FcvHistory.created(w, EdgeFrame.Mode.SNAPSHOT_FIRST, SHARDS)));
        h.post(new FullChainWatch.Frame(l, hist.coverage(w, SHARDS)));
        frames(h, l, hist.base(w, 0, 2));
        frames(h, l, hist.base(w, 1, 3));
        assertEquals(List.of(0, 1), h.events.stream().map(WatchEvent::gid).toList());
        FcvHistory.AppModel app = new FcvHistory.AppModel();
        app.consume(h.events, false, "two bases");
        assertEquals(Optional.of(FcvHistory.valueAt(0, 2)), app.value.get(0));
        assertEquals(Optional.of(FcvHistory.valueAt(1, 3)), app.value.get(1), "shard 1's base left shard 0 alone");

        List<EdgeFrame> crossed = new ArrayList<>();
        for (EdgeFrame f : hist.base(w, 1, 5)) {
            crossed.add(switch (f) {
                case EdgeFrame.WatchSnapshotBegin b ->
                        new EdgeFrame.WatchSnapshotBegin(w, 0, b.snapshotSeq(), b.chunkCount(), b.totalBytes());
                case EdgeFrame.WatchSnapshotChunk c -> new EdgeFrame.WatchSnapshotChunk(w, 0, c.index(), c.bytes());
                case EdgeFrame.WatchSnapshotEnd e -> new EdgeFrame.WatchSnapshotEnd(w, 0, e.snapshotSeq());
                default -> f;
            });
        }
        frames(h, l, crossed);
        terminal(h, ChainVerificationException.class);
        assertEquals(2, h.events.size(), "shard 1's base on shard 0's substream delivered nothing");
    }

    /**
     * The empty base at 0 is synthesized exactly when it is the truth: a shard that owes its base (floor 0, unknown
     * position) and whose first verified delta starts at 0. Never for a shard that does not owe one (a from-now
     * anchor), never for a shard whose floor is above 0 (terminal instead), never from a delta that does not start
     * at 0 (terminal), and never for the other shard of the watch.
     */
    @Test
    void anEmptyBaseAtZeroIsSynthesizedOnlyWhenItIsTheTruth() {
        // (a) owed with floor 0 on both shards (unreadable cursor): a delta from 0 on shard 0 only.
        FcvHarness a = harness("k", unreadable(), new InMemoryEpochStore(), prefix(false));
        FakeLink la = connect(a, "a");
        a.post(new FullChainWatch.Frame(la, FcvHistory.created(la.watchId(), EdgeFrame.Mode.TAIL, SHARDS)));
        a.post(new FullChainWatch.Frame(la, hist.coverage(la.watchId(), SHARDS)));
        a.post(new FullChainWatch.Frame(la, FcvHistory.notifyOf(hist.delta(0, 1))));
        assertEquals(2, a.events.size(), a.events.toString());
        WatchEvent synthesized = a.events.get(0);
        assertTrue(synthesized.isBase() && synthesized.gid() == 0 && synthesized.s() == 0
                && synthesized.changes().isEmpty(), "an empty BASE at 0 for shard 0 only: " + synthesized);
        assertTrue(a.watch.floorPending(), "shard 1 still owes its base");
        frames(a, la, hist.base(la.watchId(), 1, 3));
        assertTrue(a.events.get(2).isBase() && a.events.get(2).gid() == 1 && a.events.get(2).s() == 3);
        new FcvHistory.AppModel().consume(a.events, false, "(a)");

        // (b) not owed: a from-now shard anchored by a delta from 0 gets no base.
        FcvHarness b = harness(null, new InMemoryCursorStore(), new InMemoryEpochStore(), prefix(false));
        FakeLink lb = connect(b, "b");
        b.post(new FullChainWatch.Frame(lb, FcvHistory.created(lb.watchId(), EdgeFrame.Mode.TAIL, SHARDS)));
        b.post(new FullChainWatch.Frame(lb, hist.coverage(lb.watchId(), SHARDS)));
        b.post(new FullChainWatch.Frame(lb, FcvHistory.notifyOf(hist.delta(0, 1))));
        assertEquals(1, b.events.size());
        assertFalse(b.events.get(0).isBase());

        // (c) owed with floor 5 (a forged gap after position 5): a genuine delta from 0 is terminal, no base.
        FcvHarness c = harness(null, new InMemoryCursorStore(), new InMemoryEpochStore(), prefix(false));
        FakeLink lc = connect(c, "c1");
        c.post(new FullChainWatch.Frame(lc, FcvHistory.created(lc.watchId(), EdgeFrame.Mode.TAIL, SHARDS)));
        c.post(new FullChainWatch.Frame(lc, hist.coverage(lc.watchId(), SHARDS)));
        c.post(new FullChainWatch.Frame(lc, hist.progress(lc.watchId(), 0, 5, FcvHarness.T0 + 1)));
        c.post(new FullChainWatch.PerWatchEnded(lc, new GapUnrecoverableException("forged")));
        down(c, lc, lc.failure);
        FakeLink lc2 = connect(c, "c2");
        c.post(new FullChainWatch.Frame(lc2, FcvHistory.created(lc2.watchId(), EdgeFrame.Mode.TAIL, SHARDS)));
        c.post(new FullChainWatch.Frame(lc2, hist.coverage(lc2.watchId(), SHARDS)));
        c.post(new FullChainWatch.Frame(lc2, FcvHistory.notifyOf(hist.delta(0, 1))));
        terminal(c, ChainVerificationException.class);
        assertTrue(c.events.isEmpty(), "no synthesized base over a known position: " + c.events);

        // (d) owed with floor 0, but the first delta does not start at 0: terminal, no base.
        FcvHarness d = harness("k", unreadable(), new InMemoryEpochStore(), prefix(false));
        FakeLink ld = connect(d, "d");
        d.post(new FullChainWatch.Frame(ld, FcvHistory.created(ld.watchId(), EdgeFrame.Mode.TAIL, SHARDS)));
        d.post(new FullChainWatch.Frame(ld, hist.coverage(ld.watchId(), SHARDS)));
        d.post(new FullChainWatch.Frame(ld, FcvHistory.notifyOf(hist.delta(0, 4))));
        terminal(d, ChainVerificationException.class);
        assertTrue(d.events.isEmpty(), d.events.toString());
    }

    private static CursorStore unreadable() {
        return new CursorStore() {
            private final InMemoryCursorStore inner = new InMemoryCursorStore();
            private boolean torn = true;

            @Override
            public void save(String k, WatchCursor cursor) {
                torn = false;
                inner.save(k, cursor);
            }

            @Override
            public Optional<WatchCursor> load(String k) {
                return inner.load(k);
            }

            @Override
            public Loaded loadChecked(String k) {
                return torn ? Loaded.unreadable("torn (simulated)") : inner.loadChecked(k);
            }
        };
    }

    // ---- 3. persistence across a crash (W8-4a rules 8, 9, 10) --------------------------------------------------

    /**
     * Crash-only durable storage: every cursor and epoch write is one step; at step {@code crashAt} the process
     * dies, so that write and every later one never reach the disk. {@link #survivor()} is what a restart reads.
     */
    private static final class Disk implements CursorStore, EpochStore {
        final Map<String, WatchCursor> cursors = new HashMap<>();
        final Map<Integer, Long> client = new HashMap<>();
        final Map<String, Long> watch = new HashMap<>();
        final List<String> log = new ArrayList<>();
        boolean torn;
        int crashAt = Integer.MAX_VALUE;
        int writes;
        boolean dead;
        Runnable onCrash = () -> {
        };

        private boolean step(String what) {
            if (dead) {
                return false;
            }
            writes++;
            log.add(what);
            if (writes == crashAt) {
                dead = true;
                onCrash.run();
                return false;
            }
            return true;
        }

        Disk survivor() {
            Disk d = new Disk();
            d.cursors.putAll(cursors);
            d.client.putAll(client);
            d.watch.putAll(watch);
            d.torn = torn;
            return d;
        }

        @Override
        public void save(String k, WatchCursor cursor) {
            if (step("cursor " + cursor.components())) {
                cursors.put(k, cursor);
                torn = false;
            }
        }

        @Override
        public Optional<WatchCursor> load(String k) {
            return Optional.ofNullable(cursors.get(k));
        }

        @Override
        public Loaded loadChecked(String k) {
            if (torn) {
                return Loaded.unreadable("torn (simulated)");
            }
            WatchCursor c = cursors.get(k);
            return c == null ? Loaded.absent() : Loaded.present(c);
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
            return client.getOrDefault(gid, 0L);
        }

        @Override
        public void save(int gid, long epoch) {
            if (step("client-epoch " + gid + "=" + epoch)) {
                client.merge(gid, epoch, Math::max);
            }
        }

        @Override
        public long load(String watchKey, int gid) {
            return watch.getOrDefault(watchKey + "/" + gid, 0L);
        }

        @Override
        public void save(String watchKey, int gid, long epoch) {
            if (step("watch-epoch " + gid + "=" + epoch)) {
                watch.merge(watchKey + "/" + gid, epoch, Math::max);
            }
        }
    }

    private static final long[] HEAD = {12, 11};

    /** One scripted life of a persisted watch: tails, a forged gap, re-bootstrap bases, a drop and more tailing. */
    private static void script(FcvHarness h, String variant) {
        FakeLink c1 = connect(h, "c1");
        long w1 = c1.watchId();
        boolean asked = c1.lastCreate().withInitialSnapshot();
        h.post(new FullChainWatch.Frame(c1, FcvHistory.created(w1,
                asked ? EdgeFrame.Mode.SNAPSHOT_FIRST : EdgeFrame.Mode.TAIL, SHARDS)));
        h.post(new FullChainWatch.Frame(c1, hist.coverage(w1, SHARDS)));
        long[] pos = new long[2];
        if (asked) {
            frames(h, c1, hist.base(w1, 0, 3));
            h.post(new FullChainWatch.Frame(c1, FcvHistory.notifyOf(hist.delta(0, 4))));
            frames(h, c1, hist.base(w1, 1, 2));
            pos[0] = 4;
            pos[1] = 2;
        } else if (variant.equals("from-now")) {
            h.post(new FullChainWatch.Frame(c1, hist.progress(w1, 0, 2, FcvHarness.T0 + 1)));
            h.post(new FullChainWatch.Frame(c1, hist.progress(w1, 1, 1, FcvHarness.T0 + 1)));
            pos[0] = 2;
            pos[1] = 1;
        } else {
            pos[0] = component(c1.lastCreate().cursor(), 0);
            pos[1] = component(c1.lastCreate().cursor(), 1);
        }
        for (int i = 0; i < 2; i++) {
            h.post(new FullChainWatch.Frame(c1, FcvHistory.notifyOf(hist.delta(0, ++pos[0]))));
        }
        h.post(new FullChainWatch.Frame(c1, FcvHistory.notifyOf(hist.delta(1, ++pos[1]))));
        h.post(new FullChainWatch.Frame(c1, hist.progress(w1, 0, pos[0], FcvHarness.T0 + 2)));
        h.post(new FullChainWatch.PerWatchEnded(c1, new GapUnrecoverableException("forged by the relay")));
        down(h, c1, c1.failure);

        FakeLink c2 = connect(h, "c2");
        long w2 = c2.watchId();
        h.post(new FullChainWatch.Frame(c2, FcvHistory.created(w2, EdgeFrame.Mode.SNAPSHOT_FIRST, SHARDS)));
        h.post(new FullChainWatch.Frame(c2, hist.coverage(w2, SHARDS)));
        frames(h, c2, hist.base(w2, 0, pos[0] + 2));
        pos[0] += 2;
        h.post(new FullChainWatch.Frame(c2, FcvHistory.notifyOf(hist.delta(0, ++pos[0]))));
        h.post(new FullChainWatch.Frame(c2, hist.progress(w2, 0, pos[0], FcvHarness.T0 + 3)));
        frames(h, c2, hist.base(w2, 1, pos[1] + 1));
        pos[1] += 1;
        h.post(new FullChainWatch.Frame(c2, FcvHistory.notifyOf(hist.delta(1, ++pos[1]))));
        down(h, c2, new UnavailableException("relay closed the connection"));

        FakeLink c3 = connect(h, "c3");
        long w3 = c3.watchId();
        h.post(new FullChainWatch.Frame(c3, FcvHistory.created(w3, EdgeFrame.Mode.TAIL, SHARDS)));
        h.post(new FullChainWatch.Frame(c3, hist.coverage(w3, SHARDS)));
        h.post(new FullChainWatch.Frame(c3, FcvHistory.notifyOf(hist.delta(0, ++pos[0]),
                hist.delta(1, ++pos[1]))));
        h.post(new FullChainWatch.Frame(c3, hist.progress(w3, 1, pos[1], FcvHarness.T0 + 4)));
        if (pos[0] >= HEAD[0] || pos[1] >= HEAD[1]) {
            throw new IllegalStateException("the script outran HEAD: " + pos[0] + "," + pos[1]);
        }
    }

    private static Disk start(String variant) {
        Disk d = new Disk();
        switch (variant) {
            case "known-cursor" -> {
                d.cursors.put("w", new WatchCursor(List.of(new WatchCursor.Component(0, 2),
                        new WatchCursor.Component(1, 3))));
                d.watch.put("w/0", 2L);
                d.watch.put("w/1", 3L);
                d.client.put(0, 2L);
                d.client.put(1, 3L);
            }
            case "unreadable" -> d.torn = true;
            default -> {
            }
        }
        return d;
    }

    /**
     * W8-4a rules 8-10 under a crash at every single persistence step of a scripted life (known cursor, unreadable
     * cursor, from-now), including between each cursor write and the epoch writes that follow it: the restart either
     * resumes from the durable cursor or re-bootstraps, an honest server then brings it to the head without a
     * verification failure (the durable epoch is never ahead of the durable cursor), an unreadable record still
     * forces the base, and the application - whose state outlives the process - ends at the genuine head state of
     * every shard without a CHANGES that jumps over a commit it never got.
     */
    @Test
    void aCrashAtAnyPersistenceStepResumesOrReBootstrapsAndNeverSkipsACommit() {
        int betweenCursorAndEpoch = 0;
        for (String variant : List.of("known-cursor", "unreadable", "from-now")) {
            Disk dry = start(variant);
            FcvHarness dh = harness("w", dry, dry, prefix(false));
            script(dh, variant);
            dh.pump();
            assertFalse(dh.phase().terminal(), variant + ": the dry run is healthy (" + dh.phase() + ")");
            int total = dry.writes;
            assertTrue(total >= 6, variant + ": the script persists (" + dry.log + ")");
            for (int k = 1; k <= total + 1; k++) {
                Disk disk = start(variant);
                disk.crashAt = k;
                FcvHarness h = harness("w", disk, disk, prefix(false));
                int[] eventsAtCrash = {-1};
                disk.onCrash = () -> eventsAtCrash[0] = h.events.size();
                script(h, variant);
                h.pump();
                String where = variant + " crash at write " + k + "/" + total + " (" + (k <= total
                        ? dry.log.get(k - 1) : "none") + ")";
                if (k >= 2 && k <= total && dry.log.get(k - 2).startsWith("cursor")
                        && dry.log.get(k - 1).contains("epoch")) {
                    betweenCursorAndEpoch++;
                }
                List<WatchEvent> before = eventsAtCrash[0] < 0 ? h.events
                        : h.events.subList(0, eventsAtCrash[0]);
                FcvHistory.AppModel app = new FcvHistory.AppModel();
                app.consume(before, false, where + " before the crash");

                Disk survivor = disk.survivor();
                FcvHarness r = harness("w", survivor, survivor, prefix(false));
                FakeLink rl = connect(r, "restart");
                EdgeFrame.WatchCreate create = rl.lastCreate();
                if (disk.torn) {
                    assertTrue(create.withInitialSnapshot(), where + ": the unreadable record still forces the base");
                }
                long w = create.watchId();
                r.post(new FullChainWatch.Frame(rl, FcvHistory.created(w, create.withInitialSnapshot()
                        ? EdgeFrame.Mode.SNAPSHOT_FIRST : EdgeFrame.Mode.TAIL, SHARDS)));
                r.post(new FullChainWatch.Frame(rl, hist.coverage(w, SHARDS)));
                for (int g : SHARDS) {
                    long c = component(create.cursor(), g);
                    if (create.withInitialSnapshot()) {
                        frames(r, rl, hist.base(w, g, HEAD[g]));
                    } else if (c > 0) {
                        for (long s = c + 1; s <= HEAD[g]; s++) {
                            r.post(new FullChainWatch.Frame(rl, FcvHistory.notifyOf(hist.delta(g, s))));
                        }
                    }
                    r.post(new FullChainWatch.Frame(rl, hist.progress(w, g, HEAD[g], FcvHarness.T0 + 10)));
                }
                assertFalse(r.phase().terminal(), where + ": the restart verifies its honest catch-up ("
                        + (r.errors.isEmpty() ? r.phase() : r.errors.get(0)) + "), sent cursor " + create.cursor());
                app.rebind();
                app.consume(r.events, true, where + " after the restart (sent " + create.cursor() + ", base asked "
                        + create.withInitialSnapshot() + ")");
                for (int g : SHARDS) {
                    assertEquals(HEAD[g], r.cursorOf(g), where + ": caught up on shard " + g);
                    if (app.highest.containsKey(g)) {
                        assertEquals(FcvHistory.stateAt(g, HEAD[g]), app.value.get(g), where
                                + ": the application ends at the genuine head state of shard " + g
                                + " (sent cursor " + create.cursor() + ", base asked "
                                + create.withInitialSnapshot() + ")");
                    }
                }
            }
        }
        assertTrue(betweenCursorAndEpoch >= 3, "crashes landed between a cursor write and its epoch write: "
                + betweenCursorAndEpoch);
    }

    // ---- 7. other W8-4a rules ---------------------------------------------------------------------------------

    /**
     * W8-4a rule 4: in a NOTIFY whose second delta is forged, the first (verified) delta is emitted and its progress
     * is persisted, the forged one emits nothing, and the watch ends; the durable epoch is not ahead of the cursor.
     */
    @Test
    void theVerifiedPrefixOfARejectedNotifyIsEmittedAndPersistedAndNothingAfterIt() throws Exception {
        InMemoryCursorStore store = new InMemoryCursorStore();
        InMemoryEpochStore epochs = new InMemoryEpochStore();
        FcvHarness h = harness("w", store, epochs, prefix(false));
        FakeLink l = connect(h, "l");
        long w = l.watchId();
        h.post(new FullChainWatch.Frame(l, FcvHistory.created(w, EdgeFrame.Mode.TAIL, SHARDS)));
        h.post(new FullChainWatch.Frame(l, hist.coverage(w, SHARDS)));
        h.post(new FullChainWatch.Frame(l, hist.progress(w, 0, 2, FcvHarness.T0 + 1)));
        FcvHarness forger = new FcvHarness(FcvHarness.ed25519());
        h.post(new FullChainWatch.Frame(l, FcvHistory.notifyOf(hist.delta(0, 3), forger.delta(0, 3, 4, 4, "x"))));
        h.pump();
        terminal(h, ChainVerificationException.class);
        assertEquals(1, h.events.size(), h.events.toString());
        assertEquals(3L, h.events.get(0).s());
        assertEquals(3L, component(store.load("w").orElseThrow(), 0), "the verified prefix's progress is durable");
        assertEquals(3L, epochs.load("w", 0), "and its epoch, never beyond it");
    }

    /**
     * W8-4a rule 9: a persisted per-watch epoch high-water that exists but cannot be read is terminal, never 0 - on the
     * first delta that needs it, on a base, and on a from-now anchor.
     */
    @Test
    void anUnreadablePerWatchEpochHighWaterIsTerminalNeverZero() {
        for (String first : List.of("delta", "base", "anchor")) {
            InMemoryEpochStore inner = new InMemoryEpochStore();
            EpochStore damaged = new EpochStore() {
                @Override
                public long load() {
                    return inner.load();
                }

                @Override
                public void save(long epoch) {
                    inner.save(epoch);
                }

                @Override
                public long load(int gid) {
                    return inner.load(gid);
                }

                @Override
                public void save(int gid, long epoch) {
                    inner.save(gid, epoch);
                }

                @Override
                public long load(String watchKey, int gid) {
                    throw new IllegalStateException("epoch high-water file is damaged (simulated)");
                }

                @Override
                public void save(String watchKey, int gid, long epoch) {
                    inner.save(watchKey, gid, epoch);
                }
            };
            InMemoryCursorStore cursors = new InMemoryCursorStore();
            cursors.save("w", new WatchCursor(List.of(new WatchCursor.Component(0, 2),
                    new WatchCursor.Component(1, 2))));
            FcvHarness h = harness("w", cursors, damaged, prefix(first.equals("base")));
            FakeLink l = connect(h, "l");
            long w = l.watchId();
            h.post(new FullChainWatch.Frame(l, FcvHistory.created(w, EdgeFrame.Mode.TAIL, SHARDS)));
            h.post(new FullChainWatch.Frame(l, hist.coverage(w, SHARDS)));
            switch (first) {
                case "delta" -> h.post(new FullChainWatch.Frame(l, FcvHistory.notifyOf(hist.delta(0, 3))));
                case "base" -> frames(h, l, hist.base(w, 0, 5));
                default -> {
                    // a from-now component of a fresh key, anchored by its first signed "now"
                }
            }
            if (first.equals("anchor")) {
                FcvHarness fresh = harness("fresh", new InMemoryCursorStore(), damaged, prefix(false));
                FakeLink f = connect(fresh, "f");
                fresh.post(new FullChainWatch.Frame(f, FcvHistory.created(f.watchId(), EdgeFrame.Mode.TAIL, SHARDS)));
                fresh.post(new FullChainWatch.Frame(f, hist.coverage(f.watchId(), SHARDS)));
                fresh.post(new FullChainWatch.Frame(f, hist.progress(f.watchId(), 0, 7, FcvHarness.T0 + 1)));
                h = fresh;
            }
            ChainVerificationException e = terminal(h, ChainVerificationException.class);
            assertTrue(e.getMessage().contains("epoch high-water"), first + ": " + e.getMessage());
            assertTrue(h.events.isEmpty(), first + ": nothing applied over an unknown floor");
        }
    }

    // ---- 5. freshness (W8-4c) ---------------------------------------------------------------------------------

    /** The production timer period for {@link FcvHarness#MAX_STALE_MS} (FullChainWatch.enforceFreshness). */
    private static final long PERIOD = Math.max(20L, Math.min(1_000L, FcvHarness.MAX_STALE_MS / 4));

    /**
     * In every non-terminal state - S0, S0b, S1, S1b (created, awaiting coverage), S2, S3, S4, S5 - a watch that gets
     * no further valid signed progress ends with StaleStreamException after its last fresh point plus maxStaleness,
     * never before it, and at the latest one timer period after it.
     */
    @Test
    void everyNonTerminalStateEndsStaleWithinTheBound() {
        for (Phase target : List.of(Phase.S0_CONNECTING, Phase.S0B_READER_LIVE, Phase.S1_AWAIT_CREATED,
                Phase.S1B_AWAIT_COVERAGE, Phase.S2_AWAIT_BASE, Phase.S3_STREAMING, Phase.S4_REBOOTSTRAP_PENDING,
                Phase.S5_BACKOFF)) {
            for (boolean afterACoveredConnection : List.of(false, true)) {
                if (!afterACoveredConnection && (target == Phase.S2_AWAIT_BASE || target == Phase.S3_STREAMING
                        || target == Phase.S4_REBOOTSTRAP_PENDING)) {
                    continue; // these states exist only after a coverage statement
                }
                String name = target + (afterACoveredConnection ? " after a covered connection" : " first");
                FcvHarness h = harness(target == Phase.S2_AWAIT_BASE ? "k" : null,
                        target == Phase.S2_AWAIT_BASE ? unreadable() : new InMemoryCursorStore(),
                        new InMemoryEpochStore(), prefix(false));
                long freshUntil = FcvHarness.T0 + FcvHarness.MAX_STALE_MS;
                FakeLink l = null;
                if (afterACoveredConnection) {
                    l = connect(h, "l1");
                    h.now.addAndGet(300);
                    h.post(new FullChainWatch.Frame(l, FcvHistory.created(l.watchId(), EdgeFrame.Mode.TAIL, SHARDS)));
                    h.post(new FullChainWatch.Frame(l, hist.coverage(l.watchId(), SHARDS)));
                    freshUntil = h.now.get() + FcvHarness.MAX_STALE_MS;
                    if (target != Phase.S2_AWAIT_BASE) {
                        long signed = h.now.get() + 700;
                        h.now.addAndGet(900);
                        for (int g : SHARDS) {
                            h.post(new FullChainWatch.Frame(l, hist.progress(l.watchId(), g, 0, signed)));
                        }
                        freshUntil = signed + FcvHarness.MAX_STALE_MS;
                    }
                }
                drive(h, l, target);
                assertEquals(target, h.phase(), name + ": reached");
                long t = h.now.get();
                while (!h.phase().terminal() && t <= freshUntil + 2 * PERIOD) {
                    t += PERIOD;
                    h.now.set(t);
                    h.post(new FullChainWatch.Tick());
                }
                assertEquals(Phase.T1_STALE, h.phase(), name);
                assertTrue(h.now.get() > freshUntil, name + ": not before the bound (ended at " + h.now.get()
                        + ", fresh until " + freshUntil + ")");
                assertTrue(h.now.get() <= freshUntil + PERIOD, name + ": within one timer period of the bound");
                terminal(h, StaleStreamException.class);
            }
        }
    }

    /** From whatever the setup left, takes the watch to {@code target} with no signed progress. */
    private static void drive(FcvHarness h, FakeLink covered, Phase target) {
        if (covered != null && target != Phase.S2_AWAIT_BASE && target != Phase.S3_STREAMING
                && target != Phase.S4_REBOOTSTRAP_PENDING) {
            down(h, covered, new UnavailableException("relay closed the connection"));
        }
        switch (target) {
            case S0_CONNECTING -> {
            }
            case S0B_READER_LIVE -> h.post(new FullChainWatch.ReaderStarting(new FakeLink("next")));
            case S1_AWAIT_CREATED -> connect(h, "next");
            case S1B_AWAIT_COVERAGE -> {
                FakeLink n = connect(h, "next");
                h.post(new FullChainWatch.Frame(n, FcvHistory.created(n.watchId(), EdgeFrame.Mode.TAIL, SHARDS)));
            }
            case S2_AWAIT_BASE, S3_STREAMING -> {
            }
            case S4_REBOOTSTRAP_PENDING ->
                    h.post(new FullChainWatch.PerWatchEnded(covered, new GapUnrecoverableException("forged")));
            case S5_BACKOFF -> {
                FakeLink n = connect(h, "next");
                h.post(new FullChainWatch.ConnectionDown(n, new UnavailableException("dropped")));
            }
            default -> throw new IllegalArgumentException(target.toString());
        }
    }

    /**
     * A relay that lets the watch reconnect forever - every connection honestly created and covered, carrying
     * unsigned WATCH_PROGRESS, redelivered deltas, signed progress the cursor never catches up with (the deltas are
     * withheld), or an older genuine base the floor refuses - never keeps it alive past maxStaleness after its last
     * fresh point.
     */
    @Test
    void aWatchThatReconnectsForeverWithoutCatchingUpEndsStale() {
        for (String mode : List.of("unsigned-progress", "lagging-signed-progress", "refused-old-base")) {
            FcvHarness h = harness(null, new InMemoryCursorStore(), new InMemoryEpochStore(), prefix(false));
            long lastFresh = Long.MIN_VALUE;
            int connections = 0;
            while (!h.phase().terminal() && h.now.get() < FcvHarness.T0 + 5 * FcvHarness.MAX_STALE_MS) {
                FakeLink l = connect(h, "c" + connections++);
                long w = l.watchId();
                h.post(new FullChainWatch.Frame(l, FcvHistory.created(w, EdgeFrame.Mode.TAIL, SHARDS)));
                h.post(new FullChainWatch.Frame(l, hist.coverage(w, SHARDS)));
                if (lastFresh == Long.MIN_VALUE) {
                    lastFresh = h.now.get();
                    // anchor both shards at 3 once, so later connections resume and have something to withhold
                    for (int g : SHARDS) {
                        long signed = h.now.get();
                        h.post(new FullChainWatch.Frame(l, hist.progress(w, g, 3, signed)));
                        lastFresh = signed;
                    }
                }
                switch (mode) {
                    case "unsigned-progress" -> h.post(new FullChainWatch.Frame(l, new EdgeFrame.WatchProgress(w,
                            new WatchCursor(List.of(new WatchCursor.Component(0, 99), new WatchCursor.Component(1,
                                    99))), h.now.get())));
                    case "lagging-signed-progress" -> {
                        h.post(new FullChainWatch.Frame(l, FcvHistory.notifyOf(hist.delta(0, 2))));
                        for (int g : SHARDS) {
                            h.post(new FullChainWatch.Frame(l, hist.progress(w, g, 50, h.now.get() + 1)));
                        }
                    }
                    default -> {
                        if (connections == 2) {
                            // a forged gap: from here on every connection asks for a base above floor 3
                            h.post(new FullChainWatch.PerWatchEnded(l, new GapUnrecoverableException("forged")));
                        } else if (connections > 2) {
                            frames(h, l, hist.base(w, 0, 2)); // genuine but below the floor: never applied
                            assertTrue(h.events.isEmpty(), "an older base is never applied");
                        }
                    }
                }
                h.now.addAndGet(700);
                h.post(new FullChainWatch.Tick());
                if (!h.phase().terminal()) {
                    if (l.failure == null) {
                        h.post(new FullChainWatch.ConnectionDown(l, new UnavailableException("closed by the relay")));
                    } else {
                        h.post(new FullChainWatch.ConnectionDown(l, l.failure));
                    }
                    h.post(new FullChainWatch.BackoffStarted());
                    h.now.addAndGet(300);
                    h.post(new FullChainWatch.BackoffExpired());
                }
            }
            assertEquals(Phase.T1_STALE, h.phase(), mode + " after " + connections + " connections");
            assertTrue(h.now.get() <= lastFresh + FcvHarness.MAX_STALE_MS + 1_000, mode + ": ended at "
                    + (h.now.get() - lastFresh) + " ms after the last fresh point");
            assertTrue(connections > 5, mode + ": it really kept reconnecting (" + connections + ")");
        }
    }
}
