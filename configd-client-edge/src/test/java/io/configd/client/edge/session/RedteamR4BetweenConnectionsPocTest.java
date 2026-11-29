package io.configd.client.edge.session;

import io.configd.client.CursorStore;
import io.configd.client.GapUnrecoverableException;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.InMemoryEpochStore;
import io.configd.client.UnavailableException;
import io.configd.client.edge.ConfigChange;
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

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.Signature;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Red-team round 4 PoCs on the {@link FullChainWatch} state machine, driven deterministically on the manual
 * executor of {@link FcvHarness} (used only as a driver; none of its own assertions are relied on).
 */
class RedteamR4BetweenConnectionsPocTest {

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

    /**
     * W8-4a rule 9: an unreadable persisted cursor is a forced re-bootstrap (from-now plus with_initial_snapshot),
     * never a silent from-now. The marker lives only in the {@code Connecting(rebootstrap)} state; floors stay empty
     * (nothing was readable to floor), and {@code connectionDown} rebuilds the backoff from
     * {@code carriedRebootstrap()}, which is {@code false} in S1/S2/S3. So a relay that drops the first connection
     * after WATCH_CREATED and before the base makes the second WATCH_CREATE a plain from-now resume, and one signed
     * "now" anchors the shard: the base is never delivered and everything since the last durable save is skipped.
     */
    @Test
    void anUnreadableCursorsReBootstrapIsLostWhenTheRelayDropsTheConnectionBeforeTheBase() throws Exception {
        KeyPair key = FcvHarness.ed25519();
        UnreadableOnce store = new UnreadableOnce();
        FcvHarness h = new FcvHarness(key, "watch-k", store, new InMemoryEpochStore());

        FakeLink c1 = new FakeLink("c1");
        h.post(new FullChainWatch.ReaderStarting(c1));
        h.post(new FullChainWatch.ConnectionUp(c1));
        boolean firstAsksForBase = c1.lastCreate().withInitialSnapshot();
        h.post(new FullChainWatch.Frame(c1, FcvHarness.created(c1.watchId(), EdgeFrame.Mode.SNAPSHOT_FIRST, 0)));
        // Relay: close the connection before the base is sent.
        h.post(new FullChainWatch.ConnectionDown(c1, new UnavailableException("edge connection closed by server")));
        h.post(new FullChainWatch.BackoffStarted());
        h.post(new FullChainWatch.BackoffExpired());

        FakeLink c2 = new FakeLink("c2");
        h.post(new FullChainWatch.ReaderStarting(c2));
        h.post(new FullChainWatch.ConnectionUp(c2));
        EdgeFrame.WatchCreate second = c2.lastCreate();
        // Escalation: what the honest server does with that from-now WATCH_CREATE (TAIL + signed "now").
        h.post(new FullChainWatch.Frame(c2, FcvHarness.created(c2.watchId(), EdgeFrame.Mode.TAIL, 0)));
        h.post(new FullChainWatch.Frame(c2, h.progress(c2.watchId(), 0, 50, 50, FcvHarness.T0 + 100)));
        h.pump();
        System.out.println("[R4-rule9] first WATCH_CREATE with_initial_snapshot=" + firstAsksForBase
                + "; second with_initial_snapshot=" + second.withInitialSnapshot() + " cursor=" + second.cursor()
                + "; after signed now: phase=" + h.phase() + " cursor[0]=" + h.cursorOf(0) + " events="
                + h.events + " errors=" + h.errors + " persisted=" + store.load("watch-k"));

        assertTrue(firstAsksForBase, "control: the first connection does ask for the base");
        assertTrue(second.withInitialSnapshot(),
                "W8-4a rule 9/10: the reconnect after an unreadable cursor must still ask for the signed base;"
                        + " observed a silent from-now resume, anchored at cursor " + h.cursorOf(0)
                        + " with no base delivered");
    }

    /**
     * A relay withholds a signed DELETE of the watched key and forges the unsigned WATCH_CANCELED(GAP_UNRECOVERABLE)
     * instead. The client re-bootstraps; the honest server sends a genuine base that no longer holds the key. A base
     * is delivered as PUT changes only, with no marker that it replaces the application's state, so the deletion
     * never reaches the application and the watch stays healthy: the deleted value lives on in the app.
     */
    @Test
    void aForgedGapPlusAGenuineBaseHidesADeleteFromTheApplication() throws Exception {
        KeyPair key = FcvHarness.ed25519();
        FcvHarness h = new FcvHarness(key);

        FakeLink c1 = new FakeLink("c1");
        h.post(new FullChainWatch.ReaderStarting(c1));
        h.post(new FullChainWatch.ConnectionUp(c1));
        h.post(new FullChainWatch.Frame(c1, FcvHarness.created(c1.watchId(), EdgeFrame.Mode.TAIL, 0)));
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
        h.post(new FullChainWatch.Frame(c2, FcvHarness.created(w2, EdgeFrame.Mode.SNAPSHOT_FIRST, 0)));
        for (EdgeFrame f : emptyBase(key, w2, 0, 3, 3)) {
            h.post(new FullChainWatch.Frame(c2, f));
        }
        h.post(new FullChainWatch.Frame(c2, h.progress(w2, 0, 3, 3, FcvHarness.T0 + 2)));
        h.pump();

        List<ConfigChange> seen = new ArrayList<>();
        h.events.forEach(e -> seen.addAll(e.changes()));
        boolean deleteSeen = seen.stream().anyMatch(c -> c.key().equals(FcvHarness.KEY) && c.isDelete());
        System.out.println("[R4-hidden-delete] withheld=" + withheldDelete.seq() + " phase=" + h.phase()
                + " cursor[0]=" + h.cursorOf(0) + " changes=" + seen + " errors=" + h.errors);
        assertTrue(deleteSeen || !h.errors.isEmpty(),
                "the key deleted at S=3 must reach the app as a DELETE (or the base must tell the app to replace"
                        + " its state); observed: healthy watch at cursor " + h.cursorOf(0)
                        + ", the app still holds the deleted value");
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

    @SuppressWarnings("unused")
    private static Optional<WatchCursor> none() {
        return Optional.empty();
    }
}
