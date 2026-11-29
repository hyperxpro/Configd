package io.configd.client.edge.session;

import io.configd.client.ConfigdException;
import io.configd.client.CursorStore;
import io.configd.client.GapUnrecoverableException;
import io.configd.client.HostileServerLimits;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.InMemoryEpochStore;
import io.configd.client.UnavailableException;
import io.configd.client.edge.WatchEvent;
import io.configd.client.edge.WatchTarget;
import io.configd.client.edge.session.FcvHarness.FakeLink;
import io.configd.client.edge.session.FullChainWatch.Phase;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.WatchCursor;
import io.configd.store.HamtMap;
import io.configd.store.VersionedValue;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Round-5 verification FINDINGS on the full_chain_verify watch: each test states a guarantee of RFC 02 (W6-1,
 * W8-4a rules 9-10, W8-4, W5-10) or of the review brief (bounded client resources under relay-controlled frames) and
 * FAILS on the reviewed tip ({@code fix/fcv-state-machine} a21c26d). They are kept failing on purpose, as
 * executable findings; each message says what was observed. Tagged {@code verify5-finding}.
 */
@Tag("verify5-finding")
class FullChainWatchFindingsTest {

    private static final int[] SHARDS = {0, 1};
    private static KeyPair key;
    private static FcvHistory hist;

    @BeforeAll
    static void keys() throws Exception {
        key = FcvHarness.ed25519();
        hist = new FcvHistory(key);
    }

    private static WatchTarget prefix() {
        return WatchTarget.prefix(FcvHistory.PREFIX).with(WatchTarget.Flag.FULL_CHAIN_VERIFY);
    }

    private static FakeLink connect(FcvHarness h, String name) {
        FakeLink link = new FakeLink(name);
        h.post(new FullChainWatch.ReaderStarting(link));
        h.post(new FullChainWatch.ConnectionUp(link));
        return link;
    }

    private static void down(FcvHarness h, FakeLink link, ConfigdException why) {
        h.post(new FullChainWatch.ConnectionDown(link, why));
        h.post(new FullChainWatch.BackoffStarted());
        h.post(new FullChainWatch.BackoffExpired());
    }

    private static void frame(FcvHarness h, FakeLink l, EdgeFrame f) {
        h.post(new FullChainWatch.Frame(l, f));
    }

    private static long component(WatchCursor c, int gid) {
        return c.components().stream().filter(x -> x.gid() == gid).mapToLong(WatchCursor.Component::s)
                .findFirst().orElse(0L);
    }

    /**
     * FINDING (W6-1 / W8-4 "no skip goes undetected"): a covered shard whose signed position is 0 - it has never been
     * written; the serving node signs latestSeq 0 and the watch counts it current at 0 - is held in the cursor as 0,
     * which on the wire means "from now" (W3-4). Commits 1 and 2 land on it; the relay withholds the NOTIFY that
     * carries commit 1 and closes the connection (a plain connection reset with the frame in flight does the same).
     * The reconnect sends component 0 without with_initial_snapshot, the honest server tails that shard from its
     * frontier, and the next signed "now" anchors it at 2: the application never learns of commits 1 and 2 and the
     * watch is healthy.
     */
    @Test
    void aShardSignedCurrentAtZeroIsResumedFromNowAndItsFirstCommitsAreSkipped() {
        FcvHarness h = new FcvHarness(key, null, new InMemoryCursorStore(), new InMemoryEpochStore(),
                HostileServerLimits.defaults(), prefix(), null, Long.MAX_VALUE);
        FakeLink c1 = connect(h, "c1");
        long w1 = c1.watchId();
        frame(h, c1, FcvHistory.created(w1, EdgeFrame.Mode.TAIL, SHARDS));
        frame(h, c1, hist.coverage(w1, SHARDS));
        frame(h, c1, hist.progress(w1, 0, 0, FcvHarness.T0 + 1)); // shard 0: signed current at 0 (never written)
        frame(h, c1, hist.progress(w1, 1, 3, FcvHarness.T0 + 1)); // shard 1: anchored at 3
        assertEquals(Phase.S3_STREAMING, h.phase());
        // Commits 1 and 2 land on shard 0. The relay withholds NOTIFY(seq 1) and closes the connection.
        long head0 = 2;
        down(h, c1, new UnavailableException("edge connection closed by server"));

        FakeLink c2 = connect(h, "c2");
        EdgeFrame.WatchCreate create = c2.lastCreate();
        long w2 = create.watchId();
        long sent0 = component(create.cursor(), 0);
        // The honest server's answer to exactly what the client asked for (FanOutConnectionDriver.coreCursorFor).
        frame(h, c2, FcvHistory.created(w2, create.withInitialSnapshot() ? EdgeFrame.Mode.SNAPSHOT_FIRST
                : EdgeFrame.Mode.TAIL, SHARDS));
        frame(h, c2, hist.coverage(w2, SHARDS));
        if (create.withInitialSnapshot()) {
            hist.base(w2, 0, head0).forEach(f -> frame(h, c2, f));
            hist.base(w2, 1, 3).forEach(f -> frame(h, c2, f));
        } else if (sent0 > 0) {
            for (long s = sent0 + 1; s <= head0; s++) {
                frame(h, c2, FcvHistory.notifyOf(hist.delta(0, s)));
            }
        } // component 0 without the flag: TAIL from the frontier, nothing before it is sent
        frame(h, c2, hist.progress(w2, 0, head0, FcvHarness.T0 + 2));
        frame(h, c2, hist.progress(w2, 1, 3, FcvHarness.T0 + 2));

        FcvHistory.AppModel app = new FcvHistory.AppModel();
        app.consume(h.events, false, "after the reconnect");
        boolean healthy = !h.phase().terminal();
        assertTrue(!healthy || FcvHistory.stateAt(0, head0).equals(app.value.getOrDefault(0, Optional.empty()))
                        && app.highest.containsKey(0),
                "shard 0 was signed current at 0, then commits 1.." + head0 + " were never delivered (no CHANGES, no "
                        + "BASE): the reconnect sent component " + sent0 + " with with_initial_snapshot="
                        + create.withInitialSnapshot() + ", the server tailed from its frontier, the watch is "
                        + h.phase() + " at cursor " + h.cursorOf(0) + " and the application holds "
                        + app.value.get(0) + " for shard 0 instead of " + FcvHistory.stateAt(0, head0)
                        + "; events " + h.events);
    }

    /**
     * FINDING (W8-4a rule 10 applied to the public cursor): while a forced re-bootstrap is pending, the driver
     * persists the owed shard at max(cursor, floor) - never 0 - because a 0 reads back as from-now. The cursor it
     * publishes to the application ({@code Watch.cursor()}) is the raw cleared cursor, 0. An application that
     * checkpoints that cursor and later resumes with {@code WatchOptions.resume(cursor)} creates a from-now watch
     * with no base request and silently skips every commit after the position it held (here 6).
     */
    @Test
    void thePublishedCursorFallsToFromNowWhileAReBootstrapIsPending() {
        FcvHarness h = new FcvHarness(key, null, new InMemoryCursorStore(), new InMemoryEpochStore(),
                HostileServerLimits.defaults(), prefix(), null, Long.MAX_VALUE);
        FakeLink c1 = connect(h, "c1");
        long w1 = c1.watchId();
        frame(h, c1, FcvHistory.created(w1, EdgeFrame.Mode.TAIL, SHARDS));
        frame(h, c1, hist.coverage(w1, SHARDS));
        frame(h, c1, hist.progress(w1, 0, 5, FcvHarness.T0 + 1));
        frame(h, c1, hist.progress(w1, 1, 2, FcvHarness.T0 + 1));
        frame(h, c1, FcvHistory.notifyOf(hist.delta(0, 6)));
        assertEquals(6L, h.cursorOf(0), "the application was handed shard 0 up to 6");
        h.post(new FullChainWatch.PerWatchEnded(c1, new GapUnrecoverableException("forged by the relay")));
        down(h, c1, c1.failure);
        FakeLink c2 = connect(h, "c2");
        frame(h, c2, FcvHistory.created(c2.watchId(), EdgeFrame.Mode.SNAPSHOT_FIRST, SHARDS));
        frame(h, c2, hist.coverage(c2.watchId(), SHARDS));
        assertEquals(Phase.S2_AWAIT_BASE, h.phase());
        WatchCursor published = h.watch.cursorVector();

        // What an application that checkpointed Watch.cursor() does on its next start.
        FcvHarness.ManualExecutor exec = new FcvHarness.ManualExecutor();
        FullChainWatch resumed = new FullChainWatch(prefix(),
                SignedChainVerifier.verifying(key.getPublic(), new InMemoryEpochStore()),
                HostileServerLimits.defaults(), new InMemoryCursorStore(), null, Optional.of(published), exec,
                () -> 9L);
        FakeLink r = new FakeLink("resume");
        resumed.post(new FullChainWatch.ReaderStarting(r));
        resumed.post(new FullChainWatch.ConnectionUp(r));
        exec.runAll();
        EdgeFrame.WatchCreate create = r.lastCreate();
        assertTrue(component(published, 0) >= 6 && component(create.cursor(), 0) >= 6
                        || create.withInitialSnapshot(),
                "Watch.cursor() during the pending re-bootstrap is " + published.components() + " (shard 0 was at 6,"
                        + " its floor is 6); resuming from it sends " + create.cursor().components()
                        + " with with_initial_snapshot=" + create.withInitialSnapshot()
                        + ": a from-now resume that skips every commit after 6");
    }

    /**
     * FINDING (W6-1 at-least-once / W5-10a "the application's state can outlive the driver"): the cursor is
     * persisted as soon as a delta verifies, on the persistence lane, independently of whether the application has
     * received the event. A subscriber that has not yet requested it (Flow backpressure) or a slow onNext leaves the
     * event in the delivery buffer while its position is already durable; a crash there resumes after it and the
     * application never sees that commit.
     */
    @Test
    void theCursorIsDurableBeforeTheApplicationHasTheEvent() {
        InMemoryCursorStore store = new InMemoryCursorStore();
        FcvHarness h = new FcvHarness(key, "w", store, new InMemoryEpochStore(), HostileServerLimits.defaults(),
                prefix(), null, 0L); // the subscriber has requested nothing yet
        FakeLink c1 = connect(h, "c1");
        long w = c1.watchId();
        frame(h, c1, FcvHistory.created(w, EdgeFrame.Mode.TAIL, SHARDS));
        frame(h, c1, hist.coverage(w, SHARDS));
        frame(h, c1, hist.progress(w, 0, 2, FcvHarness.T0 + 1));
        frame(h, c1, hist.progress(w, 1, 1, FcvHarness.T0 + 1));
        frame(h, c1, FcvHistory.notifyOf(hist.delta(0, 3)));
        h.pump();
        long durable = component(store.load("w").orElseThrow(), 0);
        assertTrue(h.events.isEmpty(), "precondition: the application has not received commit 3");
        assertTrue(durable < 3, "the persisted cursor already says shard 0 is at " + durable + " while commit 3 is "
                + "still in the delivery buffer (backlog " + (h.watch.wantsMoreFrames() ? "<" : ">=") + " cap): a "
                + "crash now resumes after commit 3 and the application never receives it");
    }

    // ---- bounded resources ----------------------------------------------------------------------------------

    /** A connection whose CURSOR_ACK writes block, as a socket write does when the relay stops reading. */
    private static final class BlockingLink implements WatchLink {
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger blockedAcks = new AtomicInteger();
        final List<EdgeFrame> sent = new CopyOnWriteArrayList<>();
        final CompletableFuture<Void> closed = new CompletableFuture<>();
        final boolean blockAcks;

        BlockingLink(boolean blockAcks) {
            this.blockAcks = blockAcks;
        }

        @Override
        public void send(EdgeFrame frame, byte version) throws IOException {
            if (blockAcks && frame instanceof EdgeFrame.CursorAck) {
                blockedAcks.incrementAndGet();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted");
                }
            }
            sent.add(frame);
        }

        @Override
        public void fail(ConfigdException error) {
            closed.completeExceptionally(error);
            release.countDown();
        }

        @Override
        public void armIdleDeadline() {
        }

        @Override
        public void pinVersion(byte version) {
        }

        @Override
        public void wakeReader() {
        }

        @Override
        public CompletableFuture<Void> closedFuture() {
            return closed;
        }
    }

    /** A cursor store whose first write never completes (a stalled disk or a hung network file system). */
    private static final class StalledStore implements CursorStore {
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger saves = new AtomicInteger();

        @Override
        public void save(String k, WatchCursor cursor) {
            saves.incrementAndGet();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public Optional<WatchCursor> load(String k) {
            return Optional.empty();
        }
    }

    private static int pending(FullChainWatch watch, String lane) throws Exception {
        Field f = FullChainWatch.class.getDeclaredField(lane);
        f.setAccessible(true);
        Object serial = f.get(watch);
        Field tasks = SerialLane.class.getDeclaredField("tasks");
        tasks.setAccessible(true);
        return ((Collection<?>) tasks.get(serial)).size();
    }

    /**
     * Drives {@code n} genuine single-delta NOTIFY frames through a watch on real threads, as the reader would while
     * {@link FullChainWatch#wantsMoreFrames} lets it, and returns the watch for inspection.
     */
    private static FullChainWatch stream(ExecutorService pool, WatchLink link, CursorStore store, String cursorKey,
                                         int n) throws Exception {
        FullChainWatch watch = new FullChainWatch(prefix(),
                SignedChainVerifier.verifying(key.getPublic(), new InMemoryEpochStore()),
                HostileServerLimits.defaults(), store, cursorKey, Optional.empty(), pool, () -> 77L);
        watch.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(WatchEvent item) {
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onComplete() {
            }
        });
        watch.post(new FullChainWatch.Arm(600_000, System::currentTimeMillis));
        watch.post(new FullChainWatch.ReaderStarting(link));
        watch.post(new FullChainWatch.ConnectionUp(link));
        watch.post(new FullChainWatch.Frame(link, FcvHistory.created(77L, EdgeFrame.Mode.TAIL, 0)));
        watch.post(new FullChainWatch.Frame(link, hist.coverage(77L, 0)));
        List<EdgeFrame> frames = new ArrayList<>(n);
        for (int s = 1; s <= n; s++) {
            frames.add(FcvHistory.notifyOf(hist.delta(0, s)));
        }
        for (EdgeFrame f : frames) {
            // The reader parks exactly here (EdgeConnection.runReader) and is woken once the backlog drains.
            long parkedUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!watch.wantsMoreFrames()) {
                if (System.nanoTime() > parkedUntil) {
                    return watch; // parked for good: the client stopped reading, which is the bound
                }
                Thread.sleep(2);
            }
            if (watch.isEnded()) {
                fail("the watch ended: " + watch.phase());
            }
            watch.post(new FullChainWatch.Frame(link, f));
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        while (watch.cursorVector().components().stream().noneMatch(c -> c.s() == n)
                && System.nanoTime() < deadline && !watch.isEnded()) {
            Thread.sleep(10);
        }
        return watch;
    }

    /**
     * FINDING (bounded resources): once a socket write blocks - the relay simply stops reading the client's side -
     * every advancing NOTIFY still queues one more CURSOR_ACK task on the outbound lane, and the outbound lane does not
     * feed {@code wantsMoreFrames}, so the reader is never parked and the queue grows with every genuine frame the
     * relay forwards, while the watch stays healthy (signed progress keeps arriving). There is no write timeout on
     * {@code EdgeConnection.send}.
     */
    @Test
    void aBlockedSocketWriteGrowsTheOutboundLaneWithoutBound() throws Exception {
        ExecutorService pool = Executors.newCachedThreadPool(daemon());
        BlockingLink link = new BlockingLink(true);
        try {
            int n = FullChainWatch.BACKLOG_CAP + 1024;
            FullChainWatch watch = stream(pool, link, new InMemoryCursorStore(), null, n);
            int queued = pending(watch, "outbound");
            assertTrue(!watch.wantsMoreFrames() || queued <= FullChainWatch.BACKLOG_CAP,
                    "with the socket write blocked, " + queued + " CURSOR_ACK writes are queued on the outbound lane "
                            + "after " + n + " frames and the reader is still asked for more (wantsMoreFrames="
                            + watch.wantsMoreFrames() + ", phase " + watch.phase() + ")");
        } finally {
            link.release.countDown();
            pool.shutdownNow();
        }
    }

    /**
     * FINDING (bounded resources): a cursor store that stalls (fsync on a saturated or hung disk) holds the
     * persistence lane, and every advancing frame queues another cursor-plus-epoch write behind it. The persistence
     * lane does not feed {@code wantsMoreFrames} either, so the relay (or just a fast stream) grows it without bound.
     */
    @Test
    void aStalledCursorStoreGrowsThePersistenceLaneWithoutBound() throws Exception {
        ExecutorService pool = Executors.newCachedThreadPool(daemon());
        StalledStore store = new StalledStore();
        BlockingLink link = new BlockingLink(false);
        try {
            int n = FullChainWatch.BACKLOG_CAP + 1024;
            FullChainWatch watch = stream(pool, link, store, "w", n);
            int queued = pending(watch, "persistence");
            assertTrue(!watch.wantsMoreFrames() || queued <= FullChainWatch.BACKLOG_CAP,
                    "with the first cursor write stalled, " + queued + " writes are queued on the persistence lane "
                            + "after " + n + " frames and the reader is still asked for more (wantsMoreFrames="
                            + watch.wantsMoreFrames() + ", phase " + watch.phase() + ")");
        } finally {
            store.release.countDown();
            pool.shutdownNow();
        }
    }

    /**
     * FINDING (bounded resources, W5-10 "bound the bytes it holds"): the delivery backlog is capped at
     * {@code BACKLOG_CAP} events, not bytes, and a genuine base whose seq equals the live cursor is accepted and
     * re-delivered every time it arrives (it is not "older"; the attestation carries no nonce, so a relay that
     * recorded it once can replay it at will). With the consumer behind, the client then holds BACKLOG_CAP copies of a
     * whole shard: here 4096 x 16 KiB = 64 MiB against a configured snapshot cap of 64 KiB, and with the default cap
     * (512 MiB) the bound is 4096 x 512 MiB.
     */
    @Test
    void aReplayedGenuineBaseMultipliesTheBytesHeldByTheDeliveryBacklog() {
        HostileServerLimits d = HostileServerLimits.defaults();
        long cap = 64 * 1024;
        HostileServerLimits small = new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(),
                d.handshakeTimeoutMs(), d.readIdleDeadlineMs(), cap, d.maxSnapshotChunks());
        FcvHarness h = new FcvHarness(key, null, new InMemoryCursorStore(), new InMemoryEpochStore(), small,
                prefix(), null, 0L); // a consumer that is behind: nothing requested
        FakeLink l = connect(h, "l");
        long w = l.watchId();
        frame(h, l, FcvHistory.created(w, EdgeFrame.Mode.SNAPSHOT_FIRST, 0));
        frame(h, l, hist.coverage(w, 0));
        int valueBytes = 16 * 1024;
        HamtMap<String, VersionedValue> data = HamtMap.<String, VersionedValue>empty()
                .put(FcvHistory.keyOf(0), new VersionedValue(new byte[valueBytes], 4, 0L));
        List<EdgeFrame> base = hist.attestedBase(w, 0, 4, 4, data, 1024 * 1024);
        int replays = 0;
        while (h.watch.wantsMoreFrames() && replays < 2 * FullChainWatch.BACKLOG_CAP && !h.phase().terminal()) {
            base.forEach(f -> frame(h, l, f));
            replays++;
        }
        long held = (long) replays * valueBytes;
        assertTrue(held <= 4 * cap, "the reader was parked only after " + replays + " copies of the same genuine "
                + "base (seq 4 = the live cursor) were queued for the application: " + held + " bytes of values "
                + "held against a snapshot cap of " + cap + " (phase " + h.phase() + ")");
    }

    private static java.util.concurrent.ThreadFactory daemon() {
        return r -> {
            Thread t = new Thread(r, "verify5-lane");
            t.setDaemon(true);
            return t;
        };
    }
}
