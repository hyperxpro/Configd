package io.configd.client.edge.session;

import io.configd.client.CursorStore;
import io.configd.client.GapUnrecoverableException;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.InMemoryEpochStore;
import io.configd.client.UnavailableException;
import io.configd.client.edge.ConfigChange;
import io.configd.client.edge.WatchEvent;
import io.configd.client.edge.session.FcvHarness.FakeLink;
import io.configd.distribution.CommitNotification;
import io.configd.distribution.wire.ChainAttestation;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeSnapshotCodec;
import io.configd.distribution.wire.WatchCursor;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigMutation;
import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import io.configd.store.VersionedValue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.Signature;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a full_chain_verify watch owes across connections and restarts (RFC 02 W8-4a rules 9 and 10, W5-10a): a
 * re-bootstrap's base is owed until a verified base lands, whatever happens to the connections in between, an
 * unknown position is never persisted over, a reader that dies before authentication never carries the watch,
 * and every base reaches the application as a replacement of the shard's state. Driven deterministically on the
 * manual executor of {@link FcvHarness}.
 *
 * <p>The first two cases are the red-team round-4 proofs of concept, kept with their scenario; their frames now
 * include the coverage statement an honest server sends right after {@code WATCH_CREATED} (W8-4d).
 */
class FullChainWatchRebootstrapTest {

    /** A cursor store whose persisted cursor for {@code key} exists but cannot be read (W8-4a rule 9). */
    private static final class UnreadableOnce implements CursorStore {
        private final InMemoryCursorStore inner = new InMemoryCursorStore();
        private boolean first = true;

        @Override
        public void save(String key, WatchCursor cursor) {
            inner.save(key, cursor);
        }

        @Override
        public Optional<WatchCursor> load(String key) {
            return inner.load(key);
        }

        @Override
        public CursorStore.Loaded loadChecked(String key) {
            if (first) {
                first = false;
                return CursorStore.Loaded.unreadable("torn/corrupt cursor file (simulated)");
            }
            return inner.loadChecked(key);
        }
    }

    /** A cursor record that stays unreadable until something is written over it, as a torn file does. */
    private static final class TornUntilWritten implements CursorStore {
        private final InMemoryCursorStore inner = new InMemoryCursorStore();
        private boolean torn = true;
        int saves;

        @Override
        public void save(String key, WatchCursor cursor) {
            saves++;
            torn = false;
            inner.save(key, cursor);
        }

        @Override
        public Optional<WatchCursor> load(String key) {
            return inner.load(key);
        }

        @Override
        public CursorStore.Loaded loadChecked(String key) {
            return torn ? CursorStore.Loaded.unreadable("torn cursor file (simulated)") : inner.loadChecked(key);
        }
    }

    /**
     * W8-4a rule 9: an unreadable persisted cursor is a forced re-bootstrap (from-now plus with_initial_snapshot),
     * never a silent from-now. A relay that drops the first connection after WATCH_CREATED and before the base - with
     * or without the coverage statement in between - must not turn the second WATCH_CREATE into a from-now resume
     * that one signed "now" anchors.
     */
    @ParameterizedTest(name = "dropped after coverage: {0}")
    @ValueSource(booleans = {false, true})
    void anUnreadableCursorsReBootstrapSurvivesTheRelayDroppingTheConnectionBeforeTheBase(boolean afterCoverage)
            throws Exception {
        KeyPair key = FcvHarness.ed25519();
        UnreadableOnce store = new UnreadableOnce();
        FcvHarness h = new FcvHarness(key, "watch-k", store, new InMemoryEpochStore());

        FakeLink c1 = new FakeLink("c1");
        h.post(new FullChainWatch.ReaderStarting(c1));
        h.post(new FullChainWatch.ConnectionUp(c1));
        boolean firstAsksForBase = c1.lastCreate().withInitialSnapshot();
        h.post(new FullChainWatch.Frame(c1, FcvHarness.created(c1.watchId(), EdgeFrame.Mode.SNAPSHOT_FIRST, 0)));
        if (afterCoverage) {
            h.post(new FullChainWatch.Frame(c1, h.coverage(c1.watchId(), 0)));
        }
        // Relay: close the connection before the base is sent.
        h.post(new FullChainWatch.ConnectionDown(c1, new UnavailableException("edge connection closed by server")));
        h.post(new FullChainWatch.BackoffStarted());
        h.post(new FullChainWatch.BackoffExpired());

        FakeLink c2 = new FakeLink("c2");
        h.post(new FullChainWatch.ReaderStarting(c2));
        h.post(new FullChainWatch.ConnectionUp(c2));
        EdgeFrame.WatchCreate second = c2.lastCreate();
        // What the honest server does with the second WATCH_CREATE: created, coverage, a signed "now".
        h.post(new FullChainWatch.Frame(c2, FcvHarness.created(c2.watchId(), EdgeFrame.Mode.SNAPSHOT_FIRST, 0)));
        h.post(new FullChainWatch.Frame(c2, h.coverage(c2.watchId(), 0)));
        h.post(new FullChainWatch.Frame(c2, h.progress(c2.watchId(), 0, 50, 50, FcvHarness.T0 + 100)));
        h.pump();

        assertTrue(firstAsksForBase, "control: the first connection does ask for the base");
        assertTrue(second.withInitialSnapshot(),
                "W8-4a rule 9/10: the reconnect after an unreadable cursor must still ask for the signed base;"
                        + " observed a silent from-now resume, anchored at cursor " + h.cursorOf(0)
                        + " with no base delivered");
        assertEquals(0L, h.cursorOf(0), "a signed now never stands in for the owed base");
        assertEquals(FullChainWatch.Phase.S2_AWAIT_BASE, h.phase());
        assertTrue(store.load("watch-k").isEmpty(), "the unknown position was never persisted over");
    }

    /**
     * A relay withholds a signed DELETE of the watched key and forges the unsigned WATCH_CANCELED(GAP_UNRECOVERABLE)
     * instead. The client re-bootstraps; the honest server sends a genuine base that no longer holds the key. The base
     * must reach the application as a replacement of the shard's state, so the deletion is not lost.
     */
    @Test
    void aForgedGapPlusAGenuineBaseCannotHideADeleteFromTheApplication() throws Exception {
        KeyPair key = FcvHarness.ed25519();
        FcvHarness h = new FcvHarness(key);

        FakeLink c1 = new FakeLink("c1");
        h.post(new FullChainWatch.ReaderStarting(c1));
        h.post(new FullChainWatch.ConnectionUp(c1));
        h.open(c1, EdgeFrame.Mode.TAIL, 0);
        h.post(new FullChainWatch.Frame(c1, h.progress(c1.watchId(), 0, 1, 1, FcvHarness.T0 + 1)));
        h.post(new FullChainWatch.Frame(c1, FcvHarness.notifyOf(h.delta(0, 1, 2, 2, "v"))));
        // The genuine delete 2->3 (epoch 3) is withheld; an unsigned gap is forged in its place.
        CommitNotification withheldDelete = deleteDelta(key, 0, 2, 3, 3);
        h.post(new FullChainWatch.PerWatchEnded(c1, new GapUnrecoverableException("forged by the relay")));
        h.post(new FullChainWatch.ConnectionDown(c1, c1.failure));
        h.post(new FullChainWatch.BackoffStarted());
        h.post(new FullChainWatch.BackoffExpired());

        FakeLink c2 = new FakeLink("c2");
        h.post(new FullChainWatch.ReaderStarting(c2));
        h.post(new FullChainWatch.ConnectionUp(c2));
        long w2 = c2.watchId();
        h.open(c2, EdgeFrame.Mode.SNAPSHOT_FIRST, 0);
        for (EdgeFrame f : emptyBase(key, w2, 0, 3, 3)) {
            h.post(new FullChainWatch.Frame(c2, f));
        }
        h.post(new FullChainWatch.Frame(c2, h.progress(w2, 0, 3, 3, FcvHarness.T0 + 2)));
        h.pump();

        List<ConfigChange> seen = new ArrayList<>();
        h.events.forEach(e -> seen.addAll(e.changes()));
        boolean deleteSeen = seen.stream().anyMatch(c -> c.key().equals(FcvHarness.KEY) && c.isDelete());
        boolean baseReplacesTheKey = h.events.stream().anyMatch(e -> e.isBase() && e.gid() == 0
                && e.s() >= withheldDelete.seq()
                && e.changes().stream().noneMatch(c -> c.key().equals(FcvHarness.KEY)));
        assertTrue(deleteSeen || baseReplacesTheKey || !h.errors.isEmpty(),
                "the key deleted at S=3 must reach the app as a DELETE (or the base must tell the app to replace"
                        + " its state); observed: healthy watch at cursor " + h.cursorOf(0)
                        + ", the app still holds the deleted value");
        assertTrue(h.errors.isEmpty(), "an honest re-bootstrap keeps the watch");
        WatchEvent last = h.events.get(h.events.size() - 1);
        assertTrue(last.isBase() && last.changes().isEmpty() && last.s() == 3L,
                "the empty genuine base is delivered as a replacement, not dropped: " + h.events);
    }

    /**
     * The second route to a lost base: a reader that dies before authentication delivers its ConnectionDown before
     * the session's ConnectionUp is handled, while its closed future is still incomplete. The watch must not create
     * on that dead connection (and so ignore the backoff that follows); the next connection still asks for the base.
     */
    @Test
    void aReaderThatDiesBeforeAuthenticationNeverCarriesTheWatchAndTheBaseStaysOwed() throws Exception {
        KeyPair key = FcvHarness.ed25519();
        FcvHarness h = new FcvHarness(key, "watch-k", new UnreadableOnce(), new InMemoryEpochStore());

        FakeLink dead = new FakeLink("dead");
        h.post(new FullChainWatch.ReaderStarting(dead));
        h.post(new FullChainWatch.ConnectionDown(dead, new UnavailableException("reader died before auth")));
        h.post(new FullChainWatch.BackoffStarted());
        assertFalse(dead.closedFuture().isDone(), "precondition: its closed future is still incomplete");
        h.post(new FullChainWatch.ConnectionUp(dead));
        assertEquals(null, dead.lastCreate(), "no WATCH_CREATE on a connection the watch saw go down");
        assertEquals(FullChainWatch.Phase.S5_BACKOFF, h.phase());
        h.post(new FullChainWatch.BackoffExpired());
        assertEquals(FullChainWatch.Phase.S0_CONNECTING, h.phase(), "the backoff's expiry is honoured");

        FakeLink next = new FakeLink("next");
        h.post(new FullChainWatch.ReaderStarting(next));
        h.post(new FullChainWatch.ConnectionUp(next));
        assertTrue(next.lastCreate().withInitialSnapshot(), "the unreadable cursor's base is still owed");
    }

    /**
     * An unknown position (unreadable cursor) is never persisted over: a checkpoint for another shard's base must
     * not write a cursor holding 0 for the shard still owed, which a restart would read as from-now and anchor at the
     * next signed "now". After a restart the same record forces the base again; once every shard's base landed the
     * cursor and the epochs are written.
     */
    @Test
    void anUnknownPositionIsNeverPersistedOverAndARestartReBootstrapsAgain() throws Exception {
        KeyPair key = FcvHarness.ed25519();
        TornUntilWritten store = new TornUntilWritten();
        InMemoryEpochStore epochs = new InMemoryEpochStore();
        FcvHarness h = new FcvHarness(key, "watch-k", store, epochs);
        FakeLink c1 = new FakeLink("c1");
        h.post(new FullChainWatch.ReaderStarting(c1));
        h.post(new FullChainWatch.ConnectionUp(c1));
        assertTrue(c1.lastCreate().withInitialSnapshot());
        h.open(c1, EdgeFrame.Mode.SNAPSHOT_FIRST, 0, 1);
        for (EdgeFrame f : h.base(c1.watchId(), 1, 4, 4, "b1-4", true)) {
            h.post(new FullChainWatch.Frame(c1, f));
        }
        assertEquals(4L, h.cursorOf(1), "shard 1's base landed");
        assertEquals(0, store.saves, "nothing written over the unreadable record while shard 0 is unknown");
        assertEquals(0L, epochs.load("watch-k", 1), "nor an epoch, which must never be durable ahead of a cursor");

        // A restart here reads the same torn record and asks for every base again.
        FcvHarness restarted = new FcvHarness(key, "watch-k", store, new InMemoryEpochStore());
        FakeLink r1 = new FakeLink("r1");
        restarted.post(new FullChainWatch.ReaderStarting(r1));
        restarted.post(new FullChainWatch.ConnectionUp(r1));
        assertTrue(r1.lastCreate().withInitialSnapshot(), "the restart still owes the bases");

        for (EdgeFrame f : h.base(c1.watchId(), 0, 7, 7, "b0-7", true)) {
            h.post(new FullChainWatch.Frame(c1, f));
        }
        assertEquals(FullChainWatch.Phase.S3_STREAMING, h.phase());
        assertEquals(1, store.saves, "written once every position is known");
        assertEquals(List.of(new WatchCursor.Component(0, 7L), new WatchCursor.Component(1, 4L)),
                store.load("watch-k").orElseThrow().components());
        assertEquals(4L, epochs.load("watch-k", 1), "the deferred epoch is written with it");
        assertTrue(h.events.stream().allMatch(WatchEvent::isBase), "both bases are replacements: " + h.events);
    }

    /**
     * An owed base of a shard that was empty never arrives (the server tails a shard with no data); its first delta
     * from version 0 proves the empty state at 0, so it is delivered as an empty base before the delta, and the
     * floor is cleared.
     */
    @Test
    void aDeltaFromZeroOnAShardThatOwesItsBaseIsDeliveredAsAnEmptyBaseFirst() throws Exception {
        KeyPair key = FcvHarness.ed25519();
        FcvHarness h = new FcvHarness(key, "watch-k", new UnreadableOnce(), new InMemoryEpochStore());
        FakeLink c1 = new FakeLink("c1");
        h.post(new FullChainWatch.ReaderStarting(c1));
        h.post(new FullChainWatch.ConnectionUp(c1));
        h.open(c1, EdgeFrame.Mode.TAIL, 0);
        assertTrue(h.watch.floorPending());
        h.post(new FullChainWatch.Frame(c1, FcvHarness.notifyOf(h.delta(0, 0, 1, 1, "v1"))));
        assertEquals(2, h.events.size(), h.events.toString());
        assertTrue(h.events.get(0).isBase() && h.events.get(0).changes().isEmpty() && h.events.get(0).s() == 0L);
        assertFalse(h.events.get(1).isBase());
        assertEquals(FullChainWatch.Phase.S3_STREAMING, h.phase());
        assertFalse(h.watch.baseOwed());
        assertFalse(h.watch.positionUnknown());
    }

    private static CommitNotification deleteDelta(KeyPair key, int gid, long from, long to, long epoch)
            throws Exception {
        ConfigDelta unbound = new ConfigDelta(from, to, List.of(new ConfigMutation.Delete(FcvHarness.KEY)), null,
                epoch, new byte[0]);
        byte[] sig = sign(key, ChainAttestation.shardBoundPayload(gid, WatchCursor.INITIAL_TOPOLOGY_EPOCH, 100L,
                unbound));
        return new CommitNotification(to, 100L, ChainAttestation.shardBound(gid, unbound, sig));
    }

    /** A genuine attested base at {@code seq} in which the watched key no longer exists. */
    private static List<EdgeFrame> emptyBase(KeyPair key, long watchId, int gid, long seq, long signingEpoch)
            throws Exception {
        HamtMap<String, VersionedValue> data = HamtMap.empty();
        data = data.put("/unrelated", new VersionedValue("x".getBytes(StandardCharsets.UTF_8), seq, 0L));
        byte[] body = EdgeSnapshotCodec.serialize(new ConfigSnapshot(data, seq, 0L));
        byte[] payload = ChainAttestation.BaseAttestation.signingPayload(gid, WatchCursor.INITIAL_TOPOLOGY_EPOCH,
                seq, signingEpoch, 100L, ChainAttestation.sha256Prefix(body, body.length));
        body = EdgeSnapshotCodec.appendBaseAttestation(body, new ChainAttestation.BaseAttestation(gid,
                WatchCursor.INITIAL_TOPOLOGY_EPOCH, seq, signingEpoch, 100L, sign(key, payload)));
        List<EdgeFrame> frames = new ArrayList<>();
        List<EdgeFrame.SnapshotChunk> chunks = EdgeSnapshotCodec.chunk(body, 64);
        frames.add(new EdgeFrame.WatchSnapshotBegin(watchId, gid, seq, chunks.size(), body.length));
        for (EdgeFrame.SnapshotChunk c : chunks) {
            frames.add(new EdgeFrame.WatchSnapshotChunk(watchId, gid, c.index(), c.bytes()));
        }
        frames.add(new EdgeFrame.WatchSnapshotEnd(watchId, gid, seq));
        return frames;
    }

    private static byte[] sign(KeyPair key, byte[] payload) throws Exception {
        Signature sig = Signature.getInstance("Ed25519");
        sig.initSign(key.getPrivate());
        sig.update(payload);
        return sig.sign();
    }
}
