package io.configd.client.edge;

import io.configd.client.ChainVerificationException;
import io.configd.client.ConfigdClientConfig;
import io.configd.client.CursorStore;
import io.configd.client.EpochStore;
import io.configd.client.FileCursorStore;
import io.configd.client.FileEpochStore;
import io.configd.client.HostileServerLimits;
import io.configd.client.RetryPolicy;
import io.configd.client.edge.session.PersistenceGate;
import io.configd.client.edge.session.SignedChainVerifier;
import io.configd.client.edge.session.WatchSession;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.WatchCursor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Once {@link ConfigdEdgeClient#close()} or {@link Watch#close()} returns, no thread of the client touches its
 * persistence again: a write not yet started never runs, and one in flight is waited for (bounded). Each case blocks
 * a store write deterministically with a latch and closes around it.
 */
@Timeout(60)
class ClientCloseQuiescenceTest {

    private static final String KEY = "/watched";

    /**
     * The nightly flake: a full_chain_verify watch ends on its own (an unsigned snapshot, W8-4b), so its session is
     * closed on a scheduler thread, and the application closes the client while that close still waits for a
     * persistence write. The client's close used to return at once (the session was already closing), and the write
     * then landed in a directory the test was deleting. Now it waits for the running close, and nothing is written
     * after it returns.
     */
    @Test
    void closingTheClientWhileAPersistenceWriteIsBlockedWaitsForItAndWritesNothingAfter(@TempDir Path dir)
            throws Exception {
        KeyPair leader = StreamFixtures.ed25519();
        CountDownLatch writeEntered = new CountDownLatch(1);
        CountDownLatch releaseWrite = new CountDownLatch(1);
        Recorder writes = new Recorder();
        GatedCursorStore cursors = new GatedCursorStore(new FileCursorStore(dir), writes, writeEntered, releaseWrite);
        RecordingEpochStore epochs = new RecordingEpochStore(new FileEpochStore(dir), writes);
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            EdgeFrame.WatchCreate create = (EdgeFrame.WatchCreate) conn.readFrame();
            long wid = create.watchId();
            send(conn, new EdgeFrame.WatchCreated(wid, List.of(new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL))));
            send(conn, StreamFixtures.coverage(leader, wid, 0));
            if (!writeEntered.await(20, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the watch never persisted its first position");
            }
            for (EdgeFrame f : StreamFixtures.watchSnapshotFrames(wid, 0, 9, StreamFixtures.entries(KEY, "forged"),
                    64)) {
                send(conn, f); // unsigned: the watch ends with a verification failure
            }
            conn.parkUntilClosed();
        })) {
            ConfigdEdgeClient client = ConfigdEdgeClient.open(ConfigdClientConfig.builder()
                    .endpoint("127.0.0.1", server.port()).allowPlaintext(true).verifyWith(leader.getPublic())
                    .cursorStore(cursors).epochStore(epochs).retryPolicy(new RetryPolicy(Duration.ofMillis(5),
                            Duration.ofMillis(50), 1)).limits(longIdle()).build());
            try {
                assertNothingWrittenAfterClose(client, dir, writes, writeEntered, releaseWrite);
            } finally {
                releaseWrite.countDown();
                client.close();
            }
        }
    }

    private static void assertNothingWrittenAfterClose(ConfigdEdgeClient client, Path dir, Recorder writes,
                                                       CountDownLatch writeEntered, CountDownLatch releaseWrite)
            throws Exception {
        Watch watch = client.watch(WatchTarget.key(KEY).with(WatchTarget.Flag.FULL_CHAIN_VERIFY),
                WatchOptions.defaults().persistUnder("fc"));
        ExecutionException ended = assertThrows(ExecutionException.class,
                () -> watch.terminalFuture().get(20, TimeUnit.SECONDS));
        assertInstanceOf(ChainVerificationException.class, ended.getCause());
        assertTrue(writeEntered.await(1, TimeUnit.SECONDS), "precondition: a cursor write is in flight");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!watch.edgeSession().isClosed() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertTrue(watch.edgeSession().isClosed(), "precondition: the watch's terminal is closing its session");

        Thread closer = Thread.ofPlatform().start(client::close);
        closer.join(300);
        assertTrue(closer.isAlive(), "the client's close returned while its watch's persistence write was still "
                + "in flight");
        releaseWrite.countDown();
        closer.join(TimeUnit.SECONDS.toMillis(20));
        assertFalse(closer.isAlive(), "close returns once the write in flight has finished");
        long closedAt = System.nanoTime();
        Set<String> filesAtClose = listing(dir);

        Thread.sleep(500);
        assertEquals(List.of(), writes.startedAfter(closedAt), "store writes started after close returned");
        assertEquals(filesAtClose, listing(dir), "the persistence directory changed after close returned");
        assertTrue(filesAtClose.stream().noneMatch(f -> f.endsWith(".tmp")), "a stray temp file: " + filesAtClose);
        assertTrue(writes.count() >= 1, "precondition: the blocked write did complete before close returned");
    }

    /**
     * A trusted-edge watch releases the cursor that rides on an event on whichever thread hands the event over (the
     * application's {@code request(n)} or {@code poll}). An application that closes the watch and then takes the
     * events still buffered gets no cursor write after the close returned.
     */
    @Test
    void aTrustedWatchPersistsNothingAfterItsCloseReturnsEvenWhenTheApplicationTakesBufferedEvents()
            throws Exception {
        Recorder writes = new Recorder();
        CursorStore store = new RecordingCursorStore(new io.configd.client.InMemoryCursorStore(), writes);
        AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
        AtomicInteger delivered = new AtomicInteger();
        try (Loopback loop = new Loopback()) {
            WatchSession ws = new WatchSession(WatchTarget.prefix("/a/"), SignedChainVerifier.trustUnverified(),
                    Loopback.LIMITS, store, "w", Optional.empty());
            ws.subscribe(new Flow.Subscriber<>() {
                @Override
                public void onSubscribe(Flow.Subscription s) {
                    subscription.set(s); // no demand yet: events wait in the buffer with their cursor
                }

                @Override
                public void onNext(WatchEvent e) {
                    delivered.incrementAndGet();
                }

                @Override
                public void onError(Throwable t) {
                }

                @Override
                public void onComplete() {
                }
            });
            Loopback.Link link = TrustedWatchRehydrationTest.connect(loop, ws);
            long wid = link.next(EdgeFrame.WatchCreate.class).watchId();
            ws.onFrame(link.conn, new EdgeFrame.WatchCreated(wid,
                    List.of(new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL))));
            ws.onFrame(link.conn, TrustedWatchRehydrationTest.event(wid, 0, 1, "/a/k", "v1"));
            assertEquals(1, writes.count(), "precondition: only the created position is persisted so far");

            ws.close();
            long closedAt = System.nanoTime();
            subscription.get().request(1);
            assertEquals(1, delivered.get(), "the buffered event still reaches the application");
            assertEquals(List.of(), writes.startedAfter(closedAt), "the cursor was written after close returned");
            assertEquals(Optional.of(new WatchCursor(1L, List.of(new WatchCursor.Component(0, 0)))), store.load("w"),
                    "the position persisted before the close is the last one");
        }
    }

    /** The gate itself: sealing waits for the write in flight, and nothing runs after it. */
    @Test
    void sealingTheGateWaitsForTheWriteInFlightAndRefusesLaterOnes() throws Exception {
        PersistenceGate gate = new PersistenceGate();
        CountDownLatch inWrite = new CountDownLatch(1);
        CountDownLatch finishWrite = new CountDownLatch(1);
        Thread writer = Thread.ofPlatform().start(() -> gate.run(() -> {
            inWrite.countDown();
            try {
                finishWrite.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }));
        assertTrue(inWrite.await(10, TimeUnit.SECONDS));
        Thread sealer = Thread.ofPlatform().start(() -> gate.seal(20_000));
        sealer.join(200);
        assertTrue(sealer.isAlive(), "seal waits for the write in flight");
        finishWrite.countDown();
        sealer.join(10_000);
        writer.join(10_000);
        assertFalse(sealer.isAlive());
        AtomicInteger ran = new AtomicInteger();
        assertFalse(gate.run(ran::incrementAndGet));
        assertEquals(0, ran.get());

        PersistenceGate stuck = new PersistenceGate();
        CountDownLatch inStuck = new CountDownLatch(1);
        CountDownLatch finishStuck = new CountDownLatch(1);
        Thread stuckWriter = Thread.ofPlatform().start(() -> stuck.run(() -> {
            inStuck.countDown();
            try {
                finishStuck.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }));
        assertTrue(inStuck.await(10, TimeUnit.SECONDS));
        long t0 = System.nanoTime();
        stuck.seal(100);
        assertTrue(System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(5), "seal is bounded");
        assertTrue(stuck.isSealed());
        assertFalse(stuck.run(ran::incrementAndGet), "a stuck write does not let a later one through");
        finishStuck.countDown();
        stuckWriter.join(10_000);
    }

    // ---------------------------------------------------------------------------------------------------

    /** When each store write started, across every store of one client. */
    private static final class Recorder {
        private final ConcurrentLinkedQueue<long[]> starts = new ConcurrentLinkedQueue<>();
        private final AtomicInteger seq = new AtomicInteger();

        void started() {
            starts.add(new long[]{System.nanoTime(), seq.incrementAndGet()});
        }

        List<Long> startedAfter(long nanos) {
            return starts.stream().filter(s -> s[0] > nanos).map(s -> s[1]).toList();
        }

        int count() {
            return seq.get();
        }
    }

    private static class RecordingCursorStore implements CursorStore {
        final CursorStore delegate;
        final Recorder writes;

        RecordingCursorStore(CursorStore delegate, Recorder writes) {
            this.delegate = delegate;
            this.writes = writes;
        }

        @Override
        public void save(String key, WatchCursor cursor) {
            writes.started();
            delegate.save(key, cursor);
        }

        @Override
        public Optional<WatchCursor> load(String key) {
            return delegate.load(key);
        }

        @Override
        public Loaded loadChecked(String key) {
            return delegate.loadChecked(key);
        }
    }

    /** Blocks the first save until released, after recording it. */
    private static final class GatedCursorStore extends RecordingCursorStore {
        private final CountDownLatch entered;
        private final CountDownLatch release;

        GatedCursorStore(CursorStore delegate, Recorder writes, CountDownLatch entered, CountDownLatch release) {
            super(delegate, writes);
            this.entered = entered;
            this.release = release;
        }

        @Override
        public void save(String key, WatchCursor cursor) {
            if (entered.getCount() > 0) {
                entered.countDown();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
            super.save(key, cursor);
        }
    }

    private static final class RecordingEpochStore implements EpochStore {
        private final EpochStore delegate;
        private final Recorder writes;

        RecordingEpochStore(EpochStore delegate, Recorder writes) {
            this.delegate = delegate;
            this.writes = writes;
        }

        @Override
        public long load() {
            return delegate.load();
        }

        @Override
        public void save(long epoch) {
            writes.started();
            delegate.save(epoch);
        }

        @Override
        public long load(int gid) {
            return delegate.load(gid);
        }

        @Override
        public void save(int gid, long epoch) {
            writes.started();
            delegate.save(gid, epoch);
        }

        @Override
        public long load(String watchKey, int gid) {
            return delegate.load(watchKey, gid);
        }

        @Override
        public void save(String watchKey, int gid, long epoch) {
            writes.started();
            delegate.save(watchKey, gid, epoch);
        }
    }

    private static Set<String> listing(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return new TreeSet<>(s.map(p -> p.getFileName().toString()).toList());
        }
    }

    private static void send(MockEdgeServer.Conn conn, EdgeFrame frame) throws IOException {
        conn.send(frame, EdgeFrameCodec.EDGE_WIRE_VERSION_V2);
    }

    private static HostileServerLimits longIdle() {
        HostileServerLimits d = HostileServerLimits.defaults();
        return new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks());
    }

}
