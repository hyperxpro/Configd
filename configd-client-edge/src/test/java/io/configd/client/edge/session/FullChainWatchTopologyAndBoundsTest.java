package io.configd.client.edge.session;

import io.configd.client.ChainVerificationException;
import io.configd.client.ConfigdException;
import io.configd.client.HostileServerLimits;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.InMemoryEpochStore;
import io.configd.client.StaleTopologyException;
import io.configd.client.UnavailableException;
import io.configd.client.edge.WatchEvent;
import io.configd.client.edge.WatchTarget;
import io.configd.client.edge.session.FcvHarness.FakeLink;
import io.configd.client.edge.session.FullChainWatch.Phase;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.ErrorCode;
import io.configd.distribution.wire.WatchCursor;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A full_chain_verify watch across a topology change (RFC 02 W3-5, W5-9, W8-4d), and the byte bounds on what it holds
 * for the loop and for the application (W5-10), driven deterministically on the manual harness.
 */
class FullChainWatchTopologyAndBoundsTest {

    private static KeyPair key;

    @BeforeAll
    static void keys() throws Exception {
        key = FcvHarness.ed25519();
    }

    private static StaleTopologyException staleNaming(long epoch) {
        return new StaleTopologyException("stale topology", ErrorCode.STALE_TOPOLOGY, "", epoch);
    }

    /** A from-now watch on {@code c1}, covering shards 0 and 1, with shard 0 anchored at 5 by its first delta. */
    private static FakeLink streamingAtFive(FcvHarness h) throws Exception {
        FakeLink c1 = new FakeLink("c1");
        h.post(new FullChainWatch.ReaderStarting(c1));
        h.post(new FullChainWatch.ConnectionUp(c1));
        h.open(c1, EdgeFrame.Mode.TAIL, 0, 1);
        h.post(new FullChainWatch.Frame(c1, FcvHarness.notifyOf(h.delta(0, 4, 5, 5, "v5"))));
        h.post(new FullChainWatch.Frame(c1, FcvHarness.notifyOf(h.delta(1, 1, 2, 2, "v2"))));
        assertEquals(Phase.S3_STREAMING, h.phase());
        assertEquals(5L, h.cursorOf(0));
        return c1;
    }

    /** The connection ends with {@code why}, the session backs off, and a new connection authenticates. */
    private static FakeLink reconnect(FcvHarness h, FakeLink old, ConfigdException why, String name) {
        h.post(new FullChainWatch.ConnectionDown(old, why));
        h.post(new FullChainWatch.BackoffExpired());
        FakeLink next = new FakeLink(name);
        h.post(new FullChainWatch.ReaderStarting(next));
        h.post(new FullChainWatch.ConnectionUp(next));
        return next;
    }

    @Test
    void aStaleTopologyNamingANewerEpochMovesTheWatchThereOnceItsCoverageVerifies() throws Exception {
        InMemoryCursorStore store = new InMemoryCursorStore();
        FcvHarness h = new FcvHarness(key, "w", store, new InMemoryEpochStore());
        FakeLink c1 = streamingAtFive(h);

        h.post(new FullChainWatch.PerWatchEnded(c1, staleNaming(2)));
        FakeLink c2 = reconnect(h, c1, staleNaming(2), "c2");
        EdgeFrame.WatchCreate create = c2.lastCreate();
        assertEquals(2L, create.cursor().topologyEpoch(), "the next create names the epoch the refusal named");
        assertTrue(create.cursor().isFromNow() && create.withInitialSnapshot(),
                "no position of epoch 1 is sent at epoch 2; the watch asks for the base instead");
        assertEquals(1L, h.watch.topologyEpoch(), "an unsigned refusal moves nothing yet");
        assertEquals(5L, h.cursorOf(0), "the epoch-1 position is kept until a key holder signs the new epoch");
        assertEquals(1L, h.watch.cursorVector().topologyEpoch(),
                "Watch.cursor() stays the epoch-1 position, which re-hydrates if resumed");

        h.post(new FullChainWatch.Frame(c2, FcvHarness.created(c2.watchId(), EdgeFrame.Mode.SNAPSHOT_FIRST, 0, 1)));
        h.post(new FullChainWatch.Frame(c2, h.coverageAt(2, c2.watchId(), 0, 1)));
        assertEquals(Phase.S2_AWAIT_BASE, h.phase());
        assertEquals(2L, h.watch.topologyEpoch(), "the signed coverage at epoch 2 proves the new topology");
        assertTrue(h.watch.floorPending(), "every shard of the new epoch owes its base");

        // Positions do not carry across a reshard: a base at 3 is the truth at epoch 2, below shard 0's epoch-1 5.
        for (EdgeFrame f : h.baseAt(2, c2.watchId(), 0, 3, 6, "b0-3", true)) {
            h.post(new FullChainWatch.Frame(c2, f));
        }
        for (EdgeFrame f : h.baseAt(2, c2.watchId(), 1, 1, 6, "b1-1", true)) {
            h.post(new FullChainWatch.Frame(c2, f));
        }
        assertEquals(Phase.S3_STREAMING, h.phase());
        List<WatchEvent> bases = h.events.stream().filter(WatchEvent::isBase).toList();
        assertEquals(List.of(3L, 1L), bases.stream().map(WatchEvent::s).toList(), "both bases replace the state");
        WatchCursor persisted = store.load("w").orElseThrow();
        assertEquals(2L, persisted.topologyEpoch(), "the persisted cursor is the epoch-2 one");
        assertEquals(List.of(new WatchCursor.Component(0, 3), new WatchCursor.Component(1, 1)),
                persisted.components());
    }

    @Test
    void anUnsignedEpochHintNeverCostsTheFloorsOfTheEpochTheWatchHolds() throws Exception {
        FcvHarness h = new FcvHarness(key, "w", new InMemoryCursorStore(), new InMemoryEpochStore());
        FakeLink c1 = streamingAtFive(h);

        // A relay forges a refusal naming an epoch no node serves; the honest node at 1 then refuses that create.
        h.post(new FullChainWatch.PerWatchEnded(c1, staleNaming(9)));
        FakeLink c2 = reconnect(h, c1, staleNaming(9), "c2");
        assertEquals(9L, c2.lastCreate().cursor().topologyEpoch());
        h.post(new FullChainWatch.PerWatchEnded(c2, staleNaming(1)));
        FakeLink c3 = reconnect(h, c2, staleNaming(1), "c3");
        EdgeFrame.WatchCreate create = c3.lastCreate();
        assertEquals(1L, create.cursor().topologyEpoch(), "back at the epoch the watch holds, never below it");
        assertTrue(create.withInitialSnapshot(), "STALE_TOPOLOGY is a forced re-bootstrap");

        h.open(c3, EdgeFrame.Mode.SNAPSHOT_FIRST, 0, 1);
        assertTrue(h.watch.floorPending());
        for (EdgeFrame f : h.base(c3.watchId(), 0, 3, 3, "b0-3", true)) {
            h.post(new FullChainWatch.Frame(c3, f));
        }
        assertEquals(Phase.S4_REBOOTSTRAP_PENDING, h.phase(),
                "the floor of 5 survived the detour, so a captured base at 3 is never applied");
        assertInstanceOf(UnavailableException.class, c3.failure);
        assertTrue(h.events.stream().noneMatch(e -> e.isBase() && e.s() == 3L));
    }

    @Test
    void aCoverageStatementOfTheOldEpochOnAConnectionAtTheNewOneIsTerminal() throws Exception {
        FcvHarness h = new FcvHarness(key);
        FakeLink c1 = streamingAtFive(h);
        h.post(new FullChainWatch.PerWatchEnded(c1, staleNaming(2)));
        FakeLink c2 = reconnect(h, c1, staleNaming(2), "c2");
        h.post(new FullChainWatch.Frame(c2, FcvHarness.created(c2.watchId(), EdgeFrame.Mode.SNAPSHOT_FIRST, 0, 1)));
        h.post(new FullChainWatch.Frame(c2, h.coverage(c2.watchId(), 0, 1))); // signed for epoch 1
        assertEquals(Phase.T2_FAILED, h.phase());
        assertInstanceOf(ChainVerificationException.class, h.errors.get(0));
    }

    @Test
    void aRefusalNamingNoEpochOrAnOlderOneKeepsTheWatchsEpoch() throws Exception {
        FcvHarness h = new FcvHarness(key);
        FakeLink c1 = streamingAtFive(h);
        h.post(new FullChainWatch.PerWatchEnded(c1, new StaleTopologyException("stale", ErrorCode.STALE_TOPOLOGY,
                "")));
        FakeLink c2 = reconnect(h, c1, new UnavailableException("dropped"), "c2");
        assertEquals(1L, c2.lastCreate().cursor().topologyEpoch());
        assertTrue(c2.lastCreate().withInitialSnapshot());
    }

    /** W5-10: genuine, distinct deltas with large values park the reader by bytes long before 4096 events. */
    @Test
    void theEventsWaitingForTheApplicationAreBoundedInBytes() throws Exception {
        HostileServerLimits d = HostileServerLimits.defaults();
        long cap = 64 * 1024;
        HostileServerLimits small = new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(),
                d.handshakeTimeoutMs(), d.readIdleDeadlineMs(), cap, d.maxSnapshotChunks());
        FcvHarness h = new FcvHarness(key, null, new InMemoryCursorStore(), new InMemoryEpochStore(), small,
                WatchTarget.key(FcvHarness.KEY).with(WatchTarget.Flag.FULL_CHAIN_VERIFY), null, 0L);
        FakeLink c1 = new FakeLink("c1");
        h.post(new FullChainWatch.ReaderStarting(c1));
        h.post(new FullChainWatch.ConnectionUp(c1));
        h.open(c1, EdgeFrame.Mode.TAIL, 0);
        byte[] value = new byte[16 * 1024];
        int sent = 0;
        while (h.watch.wantsMoreFrames() && sent < FullChainWatch.BACKLOG_CAP) {
            h.post(new FullChainWatch.Frame(c1, FcvHarness.notifyOf(h.delta(0, sent, sent + 1, sent + 1, value))));
            sent++;
        }
        assertEquals(Phase.S3_STREAMING, h.phase());
        assertTrue(sent <= cap / value.length + 1, "the reader parked after " + sent + " events of 16 KiB against a "
                + "cap of " + cap + " bytes");
        assertTrue(h.watch.deliveryBacklogBytes() <= 2 * cap, "held " + h.watch.deliveryBacklogBytes());

        h.subscription.request(Long.MAX_VALUE);
        h.pump();
        assertTrue(h.watch.wantsMoreFrames(), "draining the backlog lets the reader read again");
        assertEquals(sent, h.events.size());
    }

    /**
     * Only the latest CURSOR_ACK matters, so while one ack write is blocked the acks of later frames coalesce into
     * one pending write: the outbound lane holds at most two tasks and the reader is never parked by acks alone.
     */
    @Test
    void acksCoalesceWhileAWriteIsBlocked() throws Exception {
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "ack-coalescing");
            t.setDaemon(true);
            return t;
        });
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger acksWritten = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.CompletableFuture<Void> closed = new java.util.concurrent.CompletableFuture<>();
        WatchLink link = new WatchLink() {
            @Override
            public void send(EdgeFrame frame, byte version) {
                if (frame instanceof EdgeFrame.CursorAck) {
                    acksWritten.incrementAndGet();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }

            @Override
            public void fail(ConfigdException error) {
                closed.completeExceptionally(error);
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
            public java.util.concurrent.CompletableFuture<Void> closedFuture() {
                return closed;
            }
        };
        try {
            FcvHarness h = new FcvHarness(key);
            FullChainWatch watch = new FullChainWatch(
                    WatchTarget.key(FcvHarness.KEY).with(WatchTarget.Flag.FULL_CHAIN_VERIFY),
                    SignedChainVerifier.verifying(key.getPublic(), new InMemoryEpochStore()),
                    HostileServerLimits.defaults(), new InMemoryCursorStore(), null, java.util.Optional.empty(), pool,
                    () -> 7L);
            watch.subscribe(new java.util.concurrent.Flow.Subscriber<>() {
                @Override
                public void onSubscribe(java.util.concurrent.Flow.Subscription sub) {
                    sub.request(Long.MAX_VALUE);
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
            watch.post(new FullChainWatch.ReaderStarting(link));
            watch.post(new FullChainWatch.ConnectionUp(link));
            watch.post(new FullChainWatch.Frame(link, FcvHarness.created(7L, EdgeFrame.Mode.TAIL, 0)));
            watch.post(new FullChainWatch.Frame(link, h.coverage(7L, 0)));
            int n = 4 * FullChainWatch.OUTBOUND_CAP;
            for (int s = 1; s <= n; s++) {
                watch.post(new FullChainWatch.Frame(link, FcvHarness.notifyOf(h.delta(0, s - 1, s, s, "v" + s))));
            }
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(60);
            while (delivered(watch) < n && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertEquals(Phase.S3_STREAMING, watch.phase());
            assertEquals(n, delivered(watch), "every frame was handled and delivered");
            assertEquals(1, acksWritten.get(), "one ack write is blocked; the others wait coalesced behind it");
            assertTrue(pendingOutbound(watch) <= 2, "outbound tasks queued: " + pendingOutbound(watch));
            assertTrue(watch.wantsMoreFrames(), "acks alone never park the reader");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    private static long delivered(FullChainWatch watch) {
        return watch.cursorVector().components().stream().filter(c -> c.gid() == 0)
                .mapToLong(WatchCursor.Component::s).findFirst().orElse(0L);
    }

    private static int pendingOutbound(FullChainWatch watch) throws Exception {
        java.lang.reflect.Field f = FullChainWatch.class.getDeclaredField("outbound");
        f.setAccessible(true);
        java.lang.reflect.Field tasks = SerialLane.class.getDeclaredField("tasks");
        tasks.setAccessible(true);
        return ((java.util.Collection<?>) tasks.get(f.get(watch))).size();
    }

    /** Frames waiting for the loop are counted in bytes too: a relay's large chunks park the reader early. */
    @Test
    void theFramesWaitingForTheLoopAreBoundedInBytes() {
        HostileServerLimits d = HostileServerLimits.defaults();
        long cap = 1024 * 1024;
        HostileServerLimits small = new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(),
                d.handshakeTimeoutMs(), d.readIdleDeadlineMs(), cap, d.maxSnapshotChunks());
        FcvHarness h = new FcvHarness(key, null, new InMemoryCursorStore(), new InMemoryEpochStore(), small);
        FakeLink c1 = new FakeLink("c1");
        byte[] chunk = new byte[64 * 1024];
        int posted = 0;
        while (h.watch.wantsMoreFrames() && posted < FullChainWatch.BACKLOG_CAP) {
            h.watch.post(new FullChainWatch.Frame(c1, new EdgeFrame.WatchSnapshotChunk(1L, 0, posted, chunk)));
            posted++; // the loop does not run: these frames all wait for it
        }
        assertTrue(posted <= cap / chunk.length + 1, "the reader parked only after " + posted + " frames of 64 KiB");
        h.pump();
        assertTrue(h.watch.wantsMoreFrames(), "once the loop has handled them the reader reads again");
    }

    /**
     * W8-4c: each signed progress statement counts on its own. The cursor is behind two statements; once it reaches
     * the older one the shard is fresh from that statement, although the newer one is still ahead of it.
     */
    @Test
    void aCursorThatReachesAnOlderPendingStatementIsFreshFromIt() throws Exception {
        InMemoryCursorStore store = new InMemoryCursorStore();
        store.save("w", WatchCursor.of(0, 1L));
        FcvHarness h = new FcvHarness(key, "w", store, new InMemoryEpochStore());
        FakeLink c1 = new FakeLink("c1");
        h.post(new FullChainWatch.ReaderStarting(c1));
        h.post(new FullChainWatch.ConnectionUp(c1));
        assertFalse(c1.lastCreate().withInitialSnapshot(), "a resume at 1 needs no base");
        h.open(c1, EdgeFrame.Mode.TAIL, 0); // shard 0 fresh until T0 + MAX_STALE_MS
        long t1 = FcvHarness.T0 + 5_000;
        h.post(new FullChainWatch.Frame(c1, h.progress(c1.watchId(), 0, 3, 3, t1)));
        h.post(new FullChainWatch.Frame(c1, h.progress(c1.watchId(), 0, 5, 5, t1 + 1_000)));
        h.post(new FullChainWatch.Frame(c1, FcvHarness.notifyOf(h.delta(0, 1, 2, 2, "v2"),
                h.delta(0, 2, 3, 3, "v3"))));
        assertEquals(3L, h.cursorOf(0));

        h.now.set(t1 + FcvHarness.MAX_STALE_MS - 1);
        h.post(new FullChainWatch.Tick());
        assertEquals(Phase.S3_STREAMING, h.phase(), "fresh until " + (t1 + FcvHarness.MAX_STALE_MS)
                + " from the statement at latestSeq 3");
        h.now.set(t1 + FcvHarness.MAX_STALE_MS + 1);
        h.post(new FullChainWatch.Tick());
        assertEquals(Phase.T1_STALE, h.phase(), "and no longer: the statement at 5 was never caught up with");
    }

    /** The per-shard queue of pending statements is bounded; beyond it the oldest is given up (fails closed). */
    @Test
    void thePendingStatementsOfAShardAreBounded() throws Exception {
        InMemoryCursorStore store = new InMemoryCursorStore();
        store.save("w", WatchCursor.of(0, 1L));
        FcvHarness h = new FcvHarness(key, "w", store, new InMemoryEpochStore());
        FakeLink c1 = new FakeLink("c1");
        h.post(new FullChainWatch.ReaderStarting(c1));
        h.post(new FullChainWatch.ConnectionUp(c1));
        h.open(c1, EdgeFrame.Mode.TAIL, 0);
        for (int i = 0; i < 10 * FullChainWatch.PENDING_PROGRESS_CAP; i++) {
            h.post(new FullChainWatch.Frame(c1, h.progress(c1.watchId(), 0, 100 + i, 100 + i,
                    FcvHarness.T0 + 1 + i)));
        }
        assertEquals(Phase.S3_STREAMING, h.phase());
        long held = pendingStatements(h.watch);
        assertTrue(held <= FullChainWatch.PENDING_PROGRESS_CAP, "held " + held + " pending statements");
    }

    private static long pendingStatements(FullChainWatch watch) throws Exception {
        java.lang.reflect.Field state = FullChainWatch.class.getDeclaredField("state");
        state.setAccessible(true);
        FullChainWatch.Streaming s = (FullChainWatch.Streaming) state.get(watch);
        return s.link().pendingProgress.values().stream().mapToLong(java.util.ArrayDeque::size).sum();
    }
}
