package io.configd.client.edge.session;

import io.configd.client.ChainVerificationException;
import io.configd.client.ConfigdException;
import io.configd.client.CursorStore;
import io.configd.client.UnavailableException;
import io.configd.client.edge.ConfigChange;
import io.configd.client.edge.InboundFrameHandler;
import io.configd.client.edge.WatchEvent;
import io.configd.client.edge.WatchTarget;
import io.configd.distribution.CommitNotification;
import io.configd.distribution.wire.ChainAttestation;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.EdgeSnapshotCodec;
import io.configd.distribution.wire.WatchCursor;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigMutation;
import io.configd.store.ConfigSnapshot;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Watch state machine over one connection: one watch_id, potentially multi-shard. Driver merge: dedup by
 * (gid,S), advance per-shard cursors, per-key/per-shard-ordered events only. Request(n) backpressure.
 *
 * <p><b>full_chain_verify</b> (RFC 02 W8-4a / W8-4b) is a separate, fail-closed state machine: the watch always
 * negotiates {@code signed_base} (bit3) and {@code shard_bound} (bit4) and accepts only (a) {@code NOTIFY} deltas
 * whose shard-bound signature verifies, which advance {@code cursor[gid]} by their signed {@code toVersion} and
 * must link to it ({@code fromVersion == cursor[gid]}), and (b) catch-up snapshots whose base attestation
 * verifies. {@code WATCH_EVENT} and an unattested snapshot are terminal {@link ChainVerificationException}s;
 * {@code WATCH_PROGRESS} never moves the cursor (it is unsigned). A redelivered delta ({@code S <= cursor[gid]})
 * is dropped before any check. The cursor is persisted before the epoch high-water. A forced re-bootstrap keeps
 * each shard's pre-re-bootstrap position as a floor no base may fall below (W8-4b). Freshness comes only from
 * {@code signed_progress} (bit5, W8-4c): a shard that has not been caught up with a verified, nonce-bound progress
 * statement within the maximum staleness ends the watch with {@link io.configd.client.StaleStreamException}.
 */
public final class WatchSession implements InboundFrameHandler, Flow.Publisher<WatchEvent> {

    private static final byte WIRE = EdgeFrameCodec.EDGE_WIRE_VERSION_V2;
    private static final int DELIVERY_BUFFER_CAP = 4096;

    private final WatchTarget target;
    private final SignedChainVerifier verifier;
    private final io.configd.client.HostileServerLimits limits;
    private final CursorStore cursorStore;
    private final String cursorKey;

    private final AtomicLong watchIdSeq = new AtomicLong(1);
    private volatile java.util.function.LongSupplier watchIdMinter = watchIdSeq::getAndIncrement;
    private volatile long watchId;
    private volatile EdgeConnection connection;
    private volatile boolean forceRebootstrap;

    private volatile java.util.function.Consumer<ConfigdException> onWatchTerminal = this::failConnection;
    private volatile java.util.function.LongConsumer onWatchIdAssigned = id -> {
    };
    private volatile boolean resetCursorOnConnect;

    private final boolean fullChain;
    /** The flags sent on the current connection's WATCH_CREATE (reader-thread read after onConnected). */
    private volatile int negotiatedFlags;
    /** The topology epoch of the cursor sent on the current connection (binds the W8-4a/W8-4b signatures). */
    private volatile long topologyEpoch = WatchCursor.INITIAL_TOPOLOGY_EPOCH;
    /** Reader-thread-only: WATCH_CREATED seen on the current connection. */
    private boolean createdOnConnection;

    /**
     * full_chain_verify: per shard, the position held before the last forced re-bootstrap cleared the cursor. Until a
     * base at or above it is accepted, no base below it and no delta is accepted for that shard (W8-4b).
     */
    private final Map<Integer, Long> rebootstrapFloor = new ConcurrentHashMap<>();

    // W8-4c signed progress. Per connection: the last verified statement per shard (monotonic). Per watch: the
    // wall-clock instant each covered shard stops being fresh, and a statement the cursor has not caught up with yet.
    private final Map<Integer, Long> progressLatestSeq = new ConcurrentHashMap<>();
    private final Map<Integer, Long> progressServerNow = new ConcurrentHashMap<>();
    private final Map<Integer, ChainAttestation.SignedProgress> pendingProgress = new ConcurrentHashMap<>();
    private final Map<Integer, Long> freshUntil = new ConcurrentHashMap<>();
    private volatile long maxStalenessMs = io.configd.client.ConfigdClientConfig.DEFAULT_FULL_CHAIN_MAX_STALENESS
            .toMillis();
    private volatile java.util.function.LongSupplier wallClock = System::currentTimeMillis;
    /** Until the first WATCH_CREATED, the whole watch's freshness deadline. */
    private volatile long watchFreshUntil = Long.MAX_VALUE;
    private final AtomicBoolean staleFired = new AtomicBoolean(false);
    private volatile java.util.concurrent.ScheduledFuture<?> freshnessTask;

    private final ConcurrentHashMap<Integer, Long> cursor = new ConcurrentHashMap<>();
    private final Map<Integer, SnapshotReassembler> catchUp = new ConcurrentHashMap<>();

    private final java.util.concurrent.CompletableFuture<Void> created = new java.util.concurrent.CompletableFuture<>();
    private final java.util.concurrent.CompletableFuture<Void> watchTerminal = new java.util.concurrent.CompletableFuture<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    /** Set by {@link #close()}: only then is a {@code WATCH_CANCELED(SERVER_SHUTDOWN)} the ack of our own cancel. */
    private final AtomicBoolean cancelRequested = new AtomicBoolean(false);

    private final AtomicReference<Flow.Subscriber<? super WatchEvent>> subscriber = new AtomicReference<>();
    private final Object deliverLock = new Object();
    private final ArrayDeque<WatchEvent> buffer = new ArrayDeque<>();
    private long demand;       // guarded by deliverLock
    private boolean cancelled; // guarded by deliverLock
    private final java.util.concurrent.LinkedBlockingQueue<WatchEvent> blockingQueue =
            new java.util.concurrent.LinkedBlockingQueue<>();

    public WatchSession(WatchTarget target, SignedChainVerifier verifier,
                        io.configd.client.HostileServerLimits limits,
                        CursorStore cursorStore, String cursorKey, Optional<WatchCursor> resumeFrom) {
        this.target = target;
        this.verifier = verifier;
        this.limits = limits;
        this.cursorStore = cursorStore;
        this.cursorKey = cursorKey;
        this.demand = Long.MAX_VALUE; // unbounded until a reactive subscriber takes control
        this.fullChain = target.fullChainVerify();
        if (fullChain && !verifier.isVerifying()) {
            throw new IllegalArgumentException(
                    "a full_chain_verify watch requires a verifying SignedChainVerifier (configure verifyWith)");
        }
        if (fullChain) {
            verifier.bindWatchScope(cursorKey);
            // The watch_id doubles as the W8-4c client nonce, so it must be unpredictable, not a counter.
            java.security.SecureRandom nonces = new java.security.SecureRandom();
            this.watchIdMinter = nonces::nextLong;
        }
        // Seed the cursor: an explicit resume, else the persisted cursor, else from-now (empty). A persisted
        // cursor that exists but cannot be read is NOT from-now: resuming at "now" would silently skip every change
        // since the last durable save, so the watch re-bootstraps with a (signed, in verify mode) snapshot.
        WatchCursor start;
        if (resumeFrom.isPresent()) {
            start = resumeFrom.get();
        } else if (cursorKey == null) {
            start = WatchCursor.fromNow();
        } else {
            CursorStore.Loaded loaded = cursorStore.loadChecked(cursorKey);
            switch (loaded.status()) {
                case PRESENT -> start = loaded.cursor();
                case UNREADABLE -> {
                    forceRebootstrap = true;
                    start = WatchCursor.fromNow();
                }
                default -> start = WatchCursor.fromNow();
            }
        }
        for (WatchCursor.Component c : start.components()) {
            cursor.put(c.gid(), c.s());
        }
    }

    /** The current live cursor vector (a snapshot). */
    public WatchCursor cursorVector() {
        return buildCursor();
    }

    /** Completes when the watch is authorized and live (WATCH_CREATED), or exceptionally on a terminal. */
    public java.util.concurrent.CompletableFuture<Void> created() {
        return created;
    }

    /**
     * Completes exceptionally when this watch permanently ends — a per-watch reject, or its (dedicated)
     * connection giving up — and normally on {@link #close()}. Unlike a dedicated session's connection terminal,
     * this fires for a watch terminated on a SHARED connection whose siblings keep streaming.
     */
    public java.util.concurrent.CompletableFuture<Void> watchTerminal() {
        return watchTerminal;
    }

    /** Blocks up to {@code timeoutMs} for the next event, or null if none (drains the blocking facade queue). */
    public WatchEvent poll(long timeoutMs) throws InterruptedException {
        WatchEvent e = blockingQueue.poll(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        EdgeConnection c = connection;
        if (c != null) {
            c.wakeReader(); // a drained blocking consumer un-parks the (backpressure-gated) reader
        }
        return e;
    }

    public long watchId() {
        return watchId;
    }

    /** True iff this is a full_chain_verify watch (W8-4a), which never shares a connection. */
    public boolean fullChainVerify() {
        return fullChain;
    }

    public void close() {
        cancelRequested.set(true);
        // Not under deliverLock: drain() holds it across the subscriber's onNext, and an onNext that waits for
        // another thread's close() must not deadlock. An event racing the app's own cancel is harmless.
        closed.set(true);
        watchTerminal.complete(null); // a user cancel is a normal end
        EdgeConnection c = connection;
        if (c != null) {
            try {
                c.send(new EdgeFrame.WatchCancel(watchId), WIRE); // best-effort cancel
            } catch (IOException ignored) {
                // the connection is going away anyway
            }
        }
    }

    /** Called by the client when the session permanently gave up: error the stream. */
    public void onClientGaveUp(ConfigdException error) {
        if (!created.isDone()) {
            created.completeExceptionally(error);
        }
        watchTerminal.completeExceptionally(error);
        failSubscriber(error);
    }

    /**
     * Switches this watch to shared-connection mode: it (re)starts from-now on every (re)connect (no independent
     * resume on a shared drain) and routes its own terminals to {@code perWatchTerminator} — which
     * ends only this watch and leaves the connection + sibling watches alive — instead of failing the
     * whole connection.
     */
    public void shareOn(java.util.function.Consumer<ConfigdException> perWatchTerminator,
                        java.util.function.LongConsumer watchIdSink,
                        java.util.function.LongSupplier watchIdMinter) {
        this.resetCursorOnConnect = true;
        this.onWatchTerminal = perWatchTerminator;
        this.onWatchIdAssigned = watchIdSink;   // register the (fresh) watch_id BEFORE the WATCH_CREATE is sent
        this.watchIdMinter = watchIdMinter;     // mint from the connection-shared sequence (unique per connection)
    }

    /** Ends only this watch's consumer (reactive subscriber / awaitCreated) without touching the connection. */
    public void errorStream(ConfigdException error) {
        synchronized (deliverLock) {
            closed.set(true); // under deliverLock: no event is emitted once the end is visible (see emit)
        }
        if (!created.isDone()) {
            created.completeExceptionally(error);
        }
        watchTerminal.completeExceptionally(error);
        failSubscriber(error);
    }

    /** Re-creates this watch on the SAME connection (a shared-connection Gap/Stale re-bootstrap). */
    public void reBootstrapOnSameConnection(EdgeConnection conn) {
        forceRebootstrap = true;
        onConnected(conn);
    }

    public boolean isClosed() {
        return closed.get();
    }

    /** True once the application cancelled this watch ({@link #close()}), so a cancel-ack is expected. */
    boolean cancelRequested() {
        return cancelRequested.get();
    }

    @Override
    public void subscribe(Flow.Subscriber<? super WatchEvent> sub) {
        java.util.Objects.requireNonNull(sub, "subscriber");
        synchronized (deliverLock) {
            if (subscriber.get() != null) {
                sub.onSubscribe(new NoopSubscription());
                sub.onError(new IllegalStateException("a watch supports a single reactive subscriber"));
                return;
            }
            // Move any events buffered before this subscribe (blocking-facade mode) into the reactive buffer,
            // preserving order, THEN publish the subscriber so emit() routes subsequent events to the buffer.
            WatchEvent e;
            while ((e = blockingQueue.poll()) != null) {
                buffer.addLast(e);
            }
            demand = 0;
            subscriber.set(sub);
        }
        sub.onSubscribe(new ReactiveSubscription());
    }

    private final class ReactiveSubscription implements Flow.Subscription {
        @Override
        public void request(long n) {
            if (n <= 0) {
                failSubscriber(new IllegalArgumentException("request(n) requires n > 0"));
                return;
            }
            synchronized (deliverLock) {
                demand = demand + n < 0 ? Long.MAX_VALUE : demand + n;
            }
            drain();
            EdgeConnection c = connection;
            if (c != null) {
                c.wakeReader();
            }
        }

        @Override
        public void cancel() {
            synchronized (deliverLock) {
                cancelled = true;
            }
        }
    }

    private static final class NoopSubscription implements Flow.Subscription {
        @Override
        public void request(long n) {
        }

        @Override
        public void cancel() {
        }
    }

    /** (Re)creates the watch on a freshly authenticated connection (fresh watch_id, saved cursor). */
    public void onConnected(EdgeConnection conn) {
        if (closed.get() || watchTerminal.isDone()) {
            // The watch already ended (e.g. failed closed on staleness, W8-4c). Do NOT re-create it on a
            // background reconnect: that would resurrect a watch the application was already told is dead.
            return;
        }
        this.connection = conn;
        conn.pinVersion(WIRE);
        catchUp.clear();
        this.watchId = watchIdMinter.getAsLong();
        onWatchIdAssigned.accept(watchId); // register for demux BEFORE sending, so the reply routes race-free
        int flags = target.flagBits();
        if (fullChain) {
            // Always: any catch-up (initial, gap or demotion) must be attested, every delta gid-bound, and
            // freshness signed.
            flags |= EdgeFrame.WATCH_FLAG_SIGNED_BASE | EdgeFrame.WATCH_FLAG_SHARD_BOUND
                    | EdgeFrame.WATCH_FLAG_SIGNED_PROGRESS;
            progressLatestSeq.clear();
            progressServerNow.clear();
            pendingProgress.clear();
            if (!rebootstrapFloor.isEmpty()) {
                // A re-bootstrap is still waiting for a base: a reconnect asks for it again. Resuming would send
                // the pending shard at 0 without with_initial_snapshot, where no delta and no anchoring progress
                // may be accepted for it, so an honest server could never bring it back (W8-4a rule 10).
                forceRebootstrap = true;
            }
        }
        WatchCursor resume;
        if (forceRebootstrap) {
            // Re-bootstrap: drop the cursor, ask for a fresh snapshot + tail (the watch-plane-native recovery).
            forceRebootstrap = false;
            if (fullChain) {
                // An unsigned GAP/STALE terminal or a broken snapshot can trigger this; it must never let an older
                // (genuine) base roll the watch back, so remember where it was, live or persisted.
                cursor.forEach((g, s) -> rebootstrapFloor.merge(g, s, Math::max));
                if (cursorKey != null) {
                    CursorStore.Loaded persisted = cursorStore.loadChecked(cursorKey);
                    if (persisted.status() == CursorStore.Status.PRESENT) {
                        for (WatchCursor.Component c : persisted.cursor().components()) {
                            rebootstrapFloor.merge(c.gid(), c.s(), Math::max);
                        }
                    }
                }
            }
            cursor.clear();
            resume = WatchCursor.fromNow();
            flags |= EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT;
        } else if (resetCursorOnConnect) {
            // A shared-connection watch has no independent resume: always (re)start from-now, honoring
            // the target's own flags (e.g. WITH_INITIAL_SNAPSHOT).
            cursor.clear();
            resume = WatchCursor.fromNow();
        } else {
            resume = buildCursor();
        }
        this.negotiatedFlags = flags;
        this.topologyEpoch = resume.topologyEpoch();
        this.createdOnConnection = false;
        EdgeFrame.WatchCreate create = new EdgeFrame.WatchCreate(
                watchId, target.scope(), target.targetKindByte(), target.pathBytes(), resume, flags);
        try {
            conn.send(create, WIRE);
            conn.armIdleDeadline();
        } catch (IOException io) {
            conn.fail(new io.configd.client.UnavailableException("failed to send WATCH_CREATE: " + io.getMessage(), io));
        }
    }

    @Override
    public void onFrame(EdgeFrame frame) {
        try {
            if (fullChain) {
                onFullChainFrame(frame);
                return;
            }
            switch (frame) {
                case EdgeFrame.WatchCreated wc -> handleWatchCreated(wc);
                case EdgeFrame.WatchEvent we -> handleWatchEvent(we);
                case EdgeFrame.WatchProgress wp -> handleWatchProgress(wp);
                case EdgeFrame.WatchSnapshotBegin b -> reassemblerFor(b.gid()).begin(
                        new EdgeFrame.SnapshotBegin(b.snapshotSeq(), b.chunkCount(), b.totalBytes()));
                case EdgeFrame.WatchSnapshotChunk c -> reassemblerFor(c.gid()).chunk(
                        new EdgeFrame.SnapshotChunk(c.index(), c.bytes()));
                case EdgeFrame.WatchSnapshotEnd e -> handleWatchSnapshotEnd(e);
                default -> {
                    // Other frames (SUBSCRIBE_OK, a NOTIFY outside full_chain_verify, ...) do not belong to the
                    // trusted-edge watch plane; ignore benignly.
                }
            }
        } catch (io.configd.client.StaleStreamException stale) {
            failStaleClosed(stale);
        } catch (ChainVerificationException rejected) {
            if (fullChain) {
                // W8-4a rule 4 is terminal in every state. The reader runs before onConnected (connect() starts it
                // before doAuthenticate), so a frame can arrive while the connection reference is null or the
                // previous, already-terminal connection, where failConnection is a no-op and the terminal is lost.
                failStaleClosed(rejected);
            } else {
                onWatchTerminal.accept(rejected);
            }
        } catch (ConfigdException fatal) {
            onWatchTerminal.accept(fatal);
        }
    }

    /**
     * Fails the watch closed on a W8-4c staleness terminal, <b>unconditionally</b>. {@link #onWatchTerminal}
     * alone is not enough for a dedicated watch: it routes to {@link #failConnection}, whose
     * {@link EdgeConnection#fail} is a no-op when that connection already delivered a terminal - exactly the
     * state during a relay-forced re-bootstrap's reconnect gap. The staleness would then be swallowed while
     * {@code staleFired} stayed latched, so the watch neither failed closed nor ever retried: the relay could
     * withhold or freeze the stream forever with the application still believing its last state current. So the
     * app-visible terminal is delivered directly through {@link #errorStream} (which never depends on a live
     * connection), and the live connection, when present, is still failed to stop the session promptly. A
     * full_chain_verify {@link ChainVerificationException} takes the same path, for the same reason.
     */
    private void failStaleClosed(ConfigdException stale) {
        EdgeConnection c = connection;
        if (c != null) {
            c.fail(stale); // stop the session when the connection is live (the common, non-gap case)
        }
        errorStream(stale); // unconditional: completes watchTerminal and errors the subscriber, gap or not
    }

    /** The full_chain_verify dispatch (W8-4a): everything not provably from the key holder is refused. */
    private void onFullChainFrame(EdgeFrame frame) {
        switch (frame) {
            case EdgeFrame.WatchCreated wc -> {
                for (EdgeFrame.ShardMode sm : wc.shards()) {
                    if (sm.mode() == EdgeFrame.Mode.SNAPSHOT_FIRST
                            && (negotiatedFlags & EdgeFrame.WATCH_FLAG_SIGNED_BASE) == 0) {
                        throw new ChainVerificationException("SNAPSHOT_FIRST for shard "
                                + Integer.toUnsignedString(sm.gid()) + " without a negotiated signed base");
                    }
                }
                createdOnConnection = true;
                handleWatchCreated(wc);
                long deadline = wallClock.getAsLong() + maxStalenessMs;
                for (EdgeFrame.ShardMode sm : wc.shards()) {
                    freshUntil.putIfAbsent(sm.gid(), deadline);
                }
            }
            case EdgeFrame.WatchEvent we -> throw new ChainVerificationException(
                    "WATCH_EVENT on a full_chain_verify watch (shard " + Integer.toUnsignedString(we.gid())
                            + ", S " + we.s() + "): an unsigned, edge-filtered event is not accepted in this mode");
            case EdgeFrame.WatchProgress ignored -> {
                // Unsigned: advancing cursor[gid] on it would let an intermediary make the next genuine deltas
                // look redelivered and be dropped. Every commit arrives as a signed delta, so nothing is lost.
            }
            case EdgeFrame.WatchSnapshotBegin b -> {
                requireSignedBaseFor(b.gid(), "WATCH_SNAPSHOT_BEGIN");
                reassemblerFor(b.gid()).begin(new EdgeFrame.SnapshotBegin(b.snapshotSeq(), b.chunkCount(),
                        b.totalBytes()));
            }
            case EdgeFrame.WatchSnapshotChunk c when c.index() == ChainAttestation.PROGRESS_CHUNK_INDEX ->
                    handleSignedProgress(c);
            case EdgeFrame.WatchSnapshotChunk c -> {
                requireSignedBaseFor(c.gid(), "WATCH_SNAPSHOT_CHUNK");
                reassemblerFor(c.gid()).chunk(new EdgeFrame.SnapshotChunk(c.index(), c.bytes()));
            }
            case EdgeFrame.WatchSnapshotEnd e -> {
                requireSignedBaseFor(e.gid(), "WATCH_SNAPSHOT_END");
                handleSignedBaseEnd(e);
            }
            case EdgeFrame.Notify n -> handleFullChainNotify(n);
            default -> {
                // SUBSCRIBE_OK etc. do not belong to the watch plane; ignore benignly.
            }
        }
        checkFreshness();
    }

    /**
     * Arms W8-4c freshness enforcement: a shard not caught up with a verified signed progress statement within
     * {@code maxStalenessMs} (measured as {@code serverNowMillis + maxStalenessMs} against {@code wallClock}) ends
     * the watch. Checked on every frame and every {@code period} on {@code scheduler}, so a stream that goes
     * completely silent is caught too.
     */
    public void enforceFreshness(long maxStalenessMs, java.util.function.LongSupplier wallClock,
                                 java.util.concurrent.ScheduledExecutorService scheduler) {
        if (!fullChain) {
            return;
        }
        this.maxStalenessMs = maxStalenessMs;
        this.wallClock = wallClock;
        this.watchFreshUntil = wallClock.getAsLong() + maxStalenessMs;
        long period = Math.max(20L, Math.min(1_000L, maxStalenessMs / 4));
        this.freshnessTask = scheduler.scheduleAtFixedRate(() -> {
            try {
                checkFreshness();
            } catch (ConfigdException stale) {
                failStaleClosed(stale);
            }
        }, period, period, java.util.concurrent.TimeUnit.MILLISECONDS);
        watchTerminal.whenComplete((v, ex) -> freshnessTask.cancel(false));
    }

    private void checkFreshness() {
        // Stops only once the application has been TOLD the watch ended (watchTerminal), never on a bare flag:
        // anything that could set a flag without a terminal would otherwise switch W8-4c off silently.
        if (!fullChain || watchTerminal.isDone()) {
            return;
        }
        long now = wallClock.getAsLong();
        String staleShard = null;
        if (freshUntil.isEmpty()) {
            if (now > watchFreshUntil) {
                staleShard = "(none created yet)";
            }
        } else {
            for (Map.Entry<Integer, Long> e : freshUntil.entrySet()) {
                if (now > e.getValue()) {
                    staleShard = Integer.toUnsignedString(e.getKey());
                    break;
                }
            }
        }
        if (staleShard != null && staleFired.compareAndSet(false, true)) {
            throw new io.configd.client.StaleStreamException("full_chain_verify watch is stale: shard " + staleShard
                    + " has had no verified signed progress it caught up with for more than " + maxStalenessMs
                    + " ms (W8-4c) - the stream may be withheld, frozen or replayed");
        }
    }

    /**
     * W8-4c: verify one signed progress statement - signature over (gid, topologyEpoch, latestSeq, signingEpoch,
     * serverNowMillis, watch_id), latestSeq never regressing and serverNowMillis strictly advancing on this
     * connection - then mark the shard fresh once the cursor has reached latestSeq. A from-now shard with no
     * position yet is anchored at latestSeq: that is the signed meaning of "now".
     */
    private void handleSignedProgress(EdgeFrame.WatchSnapshotChunk c) {
        int gid = c.gid();
        if ((negotiatedFlags & EdgeFrame.WATCH_FLAG_SIGNED_PROGRESS) == 0) {
            throw new ChainVerificationException("signed progress on a watch that did not negotiate signed_progress");
        }
        requireCovered(gid, "signed progress");
        ChainAttestation.SignedProgress p;
        try {
            p = ChainAttestation.SignedProgress.decodeValue(c.bytes());
        } catch (IllegalArgumentException malformed) {
            throw new ChainVerificationException("malformed signed progress for shard "
                    + Integer.toUnsignedString(gid) + ": " + malformed.getMessage(), malformed);
        }
        if (c.watchId() != watchId) {
            throw new ChainVerificationException("signed progress for another watch_id");
        }
        verifier.verifyProgress(gid, topologyEpoch, p, watchId);
        Long prevSeq = progressLatestSeq.get(gid);
        if (prevSeq != null && p.latestSeq() < prevSeq) {
            throw new ChainVerificationException("signed progress of shard " + Integer.toUnsignedString(gid)
                    + " regressed: latestSeq " + p.latestSeq() + " < " + prevSeq);
        }
        Long prevNow = progressServerNow.get(gid);
        if (prevNow != null && p.serverNowMillis() <= prevNow) {
            throw new ChainVerificationException("signed progress of shard " + Integer.toUnsignedString(gid)
                    + " did not advance (serverNowMillis " + p.serverNowMillis() + " <= " + prevNow + "): replayed");
        }
        progressLatestSeq.put(gid, p.latestSeq());
        progressServerNow.put(gid, p.serverNowMillis());
        long known = cursor.get(gid);
        boolean fromNow = known == 0L && (negotiatedFlags & EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT) == 0
                && !rebootstrapFloor.containsKey(gid);
        if (fromNow && p.latestSeq() > 0L) {
            cursor.put(gid, p.latestSeq());
            verifier.advance(gid, p.signingEpoch());
            persistCursorThenEpochs();
        }
        pendingProgress.put(gid, p);
        settleProgress(gid);
    }

    /** Marks {@code gid} fresh if its cursor has reached the latest pending signed progress statement. */
    private void settleProgress(int gid) {
        ChainAttestation.SignedProgress p = pendingProgress.get(gid);
        if (p != null && cursor.getOrDefault(gid, 0L) >= p.latestSeq()) {
            pendingProgress.remove(gid, p);
            freshUntil.merge(gid, p.serverNowMillis() + maxStalenessMs, Math::max);
        }
    }

    private void requireSignedBaseFor(int gid, String frameName) {
        if ((negotiatedFlags & EdgeFrame.WATCH_FLAG_SIGNED_BASE) == 0) {
            throw new ChainVerificationException(frameName + " on a full_chain_verify watch that did not negotiate "
                    + "signed_base: an unauthenticated base state is not accepted");
        }
        requireCovered(gid, frameName);
    }

    private void requireCovered(int gid, String what) {
        if (!createdOnConnection) {
            throw new ChainVerificationException(what + " before WATCH_CREATED");
        }
        if (!cursor.containsKey(gid)) {
            throw new ChainVerificationException(what + " for shard " + Integer.toUnsignedString(gid)
                    + ", which this watch does not cover");
        }
    }

    @Override
    public void onCatchUp() {
        // DEMOTED_TO_CATCHUP: a snapshot flow heals us; keep the connection and ingest it.
    }

    @Override
    public void onPerWatch(ConfigdException watchError) {
        // A WATCH_CANCELED per-watch terminal (NOT_AUTHORIZED / GAP_UNRECOVERABLE / STALE_TOPOLOGY), classified
        // by the connection's dispatcher. On a dedicated connection this fails the whole connection (its only
        // watch) so the EdgeSession reconnect logic decides (Forbidden ⇒ terminal, Gap/Stale ⇒ re-bootstrap);
        // on a shared connection the installed terminator ends only this watch and leaves siblings streaming.
        onWatchTerminal.accept(watchError);
    }

    @Override
    public void onCancelAck() {
        if (cancelRequested.get()) {
            // The expected acknowledgement of our own WATCH_CANCEL (SERVER_SHUTDOWN on WATCH_CANCELED); the watch
            // is done. close() already completed watchTerminal; nothing more to do.
            closed.set(true);
            return;
        }
        // Not an ack: this client never sent WATCH_CANCEL. An honest server ends a watch this way when it refuses
        // to serve it (WatchMultiplexSink.close), and WATCH_CANCELED is unsigned, so a relay can forge it. Marking
        // the watch closed here ended it silently: no terminal, no re-create on reconnect, and the W8-4c staleness
        // check switched off. Treat it as the server ending the watch: retryable, routed like any other terminal.
        onWatchTerminal.accept(new UnavailableException(
                "the server ended the watch (SERVER_SHUTDOWN) without a WATCH_CANCEL from this client"));
    }

    @Override
    public void onTerminal(ConfigdException terminal) {
        if (terminal instanceof io.configd.client.GapUnrecoverableException
                || terminal instanceof io.configd.client.StaleTopologyException) {
            forceRebootstrap = true;
        }
        catchUp.clear();
    }

    @Override
    public boolean wantsMoreFrames() {
        // Park the reader (→ the server's slow-consumer governor demotes us) when the consumer, reactive or
        // blocking, has fallen a full buffer behind. Only one of the two queues is populated at a time.
        synchronized (deliverLock) {
            return buffer.size() < DELIVERY_BUFFER_CAP && blockingQueue.size() < DELIVERY_BUFFER_CAP;
        }
    }

    private void handleWatchCreated(EdgeFrame.WatchCreated wc) {
        for (EdgeFrame.ShardMode sm : wc.shards()) {
            cursor.putIfAbsent(sm.gid(), 0L); // record the covered shard set (from-now components at 0)
            // A SNAPSHOT_FIRST shard will be caught up by a WATCH_SNAPSHOT_* substream.
        }
        if (!created.isDone()) {
            created.complete(null);
        }
    }

    private void handleWatchEvent(EdgeFrame.WatchEvent we) {
        long known = cursor.getOrDefault(we.gid(), 0L);
        if (we.s() <= known) {
            return; // at-least-once dedup by (gid, S)
        }
        cursor.put(we.gid(), we.s());
        List<ConfigChange> changes = new ArrayList<>(we.changes().size());
        for (EdgeFrame.WatchChange ch : we.changes()) {
            changes.add(ch.isDelete()
                    ? ConfigChange.delete(ch.key(), we.s())
                    : ConfigChange.put(ch.key(), ch.value(), we.s()));
        }
        emit(new WatchEvent(we.gid(), we.s(), we.commitTs(), changes));
        ackAndPersist();
    }

    private void handleWatchProgress(EdgeFrame.WatchProgress wp) {
        for (WatchCursor.Component c : wp.cursor().components()) {
            cursor.merge(c.gid(), c.s(), Math::max); // advance idle components; never regress
        }
        ackAndPersist();
    }

    private void handleWatchSnapshotEnd(EdgeFrame.WatchSnapshotEnd e) {
        SnapshotReassembler r = reassemblerFor(e.gid());
        ConfigSnapshot snapshot = r.end(new EdgeFrame.SnapshotEnd(e.snapshotSeq())); // throws → failConnection
        catchUp.remove(e.gid());
        long seq = e.snapshotSeq();
        long known = cursor.getOrDefault(e.gid(), 0L);
        if (seq < known) {
            return; // backward snapshot — never regress
        }
        // Deliver the snapshot's (prefix-filtered) entries as PUT events for this shard, then resume tailing.
        List<ConfigChange> changes = new ArrayList<>();
        snapshot.data().forEach((key, vv) -> changes.add(ConfigChange.put(key, vv.valueUnsafe(), seq)));
        cursor.put(e.gid(), seq);
        if (!changes.isEmpty()) {
            emit(new WatchEvent(e.gid(), seq, 0L, changes));
        }
        ackAndPersist();
    }

    /**
     * W8-4a, per delta: drop a redelivery ({@code S <= cursor[gid]}) before any check, so a crash between the
     * cursor and epoch saves can never turn a resume into a replay reject; then verify the gid-bound signature and
     * epoch, require the unsigned {@code seq} to equal the signed {@code toVersion} and {@code fromVersion} to equal
     * {@code cursor[gid]} (a component still at 0 on a watch that did not request a base is from-now and is
     * anchored by its first verified delta), and only then advance the cursor by {@code toVersion}. Progress is persisted cursor-first even when a later delta in the
     * batch is rejected.
     */
    private void handleFullChainNotify(EdgeFrame.Notify n) {
        boolean advanced = false;
        try {
            for (CommitNotification notification : n.notifications()) {
                ConfigDelta delta = notification.delta();
                if (!ChainAttestation.isShardHintNonce(delta.nonce())) {
                    throw new ChainVerificationException("delta [" + delta.fromVersion() + "->" + delta.toVersion()
                            + "] is not shard-bound: a full_chain_verify watch requires the serving node's "
                            + "gid-bound signature (shard_bound)");
                }
                int gid = ChainAttestation.shardHintGid(delta.nonce());
                requireCovered(gid, "NOTIFY");
                long known = cursor.get(gid);
                if (notification.seq() <= known) {
                    continue; // at-least-once redelivery (W6-1)
                }
                if (known == 0L && rebootstrapFloor.getOrDefault(gid, 0L) > 0L) {
                    throw new ChainVerificationException("delta for shard " + Integer.toUnsignedString(gid)
                            + " before the base requested by a re-bootstrap from position "
                            + rebootstrapFloor.get(gid));
                }
                // Only a pure from-now component may be anchored by a delta. Once a base was requested the shard
                // starts at the attested base (or at version 0 if it is empty), so a delta cannot stand in for it.
                boolean anchoring = known == 0L
                        && (negotiatedFlags & EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT) == 0;
                verifier.verifyShardBound(gid, topologyEpoch, notification, anchoring);
                if (delta.toVersion() != notification.seq()) {
                    throw new ChainVerificationException("NOTIFY seq " + notification.seq()
                            + " disagrees with the signed toVersion " + delta.toVersion());
                }
                if (!anchoring && delta.fromVersion() != known) {
                    throw new ChainVerificationException("delta [" + delta.fromVersion() + "->" + delta.toVersion()
                            + "] does not link to cursor " + known + " of shard " + Integer.toUnsignedString(gid));
                }
                verifier.advance(gid, delta.epoch());
                cursor.put(gid, delta.toVersion());
                advanced = true;
                List<ConfigChange> matching = new ArrayList<>();
                for (ConfigMutation m : delta.mutations()) {
                    if (!target.matches(m.key())) {
                        continue;
                    }
                    matching.add(switch (m) {
                        case ConfigMutation.Put put ->
                                ConfigChange.put(put.key(), put.valueUnsafe(), delta.toVersion());
                        case ConfigMutation.Delete del -> ConfigChange.delete(del.key(), delta.toVersion());
                    });
                }
                if (!matching.isEmpty()) {
                    emit(new WatchEvent(gid, delta.toVersion(), notification.commitTimestampMillis(), matching));
                }
            }
        } finally {
            if (advanced) {
                persistCursorThenEpochs();
                for (Integer g : List.copyOf(pendingProgress.keySet())) {
                    settleProgress(g);
                }
            }
        }
    }

    /**
     * W8-4b: a catch-up snapshot on a full_chain_verify watch is accepted only with a base attestation whose
     * signature verifies and whose (gid, topologyEpoch, snapshotSeq) are exactly this substream's, in the TLV trailer
     * form. An older base on a live position is discarded. Otherwise a base below the position held before a forced
     * re-bootstrap, or attesting a signing epoch below the watch's or the client-wide high-water, is never applied
     * and the watch re-bootstraps. The snapshot is whole-shard (match-all); the target filters locally.
     */
    private void handleSignedBaseEnd(EdgeFrame.WatchSnapshotEnd e) {
        SnapshotReassembler r = reassemblerFor(e.gid());
        long beginSeq = r.snapshotSeq();
        byte[] body = r.endBody(new EdgeFrame.SnapshotEnd(e.snapshotSeq())); // structural failure -> re-bootstrap
        catchUp.remove(e.gid());
        EdgeSnapshotCodec.Parsed parsed;
        try {
            parsed = EdgeSnapshotCodec.deserializeWithTrailer(body);
        } catch (IllegalArgumentException malformed) {
            throw new ChainVerificationException("attested snapshot body of shard "
                    + Integer.toUnsignedString(e.gid()) + " is malformed: " + malformed.getMessage(), malformed);
        }
        ChainAttestation.BaseAttestation a = parsed.baseAttestation();
        String where = "shard " + Integer.toUnsignedString(e.gid()) + " seq " + e.snapshotSeq();
        if (parsed.form() != EdgeSnapshotCodec.TrailerForm.TLV) {
            throw new ChainVerificationException("snapshot for " + where + " has trailer form " + parsed.form()
                    + "; a full_chain_verify base must carry the TLV trailer with a base attestation");
        }
        if (a == null) {
            throw new ChainVerificationException("snapshot for " + where + " carries no base attestation");
        }
        if (a.gid() != e.gid() || a.topologyEpoch() != topologyEpoch || a.snapshotSeq() != e.snapshotSeq()
                || beginSeq != e.snapshotSeq() || parsed.snapshot().version() != e.snapshotSeq()) {
            throw new ChainVerificationException("base attestation " + a + " does not describe " + where
                    + " (begin seq " + beginSeq + ", body seq " + parsed.snapshot().version()
                    + ", topology epoch " + topologyEpoch + ")");
        }
        verifier.verifyBase(a, ChainAttestation.sha256Prefix(body, parsed.trailerStart()));
        long seq = e.snapshotSeq();
        long live = cursor.get(e.gid());
        if (seq < live && !rebootstrapFloor.containsKey(e.gid())) {
            return; // an older (genuine) base on a live position: discarded, never a regression
        }
        // A base starts a shard afresh, and every re-bootstrap path (an unsigned GAP/STALE, a broken snapshot, an
        // unreadable cursor, a fresh watch) has cleared the cursor. Two floors survive that: the position held before
        // the re-bootstrap and the epoch high-water (watch and client-wide). A base below either is a captured older
        // state. Not terminal - a lagging serving node sends one honestly - but never applied: re-bootstrap on a new
        // connection. A relay that keeps offering it is ended by the W8-4c staleness bound, not by the reconnect
        // budget: a connection held past the stability window resets that budget.
        long seqFloor = Math.max(live, rebootstrapFloor.getOrDefault(e.gid(), 0L));
        long epochFloor = verifier.baseFloor(e.gid());
        if (seq < seqFloor || a.signingEpoch() < epochFloor) {
            forceRebootstrap = true;
            throw new UnavailableException("base for " + where + " (signing epoch " + a.signingEpoch()
                    + ") is below what this client already holds for the shard (position " + seqFloor
                    + ", epoch " + epochFloor + "): a stale or replayed base is never applied (W8-4b)");
        }
        rebootstrapFloor.remove(e.gid());
        cursor.put(e.gid(), seq);
        verifier.advance(e.gid(), a.signingEpoch());
        List<ConfigChange> changes = new ArrayList<>();
        parsed.snapshot().data().forEach((key, vv) -> {
            if (target.matches(key)) {
                changes.add(ConfigChange.put(key, vv.valueUnsafe(), seq));
            }
        });
        if (!changes.isEmpty()) {
            emit(new WatchEvent(e.gid(), seq, a.commitTimestampMillis(), changes));
        }
        persistCursorThenEpochs();
        settleProgress(e.gid());
    }

    private void persistCursorThenEpochs() {
        ackAndPersist();
        try {
            verifier.persistEpochs();
        } catch (RuntimeException e) {
            throw new UnavailableException("failed to persist the epoch high-water: " + e.getMessage(), e);
        }
    }

    private SnapshotReassembler reassemblerFor(int gid) {
        return catchUp.computeIfAbsent(gid, g -> new SnapshotReassembler(limits));
    }

    private void emit(WatchEvent event) {
        synchronized (deliverLock) {
            if (closed.get()) {
                return; // the watch ended (and the end may already be visible): nothing is emitted after it
            }
            if (subscriber.get() == null) {
                blockingQueue.offer(event); // blocking-facade mode; bounded via wantsMoreFrames
                return;
            }
            buffer.addLast(event);
        }
        drain();
    }

    private void drain() {
        Flow.Subscriber<? super WatchEvent> sub = subscriber.get();
        synchronized (deliverLock) {
            if (sub == null) {
                return;
            }
            while (!cancelled && demand > 0 && !buffer.isEmpty()) {
                WatchEvent e = buffer.pollFirst();
                demand--;
                try {
                    sub.onNext(e);
                } catch (RuntimeException ex) {
                    cancelled = true;
                    break;
                }
            }
        }
    }

    /** Sends the connection-level CURSOR_ACK (max applied S across shards) and persists the cursor vector. */
    private void ackAndPersist() {
        long maxS = 0L;
        for (long s : cursor.values()) {
            maxS = Math.max(maxS, s);
        }
        EdgeConnection c = connection;
        if (c != null) {
            try {
                c.send(new EdgeFrame.CursorAck(maxS), WIRE);
            } catch (IOException ignored) {
                // reconnect re-creates and re-acks
            }
        }
        if (cursorKey != null) {
            try {
                cursorStore.save(cursorKey, persistableCursor());
            } catch (RuntimeException e) {
                throw new UnavailableException("failed to persist the watch cursor: " + e.getMessage(), e);
            }
        }
    }

    /**
     * The cursor to persist. A shard waiting for the base of a forced re-bootstrap sits at 0 in memory, and a
     * persisted 0 reads back as a from-now component. After a restart it would then be anchored at the next signed
     * "now", skipping silently everything after its old position (W6-1, W8-4a rule 10). Such a shard is therefore
     * persisted at its floor (its last verified position), from which a restart resumes, or re-bootstraps if the
     * server still cannot serve it.
     */
    private WatchCursor persistableCursor() {
        if (!fullChain || rebootstrapFloor.isEmpty()) {
            return buildCursor();
        }
        Map<Integer, Long> merged = new java.util.HashMap<>(cursor);
        rebootstrapFloor.forEach((g, floor) -> merged.merge(g, floor, Math::max));
        List<WatchCursor.Component> components = new ArrayList<>(merged.size());
        merged.forEach((gid, s) -> components.add(new WatchCursor.Component(gid, s)));
        components.sort(Comparator.comparingLong(c -> Integer.toUnsignedLong(c.gid())));
        return new WatchCursor(components);
    }

    /** Builds the wire cursor: components sorted by UNSIGNED gid ascending; empty ⇒ from-now. */
    private WatchCursor buildCursor() {
        List<WatchCursor.Component> components = new ArrayList<>(cursor.size());
        cursor.forEach((gid, s) -> components.add(new WatchCursor.Component(gid, s)));
        components.sort(Comparator.comparingLong(c -> Integer.toUnsignedLong(c.gid())));
        return components.isEmpty() ? WatchCursor.fromNow() : new WatchCursor(components);
    }

    private void failConnection(ConfigdException error) {
        EdgeConnection c = connection;
        if (c != null) {
            c.fail(error);
        }
    }

    private void failSubscriber(Throwable error) {
        Flow.Subscriber<? super WatchEvent> sub = subscriber.get();
        synchronized (deliverLock) {
            if (sub != null && !cancelled) {
                cancelled = true;
                sub.onError(error);
            }
        }
    }
}
