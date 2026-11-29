package io.configd.client.edge.session;

import io.configd.client.ChainVerificationException;
import io.configd.client.HostileServerLimits;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.InMemoryEpochStore;
import io.configd.client.ProtocolViolationException;
import io.configd.client.StaleStreamException;
import io.configd.client.UnavailableException;
import io.configd.client.edge.session.FcvHarness.FakeLink;
import io.configd.client.edge.session.FullChainWatch.Phase;
import io.configd.distribution.wire.ChainAttestation;
import io.configd.distribution.wire.EdgeFrame;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * W8-4d: a full_chain_verify watch learns which shards it covers only from the serving node's signed coverage
 * statement. The unsigned WATCH_CREATED list must equal it, nothing is accepted and nothing is fresh before it,
 * and staleness runs over the signed set, so a relay can no longer hide a whole shard by removing it from
 * WATCH_CREATED. Also W5-5 (exactly one WATCH_CREATED) and the per-connection snapshot reassembly budget.
 */
class FullChainWatchCoverageTest {

    private static KeyPair key;

    @BeforeAll
    static void keys() throws Exception {
        key = FcvHarness.ed25519();
    }

    private static FakeLink connect(FcvHarness h) {
        FakeLink link = new FakeLink("L1");
        h.post(new FullChainWatch.ReaderStarting(link));
        h.post(new FullChainWatch.ConnectionUp(link));
        return link;
    }

    /** The watch ended with {@code cause}; a watch never covered also fails its created future with it. */
    private static <T extends Throwable> T terminal(FcvHarness h, Class<T> cause) {
        assertTrue(h.watch.watchTerminal().isDone(), "the watch ended (phase " + h.phase() + ")");
        ExecutionException ee = assertThrows(ExecutionException.class, () -> h.watch.watchTerminal().get());
        assertTrue(h.watch.created().isDone(), "created is decided by the terminal");
        assertEquals(1, h.errors.size());
        return assertInstanceOf(cause, ee.getCause());
    }

    /** The round-4 attack: shard 0 removed from WATCH_CREATED while the signed coverage names it. */
    @Test
    void aShardRemovedFromWatchCreatedEndsTheWatchAtTheCoverageStatement() throws Exception {
        FcvHarness h = new FcvHarness(key);
        FakeLink l = connect(h);
        h.post(new FullChainWatch.Frame(l, FcvHarness.created(l.watchId(), EdgeFrame.Mode.TAIL, 1)));
        h.post(new FullChainWatch.Frame(l, h.coverage(l.watchId(), 0, 1)));
        ChainVerificationException e = terminal(h, ChainVerificationException.class);
        assertTrue(h.watch.created().isCompletedExceptionally(), "never created");
        assertTrue(e.getMessage().contains("{1}") && e.getMessage().contains("{0,1}"), e.getMessage());
        assertTrue(h.events.isEmpty());
    }

    @Test
    void theWatchIsCreatedOnlyByAVerifiedStatementNotByWatchCreated() throws Exception {
        FcvHarness h = new FcvHarness(key);
        FakeLink l = connect(h);
        h.post(new FullChainWatch.Frame(l, FcvHarness.created(l.watchId(), EdgeFrame.Mode.TAIL, 0, 1)));
        assertEquals(Phase.S1B_AWAIT_COVERAGE, h.phase());
        assertFalse(h.watch.created().isDone(), "an unsigned WATCH_CREATED does not create a full_chain_verify watch");
        h.post(new FullChainWatch.Frame(l, h.coverage(l.watchId(), 0, 1)));
        assertTrue(h.watch.created().isDone() && !h.watch.created().isCompletedExceptionally());
        assertEquals(Phase.S3_STREAMING, h.phase());
        assertEquals(0L, h.cursorOf(0));
        assertEquals(0L, h.cursorOf(1));
    }

    /** Every frame that carries data or freshness is refused between WATCH_CREATED and the coverage statement. */
    @Test
    void nothingIsAcceptedBeforeTheCoverageStatement() throws Exception {
        List<Function<FcvHarness, EdgeFrame>> early = List.of(
                h -> uncheck(() -> FcvHarness.notifyOf(h.delta(0, 0, 1, 1, "v1"))),
                h -> uncheck(() -> h.progress(1000, 0, 1, 1, FcvHarness.T0)),
                h -> uncheck(() -> h.base(1000, 0, 1, 1, "b", true).get(0)));
        for (Function<FcvHarness, EdgeFrame> frame : early) {
            FcvHarness h = new FcvHarness(key);
            FakeLink l = connect(h);
            h.post(new FullChainWatch.Frame(l, FcvHarness.created(l.watchId(), EdgeFrame.Mode.TAIL, 0)));
            h.post(new FullChainWatch.Frame(l, frame.apply(h)));
            ChainVerificationException e = terminal(h, ChainVerificationException.class);
            assertTrue(e.getMessage().contains("before the signed coverage statement"), e.getMessage());
            assertTrue(h.events.isEmpty());
        }
    }

    @Test
    void aForgedReplayedRelabelledOrMalformedStatementIsTerminal() throws Exception {
        List<Function<Long, EdgeFrame>> bad = List.of(
                w -> uncheck(() -> new FcvHarness(key).forgedCoverage(w, 0)),
                w -> uncheck(() -> relabel(new FcvHarness(key).coverage(w + 1, 0), w)),           // another nonce
                w -> new EdgeFrame.WatchSnapshotChunk(w, 7, ChainAttestation.COVERAGE_CHUNK_INDEX,
                        uncheck(() -> new FcvHarness(key).coverage(w, 0)).bytes()),               // gid in header
                w -> new EdgeFrame.WatchSnapshotChunk(w, 0, ChainAttestation.COVERAGE_CHUNK_INDEX, new byte[70]));
        for (Function<Long, EdgeFrame> frame : bad) {
            FcvHarness h = new FcvHarness(key);
            FakeLink l = connect(h);
            h.post(new FullChainWatch.Frame(l, FcvHarness.created(l.watchId(), EdgeFrame.Mode.TAIL, 0)));
            h.post(new FullChainWatch.Frame(l, frame.apply(l.watchId())));
            terminal(h, ChainVerificationException.class);
        }
    }

    /** W5-5: exactly one WATCH_CREATED per watch on a connection, and one coverage statement. */
    @Test
    void aSecondWatchCreatedOrASecondStatementIsTerminal() throws Exception {
        for (int variant = 0; variant < 3; variant++) {
            FcvHarness h = new FcvHarness(key);
            FakeLink l = connect(h);
            h.post(new FullChainWatch.Frame(l, FcvHarness.created(l.watchId(), EdgeFrame.Mode.TAIL, 0)));
            if (variant > 0) {
                h.post(new FullChainWatch.Frame(l, h.coverage(l.watchId(), 0)));
            }
            h.post(new FullChainWatch.Frame(l, variant == 2 ? h.coverage(l.watchId(), 0)
                    : FcvHarness.created(l.watchId(), EdgeFrame.Mode.TAIL, 0)));
            terminal(h, ChainVerificationException.class);
        }
    }

    /**
     * Within one topology epoch the covered set is a deployment constant, fixed for the watch: a later connection may
     * neither narrow it (the cursor still names the dropped shard) nor widen it.
     */
    @Test
    void aCoveredSetThatChangesOnAReconnectIsTerminal() throws Exception {
        for (int[][] sets : new int[][][]{{{0, 1}, {1}}, {{0}, {0, 1}}}) {
            FcvHarness h = new FcvHarness(key);
            FakeLink l1 = connect(h);
            h.open(l1, EdgeFrame.Mode.TAIL, sets[0]);
            h.post(new FullChainWatch.ConnectionDown(l1, new UnavailableException("dropped")));
            h.post(new FullChainWatch.BackoffExpired());
            FakeLink l2 = new FakeLink("L2");
            h.post(new FullChainWatch.ReaderStarting(l2));
            h.post(new FullChainWatch.ConnectionUp(l2));
            h.open(l2, EdgeFrame.Mode.TAIL, sets[1]);
            terminal(h, ChainVerificationException.class);
        }
    }

    /** A withheld statement is never a healthy watch: it ends stale within maxStaleness, never created. */
    @Test
    void aWithheldStatementEndsTheWatchStale() {
        FcvHarness h = new FcvHarness(key);
        FakeLink l = connect(h);
        h.post(new FullChainWatch.Frame(l, FcvHarness.created(l.watchId(), EdgeFrame.Mode.TAIL, 0)));
        h.now.addAndGet(FcvHarness.MAX_STALE_MS + 1);
        h.post(new FullChainWatch.Tick());
        terminal(h, StaleStreamException.class);
        assertTrue(h.watch.created().isCompletedExceptionally(), "never created");
    }

    /** Staleness runs over the signed set: progress for one shard does not keep a silent covered shard fresh. */
    @Test
    void aSignedShardWithoutProgressEndsTheWatchEvenWhileAnotherStaysFresh() throws Exception {
        FcvHarness h = new FcvHarness(key);
        FakeLink l = connect(h);
        h.open(l, EdgeFrame.Mode.TAIL, 0, 1);
        h.now.addAndGet(FcvHarness.MAX_STALE_MS - 1);
        h.post(new FullChainWatch.Frame(l, h.progress(l.watchId(), 1, 0, 0, h.now.get())));
        h.now.addAndGet(2);
        h.post(new FullChainWatch.Tick());
        StaleStreamException e = terminal(h, StaleStreamException.class);
        assertTrue(e.getMessage().contains("shard 0"), e.getMessage());
    }

    /**
     * Finding 4: each shard's transfer is capped at maxSnapshotTotalBytes, and the bytes held across every shard's
     * in-flight transfer on one connection are capped at the same amount, so a relay opening a transfer on every
     * covered shard cannot multiply the client's memory by the shard count.
     */
    @Test
    void theBytesHeldAcrossEveryShardsTransferAreBoundedPerConnection() throws Exception {
        HostileServerLimits d = HostileServerLimits.defaults();
        HostileServerLimits small = new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(),
                d.handshakeTimeoutMs(), d.readIdleDeadlineMs(), 100, d.maxSnapshotChunks());
        FcvHarness h = new FcvHarness(key, null, new InMemoryCursorStore(), new InMemoryEpochStore(), small);
        FakeLink l = connect(h);
        h.open(l, EdgeFrame.Mode.TAIL, 0, 1);
        long w = l.watchId();
        h.post(new FullChainWatch.Frame(l, new EdgeFrame.WatchSnapshotBegin(w, 0, 5, 2, 100)));
        h.post(new FullChainWatch.Frame(l, new EdgeFrame.WatchSnapshotChunk(w, 0, 0, new byte[60])));
        h.post(new FullChainWatch.Frame(l, new EdgeFrame.WatchSnapshotBegin(w, 1, 5, 2, 100)));
        h.post(new FullChainWatch.Frame(l, new EdgeFrame.WatchSnapshotChunk(w, 1, 0, new byte[30])));
        assertEquals(Phase.S3_STREAMING, h.phase(), "90 bytes in flight is within the cap");
        h.post(new FullChainWatch.Frame(l, new EdgeFrame.WatchSnapshotChunk(w, 1, 1, new byte[30])));
        assertEquals(Phase.S5_BACKOFF, h.phase(), "120 bytes across two shards exceeds it");
        assertInstanceOf(ProtocolViolationException.class, l.failure,
                "a cap breach fails the connection as a protocol violation (not retried by the session)");
    }

    private static EdgeFrame.WatchSnapshotChunk relabel(EdgeFrame.WatchSnapshotChunk c, long watchId) {
        return new EdgeFrame.WatchSnapshotChunk(watchId, c.gid(), c.index(), c.bytes());
    }

    private interface Body<T> {
        T get() throws Exception;
    }

    private static <T> T uncheck(Body<T> b) {
        try {
            return b.get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
