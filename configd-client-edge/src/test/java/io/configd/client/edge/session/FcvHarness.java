package io.configd.client.edge.session;

import io.configd.client.ConfigdException;
import io.configd.client.CursorStore;
import io.configd.client.EpochStore;
import io.configd.client.HostileServerLimits;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.InMemoryEpochStore;
import io.configd.client.edge.WatchEvent;
import io.configd.client.edge.WatchTarget;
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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A {@link FullChainWatch} on a manual executor and a manual clock: every lane (loop, outbound, persistence,
 * delivery) runs on the calling thread when {@link #pump()} is called, so a sequence of events is replayed
 * deterministically and the machine's loop-confined state can be read between events.
 */
final class FcvHarness {

    static final String KEY = "/watched";
    static final long MAX_STALE_MS = 10_000;
    static final long T0 = 1_000_000L;

    final ManualExecutor exec = new ManualExecutor();
    final AtomicLong now = new AtomicLong(T0);
    final KeyPair key;
    final CursorStore cursors;
    final EpochStore epochs;
    final FullChainWatch watch;
    final List<WatchEvent> events = new ArrayList<>();
    final List<Throwable> errors = new ArrayList<>();
    private long nextWatchId = 1000;
    private KeyPair forger;

    FcvHarness(KeyPair key) {
        this(key, null, new InMemoryCursorStore(), new InMemoryEpochStore());
    }

    FcvHarness(KeyPair key, String cursorKey, CursorStore cursors, EpochStore epochs) {
        this(key, cursorKey, cursors, epochs, HostileServerLimits.defaults());
    }

    FcvHarness(KeyPair key, String cursorKey, CursorStore cursors, EpochStore epochs, HostileServerLimits limits) {
        this(key, cursorKey, cursors, epochs, limits, WatchTarget.key(KEY).with(WatchTarget.Flag.FULL_CHAIN_VERIFY),
                null, Long.MAX_VALUE);
    }

    /** The subscriber's subscription, so a test that started with no demand can grant it later. */
    volatile Flow.Subscription subscription;

    /**
     * The general form: any full_chain_verify {@code target}, a {@code minter} for watch_ids ({@code null}: the
     * harness counter from 1000), and the subscriber's {@code initialDemand} (0: it requests nothing).
     */
    FcvHarness(KeyPair key, String cursorKey, CursorStore cursors, EpochStore epochs, HostileServerLimits limits,
               WatchTarget target, java.util.function.LongSupplier minter, long initialDemand) {
        this.key = key;
        this.cursors = cursors;
        this.epochs = epochs;
        this.watch = new FullChainWatch(target,
                SignedChainVerifier.verifying(key.getPublic(), epochs), limits, cursors,
                cursorKey, Optional.empty(), exec, minter != null ? minter : () -> nextWatchId++);
        watch.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                subscription = s;
                if (initialDemand > 0) {
                    s.request(initialDemand);
                }
            }

            @Override
            public void onNext(WatchEvent item) {
                events.add(item);
            }

            @Override
            public void onError(Throwable t) {
                errors.add(t);
            }

            @Override
            public void onComplete() {
            }
        });
        post(new FullChainWatch.Arm(MAX_STALE_MS, now::get));
    }

    static KeyPair ed25519() throws Exception {
        return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    }

    void post(FullChainWatch.Event event) {
        watch.post(event);
        pump();
    }

    void pump() {
        exec.runAll();
    }

    FullChainWatch.Phase phase() {
        return watch.phase();
    }

    /** The loop's cursor component for {@code gid} (-1: absent); {@code Watch.cursor()} is watch.cursorVector(). */
    long cursorOf(int gid) {
        return watch.liveCursor().components().stream().filter(c -> c.gid() == gid)
                .mapToLong(WatchCursor.Component::s).findFirst().orElse(-1L);
    }

    void close() {
        post(new FullChainWatch.Close(new CompletableFuture<>()));
    }

    // ---- frames -----------------------------------------------------------------------------------------------

    static EdgeFrame.WatchCreated created(long watchId, EdgeFrame.Mode mode, int... gids) {
        List<EdgeFrame.ShardMode> modes = new ArrayList<>();
        for (int g : gids) {
            modes.add(new EdgeFrame.ShardMode(g, 0, mode));
        }
        return new EdgeFrame.WatchCreated(watchId, modes);
    }

    /** The serving node's W8-4d coverage statement for {@code watchId}: it covers exactly {@code gids}. */
    EdgeFrame.WatchSnapshotChunk coverage(long watchId, int... gids) throws Exception {
        return coverageSignedBy(key, watchId, gids);
    }

    /** The same statement signed by another key: it never verifies. */
    EdgeFrame.WatchSnapshotChunk forgedCoverage(long watchId, int... gids) throws Exception {
        return coverageSignedBy(forger(), watchId, gids);
    }

    static EdgeFrame.WatchSnapshotChunk coverageSignedBy(KeyPair signer, long watchId, int... gids)
            throws Exception {
        return coverageAt(signer, WatchCursor.INITIAL_TOPOLOGY_EPOCH, watchId, gids);
    }

    /** The coverage statement of a serving node at topology epoch {@code epoch}. */
    EdgeFrame.WatchSnapshotChunk coverageAt(long epoch, long watchId, int... gids) throws Exception {
        return coverageAt(key, epoch, watchId, gids);
    }

    private static EdgeFrame.WatchSnapshotChunk coverageAt(KeyPair signer, long epoch, long watchId, int... gids)
            throws Exception {
        byte[] sig = sign(signer, ChainAttestation.SignedCoverage.signingPayload(epoch, gids, watchId));
        return new EdgeFrame.WatchSnapshotChunk(watchId, ChainAttestation.COVERAGE_CHUNK_GID,
                ChainAttestation.COVERAGE_CHUNK_INDEX, new ChainAttestation.SignedCoverage(gids, sig).encodeValue());
    }

    /** What an honest server sends first on {@code link}: WATCH_CREATED for {@code gids}, then their coverage. */
    void open(FakeLink link, EdgeFrame.Mode mode, int... gids) throws Exception {
        post(new FullChainWatch.Frame(link, created(link.watchId(), mode, gids)));
        post(new FullChainWatch.Frame(link, coverage(link.watchId(), gids)));
    }

    /** A serving-node re-signed delta {@code from -> to} for {@code gid} at signing epoch {@code epoch}. */
    CommitNotification delta(int gid, long from, long to, long epoch, String value) throws Exception {
        return delta(gid, from, to, epoch, value.getBytes(StandardCharsets.UTF_8));
    }

    /** As {@link #delta(int, long, long, long, String)} with raw value bytes. */
    CommitNotification delta(int gid, long from, long to, long epoch, byte[] value) throws Exception {
        ConfigDelta unbound = new ConfigDelta(from, to,
                List.of(new ConfigMutation.Put(KEY, value)), null, epoch, new byte[0]);
        byte[] sig = sign(key, ChainAttestation.shardBoundPayload(gid, WatchCursor.INITIAL_TOPOLOGY_EPOCH, 100L,
                unbound));
        return new CommitNotification(to, 100L, ChainAttestation.shardBound(gid, unbound, sig));
    }

    /** The same delta signed by another key: it never verifies. */
    CommitNotification forgedDelta(int gid, long from, long to, long epoch) throws Exception {
        ConfigDelta unbound = new ConfigDelta(from, to,
                List.of(new ConfigMutation.Put(KEY, "forged".getBytes(StandardCharsets.UTF_8))), null, epoch,
                new byte[0]);
        byte[] sig = sign(forger(), ChainAttestation.shardBoundPayload(gid, WatchCursor.INITIAL_TOPOLOGY_EPOCH,
                100L, unbound));
        return new CommitNotification(to, 100L, ChainAttestation.shardBound(gid, unbound, sig));
    }

    private KeyPair forger() throws Exception {
        if (forger == null) {
            forger = ed25519();
        }
        return forger;
    }

    static EdgeFrame.Notify notifyOf(CommitNotification... n) {
        return new EdgeFrame.Notify(List.of(n));
    }

    EdgeFrame.WatchSnapshotChunk progress(long watchId, int gid, long latestSeq, long signingEpoch,
                                          long serverNowMillis) throws Exception {
        byte[] payload = ChainAttestation.SignedProgress.signingPayload(gid, WatchCursor.INITIAL_TOPOLOGY_EPOCH,
                latestSeq, signingEpoch, serverNowMillis, watchId);
        ChainAttestation.SignedProgress p = new ChainAttestation.SignedProgress(latestSeq, signingEpoch,
                serverNowMillis, sign(key, payload));
        return new EdgeFrame.WatchSnapshotChunk(watchId, gid, ChainAttestation.PROGRESS_CHUNK_INDEX, p.encodeValue());
    }

    /** An attested base for {@code gid} at {@code seq} with value {@code value}; {@code signer} null: unsigned. */
    List<EdgeFrame> base(long watchId, int gid, long seq, long signingEpoch, String value, boolean attested)
            throws Exception {
        return baseAt(WatchCursor.INITIAL_TOPOLOGY_EPOCH, watchId, gid, seq, signingEpoch, value, attested);
    }

    /** As {@link #base}, attested by a serving node at topology epoch {@code topologyEpoch}. */
    List<EdgeFrame> baseAt(long topologyEpoch, long watchId, int gid, long seq, long signingEpoch, String value,
                           boolean attested) throws Exception {
        HamtMap<String, VersionedValue> data = HamtMap.empty();
        data = data.put(KEY, new VersionedValue(value.getBytes(StandardCharsets.UTF_8), seq, 0L));
        byte[] body = EdgeSnapshotCodec.serialize(new ConfigSnapshot(data, seq, 0L));
        if (attested) {
            byte[] payload = ChainAttestation.BaseAttestation.signingPayload(gid, topologyEpoch,
                    seq, signingEpoch, 100L, ChainAttestation.sha256Prefix(body, body.length));
            body = EdgeSnapshotCodec.appendBaseAttestation(body, new ChainAttestation.BaseAttestation(gid,
                    topologyEpoch, seq, signingEpoch, 100L, sign(key, payload)));
        }
        List<EdgeFrame> frames = new ArrayList<>();
        List<EdgeFrame.SnapshotChunk> chunks = EdgeSnapshotCodec.chunk(body, 64);
        frames.add(new EdgeFrame.WatchSnapshotBegin(watchId, gid, seq, chunks.size(), body.length));
        for (EdgeFrame.SnapshotChunk c : chunks) {
            frames.add(new EdgeFrame.WatchSnapshotChunk(watchId, gid, c.index(), c.bytes()));
        }
        frames.add(new EdgeFrame.WatchSnapshotEnd(watchId, gid, seq));
        return frames;
    }

    static EdgeFrame.WatchEvent unsignedEvent(long watchId) {
        return new EdgeFrame.WatchEvent(watchId, 0, 1L, 1L, List.of(EdgeFrame.WatchChange.put(KEY, new byte[]{1})));
    }

    private static byte[] sign(KeyPair key, byte[] payload) throws Exception {
        Signature sig = Signature.getInstance("Ed25519");
        sig.initSign(key.getPrivate());
        sig.update(payload);
        return sig.sign();
    }

    // ---- doubles ----------------------------------------------------------------------------------------------

    /** Runs submitted tasks only when asked, in submission order, on the asking thread. */
    static final class ManualExecutor implements Executor {
        private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();

        @Override
        public void execute(Runnable task) {
            tasks.add(task);
        }

        void runAll() {
            Runnable t;
            while ((t = tasks.poll()) != null) {
                t.run();
            }
        }
    }

    /** A connection double: records what the watch sends and whether (and with what) it failed the connection. */
    static final class FakeLink implements WatchLink {
        final String name;
        final List<EdgeFrame> sent = new java.util.concurrent.CopyOnWriteArrayList<>();
        final CompletableFuture<Void> closed = new CompletableFuture<>();
        volatile ConfigdException failure;

        FakeLink(String name) {
            this.name = name;
        }

        @Override
        public void send(EdgeFrame frame, byte version) throws IOException {
            if (closed.isDone()) {
                throw new IOException(name + " is closed");
            }
            sent.add(frame);
        }

        @Override
        public synchronized void fail(ConfigdException error) {
            if (failure == null) {
                failure = error;
            }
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
        public CompletableFuture<Void> closedFuture() {
            return closed;
        }

        EdgeFrame.WatchCreate lastCreate() {
            for (int i = sent.size() - 1; i >= 0; i--) {
                if (sent.get(i) instanceof EdgeFrame.WatchCreate c) {
                    return c;
                }
            }
            return null;
        }

        long watchId() {
            EdgeFrame.WatchCreate c = lastCreate();
            return c == null ? -1L : c.watchId();
        }

        @Override
        public String toString() {
            return name;
        }
    }
}
