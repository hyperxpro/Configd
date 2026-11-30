package io.configd.client.edge.session;

import io.configd.client.ConfigdException;
import io.configd.client.CursorStore;
import io.configd.client.UnavailableException;
import io.configd.client.edge.ConfigChange;
import io.configd.client.edge.WatchEvent;
import io.configd.client.edge.WatchTarget;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.WatchCursor;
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
 * <p>A <b>full_chain_verify</b> watch (RFC 02 W8-4a / W8-4b / W8-4c) is delegated wholesale to
 * {@link FullChainWatch}: an explicit, fail-closed state machine on its own serial event loop, to which every
 * callback here only enqueues. The rest of this class is the trusted-edge watch, driven on the reader thread.
 *
 * <p>What the trusted-edge watch holds for an application that has not taken it yet is bounded in events (4096) and
 * in bytes: the smaller of {@link io.configd.client.HostileServerLimits#maxSnapshotTotalBytes()} and 64 MiB
 * ({@code FullChainWatch.BACKLOG_BYTES_CEILING}), the bound a full_chain_verify watch applies to its own delivery
 * backlog. Past either bound {@link #wantsMoreFrames()} parks the reader, so the server's slow-consumer ladder demotes
 * the watch instead of the client buffering without limit (RFC 02 W5-10). Nothing is dropped: the reader resumes once
 * the application takes events again. A single event larger than the byte bound (a large base) is still delivered;
 * the reader parks after it. A reactive subscriber that cancels (or whose {@code onNext} throws) takes nothing again,
 * so what is held for it is dropped and nothing more is held; no position after a dropped event is published or
 * persisted.
 *
 * <p>A watch that shares its connection has no resume of its own (RFC 02 W8-6a), so on every reconnect after it was
 * created it asks for its bases again ({@code with_initial_snapshot}), keeping each shard's position as a floor and
 * keeping its cursor until the bases land, exactly as a dedicated watch's re-bootstrap does (W3-4a). A commit made
 * while the connection was down, a delete included, therefore reaches the application through the base that
 * replaces its shard.
 */
public final class WatchSession implements SessionAwareHandler, Flow.Publisher<WatchEvent> {

    private static final byte WIRE = EdgeFrameCodec.EDGE_WIRE_VERSION_V2;
    private static final int DELIVERY_BUFFER_CAP = 4096;

    private final WatchTarget target;
    private final io.configd.client.HostileServerLimits limits;
    /** The most bytes of events held for the application before the reader parks (see the class comment). */
    private final long deliveryBytesCap;
    private final CursorStore cursorStore;
    private final String cursorKey;
    /** Non-null iff this is a full_chain_verify watch; then none of the fields below is used. */
    private final FullChainWatch fullChain;

    private final AtomicLong watchIdSeq = new AtomicLong(1);
    private volatile java.util.function.LongSupplier watchIdMinter = watchIdSeq::getAndIncrement;
    private volatile long watchId;
    private volatile EdgeConnection connection;
    private volatile boolean forceRebootstrap;

    private volatile java.util.function.Consumer<ConfigdException> onWatchTerminal = this::failConnection;
    private volatile java.util.function.LongConsumer onWatchIdAssigned = id -> {
    };
    private volatile boolean resetCursorOnConnect;

    private final ConcurrentHashMap<Integer, Long> cursor = new ConcurrentHashMap<>();
    private final Map<Integer, SnapshotReassembler> catchUp = new ConcurrentHashMap<>();
    /**
     * Every in-flight transfer on this watch's connection, which the W5-10 byte bound covers together: this watch's
     * own on a dedicated connection, every hosted watch's on a shared one (see {@link #shareOn}).
     */
    private volatile java.util.function.Supplier<Iterable<SnapshotReassembler>> connectionTransfers =
            this::inFlightTransfers;
    /** The topology epoch the cursor belongs to: the start cursor's, or the one a STALE_TOPOLOGY named. */
    private volatile long topologyEpoch = WatchCursor.INITIAL_TOPOLOGY_EPOCH;
    /**
     * While a re-bootstrap is pending: the position held before it, which is what is published and persisted
     * until every shard's base has landed, so neither Watch.cursor() nor a restart ever resumes from-now past it.
     * It survives reconnects that end before the bases arrive. Guarded by deliverLock.
     */
    private WatchCursor owedFrom;
    /** The shards of the current re-bootstrap connection whose base has not landed yet. Guarded by deliverLock. */
    private final java.util.Set<Integer> owedGids = new java.util.HashSet<>();
    /**
     * Per shard of the current topology epoch, the position held before the cursor was last dropped to ask for the
     * bases (W3-6): a base below it, from a serving node that lags behind it, is never applied, and an event at or
     * below it is a redelivery. Dropped on a topology change, whose shards may be renumbered.
     */
    private final ConcurrentHashMap<Integer, Long> floors = new ConcurrentHashMap<>();
    /** The current connection's WATCH_CREATE set with_initial_snapshot, so every covered shard is owed a base. */
    private volatile boolean baseRequested;
    /** What the application has been handed: the last position released after delivery (W6-1). */
    private volatile WatchCursor publishedCursor = WatchCursor.fromNow();

    private final java.util.concurrent.CompletableFuture<Void> created = new java.util.concurrent.CompletableFuture<>();
    private final java.util.concurrent.CompletableFuture<Void> watchTerminal = new java.util.concurrent.CompletableFuture<>();
    /** Sealed by {@link #close()} and when the session closes: no cursor write starts after either returns. */
    private final PersistenceGate persistGate = new PersistenceGate();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    /** Set by {@link #close()}: only then is a {@code WATCH_CANCELED(SERVER_SHUTDOWN)} the ack of our own cancel. */
    private final AtomicBoolean cancelRequested = new AtomicBoolean(false);

    private final AtomicReference<Flow.Subscriber<? super WatchEvent>> subscriber = new AtomicReference<>();
    private final Object deliverLock = new Object();
    private final ArrayDeque<Pending> buffer = new ArrayDeque<>();
    private long demand;       // guarded by deliverLock
    private boolean cancelled; // guarded by deliverLock
    /** An emitted event never reached the application, so no position after it is released. Guarded by deliverLock. */
    private boolean dropped;
    private boolean draining;  // guarded by deliverLock: a drain is running further up this thread's stack
    private final java.util.concurrent.LinkedBlockingQueue<Pending> blockingQueue =
            new java.util.concurrent.LinkedBlockingQueue<>();
    /** The last emitted event the application has not taken yet; the cursor to persist rides on it. */
    private Pending undeliveredTail; // guarded by deliverLock
    /** The bytes of the events in {@link #buffer} and {@link #blockingQueue} together. Guarded by deliverLock. */
    private long bufferedBytes;

    /** An emitted event, and the position to persist once the application has it (null: none of its own). */
    private static final class Pending {
        final WatchEvent event;
        final long bytes;
        WatchCursor after;

        Pending(WatchEvent event, long bytes) {
            this.event = event;
            this.bytes = bytes;
        }
    }

    public WatchSession(WatchTarget target, SignedChainVerifier verifier,
                        io.configd.client.HostileServerLimits limits,
                        CursorStore cursorStore, String cursorKey, Optional<WatchCursor> resumeFrom) {
        this.target = target;
        this.limits = limits;
        this.cursorStore = cursorStore;
        this.cursorKey = cursorKey;
        this.demand = Long.MAX_VALUE; // unbounded until a reactive subscriber takes control
        this.deliveryBytesCap = Math.min(limits.maxSnapshotTotalBytes(), FullChainWatch.BACKLOG_BYTES_CEILING);
        if (target.fullChainVerify()) {
            this.fullChain = new FullChainWatch(target, verifier, limits, cursorStore, cursorKey, resumeFrom,
                    SerialLane.VIRTUAL_THREADS);
            return;
        }
        this.fullChain = null;
        // Seed the cursor: an explicit resume, else the persisted cursor, else from-now (empty). A persisted
        // cursor that exists but cannot be read is NOT from-now: resuming at "now" would silently skip every change
        // since the last durable save, so the watch re-bootstraps with a snapshot.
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
        topologyEpoch = start.topologyEpoch();
        publishedCursor = start;
    }

    /**
     * The position the application holds: what was last persisted (or would have been, without a persistence
     * key) once the application had every event before it. While a re-bootstrap is pending it is the position held
     * before it, and a shard known to be at 0 appears as 0, so a resume from it never skips a commit.
     */
    public WatchCursor cursorVector() {
        return fullChain != null ? fullChain.cursorVector() : publishedCursor;
    }

    /**
     * Completes when the watch is authorized and live (WATCH_CREATED; on a full_chain_verify watch, the verified
     * signed coverage statement that follows it, RFC 02 W8-4d), or exceptionally on a terminal.
     */
    public java.util.concurrent.CompletableFuture<Void> created() {
        return fullChain != null ? fullChain.created() : created;
    }

    /**
     * Completes exceptionally when this watch permanently ends — a per-watch reject, or its (dedicated)
     * connection giving up — and normally on {@link #close()}. Unlike a dedicated session's connection terminal,
     * this fires for a watch terminated on a SHARED connection whose siblings keep streaming.
     */
    public java.util.concurrent.CompletableFuture<Void> watchTerminal() {
        return fullChain != null ? fullChain.watchTerminal() : watchTerminal;
    }

    /** Blocks up to {@code timeoutMs} for the next event, or null if none (drains the blocking facade queue). */
    public WatchEvent poll(long timeoutMs) throws InterruptedException {
        if (fullChain != null) {
            return fullChain.poll(timeoutMs);
        }
        Pending p = blockingQueue.poll(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        if (p != null) {
            synchronized (deliverLock) {
                bufferedBytes -= p.bytes;
                handedOver(p);
            }
        }
        EdgeConnection c = connection;
        if (c != null) {
            c.wakeReader(); // a drained blocking consumer un-parks the (backpressure-gated) reader
        }
        return p == null ? null : p.event;
    }

    public long watchId() {
        return fullChain != null ? fullChain.watchId() : watchId;
    }

    /** True iff this is a full_chain_verify watch (W8-4a), which never shares a connection. */
    public boolean fullChainVerify() {
        return fullChain != null;
    }

    /**
     * Arms W8-4c freshness enforcement on a full_chain_verify watch: a shard not caught up with a verified signed
     * progress statement within {@code maxStalenessMs} ends the watch, checked after every event and on a
     * {@code scheduler} tick, so a stream that goes silent is caught in every connection state. A no-op otherwise.
     */
    public void enforceFreshness(long maxStalenessMs, java.util.function.LongSupplier wallClock,
                                 java.util.concurrent.ScheduledExecutorService scheduler) {
        if (fullChain != null) {
            fullChain.enforceFreshness(maxStalenessMs, wallClock, scheduler);
        }
    }

    public void close() {
        if (fullChain != null) {
            fullChain.close();
            return;
        }
        cancelRequested.set(true);
        // Not under deliverLock: drain() holds it across the subscriber's onNext, and an onNext that waits for
        // another thread's close() must not deadlock. An event racing the app's own cancel is harmless.
        closed.set(true);
        // A delivery that returns after this (an onNext or a poll on another thread) persists nothing.
        persistGate.seal(limits.handshakeTimeoutMs());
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
        if (fullChain != null) {
            fullChain.post(new FullChainWatch.GaveUp(error));
            return;
        }
        if (!created.isDone()) {
            created.completeExceptionally(error);
        }
        watchTerminal.completeExceptionally(error);
        failSubscriber(error);
    }

    /**
     * Switches this watch to shared-connection mode: it has no independent resume on a shared drain, so a watch not
     * created yet starts from-now, and one already created asks for its bases again on every reconnect (see the class
     * comment), and it routes its own terminals to {@code perWatchTerminator} — which
     * ends only this watch and leaves the connection + sibling watches alive — instead of failing the
     * whole connection. Its transfer chunks are bounded together with every sibling's, by {@code connectionTransfers}.
     */
    public void shareOn(java.util.function.Consumer<ConfigdException> perWatchTerminator,
                        java.util.function.LongConsumer watchIdSink,
                        java.util.function.LongSupplier watchIdMinter,
                        java.util.function.Supplier<Iterable<SnapshotReassembler>> connectionTransfers) {
        requireTrustedEdge("share a connection");
        this.resetCursorOnConnect = true;
        this.onWatchTerminal = perWatchTerminator;
        this.onWatchIdAssigned = watchIdSink;   // register the (fresh) watch_id BEFORE the WATCH_CREATE is sent
        this.watchIdMinter = watchIdMinter;     // mint from the connection-shared sequence (unique per connection)
        this.connectionTransfers = connectionTransfers;
    }

    /** As above, bounding only this watch's own transfers: for a host that runs no other watch on the connection. */
    public void shareOn(java.util.function.Consumer<ConfigdException> perWatchTerminator,
                        java.util.function.LongConsumer watchIdSink,
                        java.util.function.LongSupplier watchIdMinter) {
        shareOn(perWatchTerminator, watchIdSink, watchIdMinter, this::inFlightTransfers);
    }

    /**
     * This watch's in-flight transfers, which hold bytes until they complete, are abandoned, or the connection ends;
     * none once the watch is closed, since it takes no transfer frame after that. Reader thread.
     */
    java.util.Collection<SnapshotReassembler> inFlightTransfers() {
        return closed.get() ? List.of() : catchUp.values();
    }

    /** Ends only this watch's consumer (reactive subscriber / awaitCreated) without touching the connection. */
    public void errorStream(ConfigdException error) {
        if (fullChain != null) {
            fullChain.post(new FullChainWatch.GaveUp(error));
            return;
        }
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
    public void reBootstrapOnSameConnection(EdgeConnection conn, ConfigdException cause) {
        requireTrustedEdge("re-bootstrap on a shared connection");
        noteTopology(cause);
        forceRebootstrap = true;
        onConnected(conn);
    }

    public boolean isClosed() {
        return fullChain != null ? fullChain.isEnded() : closed.get();
    }

    /** True once the application cancelled this watch ({@link #close()}), so a cancel-ack is expected. */
    boolean cancelRequested() {
        return fullChain != null ? fullChain.isEnded() : cancelRequested.get();
    }

    private void requireTrustedEdge(String what) {
        if (fullChain != null) {
            throw new IllegalStateException("a full_chain_verify watch cannot " + what + " (W8-4a rule 2)");
        }
    }

    @Override
    public void subscribe(Flow.Subscriber<? super WatchEvent> sub) {
        if (fullChain != null) {
            fullChain.subscribe(sub);
            return;
        }
        java.util.Objects.requireNonNull(sub, "subscriber");
        synchronized (deliverLock) {
            if (subscriber.get() != null) {
                sub.onSubscribe(new NoopSubscription());
                sub.onError(new IllegalStateException("a watch supports a single reactive subscriber"));
                return;
            }
            // Move any events buffered before this subscribe (blocking-facade mode) into the reactive buffer,
            // preserving order, THEN publish the subscriber so emit() routes subsequent events to the buffer.
            Pending e;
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
                dropBuffered();
            }
            EdgeConnection c = connection;
            if (c != null) {
                c.wakeReader(); // the reader may be parked behind what was held for this subscriber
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

    // ---- connection callbacks: a full_chain_verify watch only enqueues ---------------------------------------

    @Override
    public void onReaderStarting(EdgeConnection conn) {
        if (fullChain != null) {
            fullChain.post(new FullChainWatch.ReaderStarting(conn));
        }
    }

    @Override
    public void onBackoffStarted() {
        if (fullChain != null) {
            fullChain.post(new FullChainWatch.BackoffStarted());
        }
    }

    @Override
    public void onBackoffExpired() {
        if (fullChain != null) {
            fullChain.post(new FullChainWatch.BackoffExpired());
        }
    }

    /**
     * The session closed. A full_chain_verify watch first makes durable what the application was handed (bounded);
     * then, in both modes, no cursor or epoch write starts any more, and one in flight is waited for (bounded).
     */
    @Override
    public void onSessionClosed() {
        if (fullChain != null) {
            fullChain.awaitQuiescent();
            fullChain.sealPersistence();
        } else {
            persistGate.seal(limits.handshakeTimeoutMs());
        }
    }

    /** (Re)creates the watch on a freshly authenticated connection (fresh watch_id, saved cursor). */
    public void onConnected(EdgeConnection conn) {
        if (fullChain != null) {
            fullChain.post(new FullChainWatch.ConnectionUp(conn));
            return;
        }
        if (closed.get() || watchTerminal.isDone()) {
            // The watch already ended. Do NOT re-create it on a background reconnect: that would resurrect a watch
            // the application was already told is dead.
            return;
        }
        this.connection = conn;
        conn.pinVersion(WIRE);
        catchUp.clear();
        this.watchId = watchIdMinter.getAsLong();
        onWatchIdAssigned.accept(watchId); // register for demux BEFORE sending, so the reply routes race-free
        int flags = target.flagBits();
        WatchCursor resume;
        boolean rebootstrap;
        synchronized (deliverLock) {
            // A shard at position 0 is resumed by asking for its base: on the wire a 0 component means from-now
            // (W3-4), which would skip the shard's first commits if one landed while the watch was away. A
            // from-now watch has no component at all until WATCH_CREATED, so it stays from-now only until then.
            // A shared watch cannot resume any position (the drain's first watch positions it, W8-6a), so once it
            // holds one, every reconnect asks for its bases.
            rebootstrap = forceRebootstrap || owedFrom != null
                    || (resetCursorOnConnect ? !cursor.isEmpty() : cursor.containsValue(0L));
            if (rebootstrap) {
                // Re-bootstrap: drop the cursor, ask for a fresh snapshot + tail (the watch-plane-native recovery).
                // The position held until now stays published and persisted until the bases land.
                forceRebootstrap = false;
                owe();
                cursor.forEach((g, s) -> floors.merge(g, s, Math::max));
                cursor.clear();
            }
            owedGids.clear();
        }
        if (rebootstrap) {
            resume = WatchCursor.fromNow(topologyEpoch);
            flags |= EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT;
        } else if (resetCursorOnConnect) {
            // A shared watch not created yet: from-now, honoring the target's own flags (e.g. WITH_INITIAL_SNAPSHOT).
            resume = WatchCursor.fromNow(topologyEpoch);
        } else {
            resume = buildCursor();
        }
        baseRequested = (flags & EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT) != 0;
        EdgeFrame.WatchCreate create = new EdgeFrame.WatchCreate(
                watchId, target.scope(), target.targetKindByte(), target.pathBytes(), resume, flags);
        try {
            conn.send(create, WIRE);
            conn.armIdleDeadline();
        } catch (IOException io) {
            conn.fail(new UnavailableException("failed to send WATCH_CREATE: " + io.getMessage(), io));
        }
    }

    @Override
    public void onFrame(EdgeConnection source, EdgeFrame frame) {
        if (fullChain != null) {
            fullChain.post(new FullChainWatch.Frame(source, frame));
        } else {
            onFrame(frame);
        }
    }

    @Override
    public void onFrame(EdgeFrame frame) {
        if (fullChain != null) {
            fullChain.post(new FullChainWatch.Frame(null, frame));
            return;
        }
        if (closed.get() && (frame instanceof EdgeFrame.WatchSnapshotBegin
                || frame instanceof EdgeFrame.WatchSnapshotChunk || frame instanceof EdgeFrame.WatchSnapshotEnd)) {
            catchUp.clear(); // a closed watch takes no transfer, so it holds none of the connection's budget
            return;
        }
        try {
            switch (frame) {
                case EdgeFrame.WatchCreated wc -> handleWatchCreated(wc);
                case EdgeFrame.WatchEvent we -> handleWatchEvent(we);
                case EdgeFrame.WatchProgress wp -> handleWatchProgress(wp);
                case EdgeFrame.WatchSnapshotBegin b -> reassemblerFor(b.gid()).begin(
                        new EdgeFrame.SnapshotBegin(b.snapshotSeq(), b.chunkCount(), b.totalBytes()));
                case EdgeFrame.WatchSnapshotChunk c -> {
                    SnapshotReassembler r = reassemblerFor(c.gid());
                    SnapshotReassembler.requireConnectionBudget(connectionTransfers.get(), limits,
                            c.bytes().length);
                    r.chunk(new EdgeFrame.SnapshotChunk(c.index(), c.bytes()));
                }
                case EdgeFrame.WatchSnapshotEnd e -> handleWatchSnapshotEnd(e);
                default -> {
                    // Other frames (SUBSCRIBE_OK, a NOTIFY outside full_chain_verify, ...) do not belong to the
                    // trusted-edge watch plane; ignore benignly.
                }
            }
        } catch (ConfigdException fatal) {
            onWatchTerminal.accept(fatal);
        }
    }

    @Override
    public void onCatchUp() {
        // DEMOTED_TO_CATCHUP: a snapshot flow heals us; keep the connection and ingest it.
    }

    @Override
    public void onPerWatch(EdgeConnection source, ConfigdException watchError) {
        if (fullChain != null) {
            fullChain.post(new FullChainWatch.PerWatchEnded(source, watchError));
        } else {
            onPerWatch(watchError);
        }
    }

    @Override
    public void onPerWatch(ConfigdException watchError) {
        if (fullChain != null) {
            fullChain.post(new FullChainWatch.PerWatchEnded(null, watchError));
            return;
        }
        // A WATCH_CANCELED per-watch terminal (NOT_AUTHORIZED / GAP_UNRECOVERABLE / STALE_TOPOLOGY), classified
        // by the connection's dispatcher. On a dedicated connection this fails the whole connection (its only
        // watch) so the EdgeSession reconnect logic decides (Forbidden ⇒ terminal, Gap/Stale ⇒ re-bootstrap);
        // on a shared connection the installed terminator ends only this watch and leaves siblings streaming.
        onWatchTerminal.accept(watchError);
    }

    @Override
    public void onCancelAck(EdgeConnection source) {
        if (fullChain != null) {
            fullChain.post(new FullChainWatch.CancelAck(source));
        } else {
            onCancelAck();
        }
    }

    @Override
    public void onCancelAck() {
        if (fullChain != null) {
            fullChain.post(new FullChainWatch.CancelAck(null));
            return;
        }
        if (cancelRequested.get()) {
            // The expected acknowledgement of our own WATCH_CANCEL (SERVER_SHUTDOWN on WATCH_CANCELED); the watch
            // is done. close() already completed watchTerminal; nothing more to do.
            closed.set(true);
            return;
        }
        // Not an ack: this client never sent WATCH_CANCEL, and WATCH_CANCELED is unsigned, so a relay can forge
        // one. Marking the watch closed here ended it silently: no terminal and no re-create on reconnect. Treat it
        // as the server ending the watch: retryable, routed like any other terminal.
        onWatchTerminal.accept(new UnavailableException(
                "the server ended the watch (SERVER_SHUTDOWN) without a WATCH_CANCEL from this client"));
    }

    @Override
    public void onTerminal(EdgeConnection source, ConfigdException terminal) {
        if (fullChain != null) {
            fullChain.post(new FullChainWatch.ConnectionDown(source, terminal));
        } else {
            onTerminal(terminal);
        }
    }

    @Override
    public void onTerminal(ConfigdException terminal) {
        if (fullChain != null) {
            fullChain.post(new FullChainWatch.ConnectionDown(null, terminal));
            return;
        }
        noteTopology(terminal);
        if (terminal instanceof io.configd.client.GapUnrecoverableException
                || terminal instanceof io.configd.client.StaleTopologyException) {
            forceRebootstrap = true;
        }
        catchUp.clear();
    }

    /**
     * A STALE_TOPOLOGY that names a newer topology epoch moves the watch to it. No position of the old epoch is
     * sent at the new one (the shards may be renumbered): the cursor is dropped and the watch re-bootstraps there,
     * while the old position stays published until the new bases land, so resuming from it is refused
     * STALE_TOPOLOGY and re-bootstraps again rather than skipping. An older or absent epoch changes nothing.
     */
    private void noteTopology(ConfigdException error) {
        if (!(error instanceof io.configd.client.StaleTopologyException stale)) {
            return;
        }
        long named = stale.serverTopologyEpoch().orElse(0L);
        if (named <= topologyEpoch) {
            return;
        }
        synchronized (deliverLock) {
            owe();
            cursor.clear();
            floors.clear();
            topologyEpoch = named;
        }
    }

    /** Remembers the position held now as owed (merged into one already owed at the same epoch). */
    private void owe() {
        WatchCursor now = publishable();
        if (owedFrom == null) {
            owedFrom = now;
            return;
        }
        if (owedFrom.topologyEpoch() != now.topologyEpoch()) {
            return; // an older epoch's position stays owed until the new epoch's bases land
        }
        Map<Integer, Long> merged = new java.util.HashMap<>();
        for (WatchCursor.Component c : owedFrom.components()) {
            merged.merge(c.gid(), c.s(), Math::max);
        }
        for (WatchCursor.Component c : now.components()) {
            merged.merge(c.gid(), c.s(), Math::max);
        }
        owedFrom = sorted(merged, owedFrom.topologyEpoch());
    }

    @Override
    public boolean wantsMoreFrames() {
        if (fullChain != null) {
            return fullChain.wantsMoreFrames();
        }
        // Park the reader (→ the server's slow-consumer governor demotes us) when the consumer, reactive or
        // blocking, has fallen a full buffer behind, in events or in bytes. Only one of the two queues is populated at
        // a time.
        synchronized (deliverLock) {
            return buffer.size() < DELIVERY_BUFFER_CAP && blockingQueue.size() < DELIVERY_BUFFER_CAP
                    && bufferedBytes < deliveryBytesCap;
        }
    }

    // ---- the trusted-edge watch ------------------------------------------------------------------------------

    private void handleWatchCreated(EdgeFrame.WatchCreated wc) {
        List<Integer> emptyShards = new ArrayList<>();
        String behind = null;
        synchronized (deliverLock) {
            // Moving to another topology epoch: a shard of the old one that the new one lacks holds nothing of the
            // target any more, which only an empty base can tell the application (W5-10a). This precedes every
            // release of a position of the new epoch, so a restart that loses it re-hydrates from the old epoch.
            List<Integer> dropped = new ArrayList<>();
            if (baseRequested && owedFrom != null && owedFrom.topologyEpoch() != topologyEpoch) {
                java.util.Set<Integer> covered = new java.util.HashSet<>();
                wc.shards().forEach(sm -> covered.add(sm.gid()));
                for (WatchCursor.Component c : owedFrom.components()) {
                    if (!covered.contains(c.gid())) {
                        dropped.add(c.gid());
                    }
                }
            }
            for (EdgeFrame.ShardMode sm : wc.shards()) {
                long held = cursor.getOrDefault(sm.gid(), 0L);
                cursor.putIfAbsent(sm.gid(), 0L); // record the covered shard set (from-now components at 0)
                if (!baseRequested) {
                    continue;
                }
                // A SNAPSHOT_FIRST shard will be caught up by a WATCH_SNAPSHOT_* substream. Asked for its base, a
                // shard is served TAIL at 0 only when it holds no data, so that empty state at 0 is its base. A
                // shard served TAIL at a later position (which a server never answers a base request with, W8-6a)
                // gets no base; its floor still keeps the application from moving back.
                if (sm.mode() == EdgeFrame.Mode.SNAPSHOT_FIRST) {
                    owedGids.add(sm.gid());
                } else if (sm.latestSeq() == 0L && held == 0L) {
                    if (floors.getOrDefault(sm.gid(), 0L) > 0L) {
                        behind = "shard " + Integer.toUnsignedString(sm.gid()) + " is empty on this serving node, "
                                + "but this watch already held it at S=" + floors.get(sm.gid());
                    } else {
                        floors.remove(sm.gid());
                        emptyShards.add(sm.gid());
                    }
                }
            }
            if (behind == null) {
                emptyShards.addAll(0, dropped);
            }
        }
        if (behind != null) {
            refuseLagging(behind);
            return;
        }
        // At the epoch the watch now holds, so an empty base for a shard a reshard dropped is above the old epoch's
        // position of that shard, which an application that ignores an older base still applies.
        for (int gid : emptyShards) {
            emit(WatchEvent.base(gid, 0L, 0L, List.of(), topologyEpoch), FullChainWatch.EVENT_OVERHEAD);
        }
        baseLanded(null); // before awaitCreated returns, so Watch.cursor() already names the covered shards
        if (!created.isDone()) {
            created.complete(null);
        }
    }

    /** One owed shard's base landed ({@code gid} null: none); once none is owed the live cursor is published. */
    private void baseLanded(Integer gid) {
        synchronized (deliverLock) {
            if (gid != null) {
                owedGids.remove(gid);
            }
            if (owedFrom != null && owedGids.isEmpty() && baseRequested) {
                owedFrom = null;
            }
        }
        checkpoint();
    }

    private void handleWatchEvent(EdgeFrame.WatchEvent we) {
        long known = Math.max(cursor.getOrDefault(we.gid(), 0L), floors.getOrDefault(we.gid(), 0L));
        if (we.s() <= known) {
            return; // at-least-once dedup by (gid, S)
        }
        synchronized (deliverLock) {
            if (owedGids.contains(we.gid())) {
                // Before its owed base a shard has no position to apply a commit to, and none is lost by dropping
                // it: the server tails the shard from the base's snapshot_seq once END is sent (W5-10, W8-6a).
                return;
            }
        }
        cursor.put(we.gid(), we.s());
        long epoch = topologyEpoch;
        List<ConfigChange> changes = new ArrayList<>(we.changes().size());
        long bytes = FullChainWatch.EVENT_OVERHEAD;
        for (EdgeFrame.WatchChange ch : we.changes()) {
            bytes += FullChainWatch.changeBytes(ch.key(), ch.isDelete() ? null : ch.value());
            changes.add(ch.isDelete()
                    ? ConfigChange.delete(ch.key(), we.s(), epoch)
                    : ConfigChange.put(ch.key(), ch.value(), we.s(), epoch));
        }
        emit(new WatchEvent(we.gid(), we.s(), we.commitTs(), changes, WatchEvent.Kind.CHANGES, epoch), bytes);
        ackAndPersist();
    }

    private void handleWatchProgress(EdgeFrame.WatchProgress wp) {
        synchronized (deliverLock) {
            for (WatchCursor.Component c : wp.cursor().components()) {
                // A shard whose base is still owed has no position of its own until the base lands (W6-1, W5-10):
                // a bookmark there would name state the application has not been handed.
                if (!owedGids.contains(c.gid())) {
                    cursor.merge(c.gid(), c.s(), Math::max); // advance idle components; never regress
                }
            }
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
            boolean owed;
            synchronized (deliverLock) {
                owed = owedGids.contains(e.gid());
            }
            if (!owed) {
                return; // a catch-up behind the live position: never regress
            }
            // The base this connection owes the shard, below the position resumed: its events are held for the base,
            // so ignoring it would stop the shard for the rest of the connection. A lagging node; the position held
            // stays the cursor, and the reconnect asks for the base again.
            refuseLagging("its base of shard " + Integer.toUnsignedString(e.gid()) + " is at S=" + seq
                    + ", but this watch resumed the shard at S=" + known);
            return;
        }
        long floor = floors.getOrDefault(e.gid(), 0L);
        if (seq < floor) {
            refuseLagging("its base of shard " + Integer.toUnsignedString(e.gid()) + " is at S=" + seq
                    + ", but this watch already held the shard at S=" + floor);
            return;
        }
        // The snapshot is prefix-filtered to the target, so it is the target's whole state within the shard: hand it
        // over as a base that replaces what the application held there, even when empty, so a key deleted while the
        // watch was behind (or across a restart) does not live on (W5-10a). Then resume tailing.
        long epoch = topologyEpoch;
        List<ConfigChange> puts = new ArrayList<>();
        long[] bytes = {FullChainWatch.EVENT_OVERHEAD};
        snapshot.data().forEach((key, vv) -> {
            puts.add(ConfigChange.put(key, vv.valueUnsafe(), seq, epoch));
            bytes[0] += FullChainWatch.changeBytes(key, vv.valueUnsafe());
        });
        floors.remove(e.gid());
        cursor.put(e.gid(), seq);
        emit(WatchEvent.base(e.gid(), seq, 0L, puts, epoch), bytes[0]);
        sendAck();
        baseLanded(e.gid());
    }

    private SnapshotReassembler reassemblerFor(int gid) {
        return catchUp.computeIfAbsent(gid, g -> new SnapshotReassembler(limits));
    }

    /** Hands {@code event}, holding about {@code bytes} bytes, to the application (or queues it for it). */
    private void emit(WatchEvent event, long bytes) {
        synchronized (deliverLock) {
            if (closed.get()) {
                return; // the watch ended (and the end may already be visible): nothing is emitted after it
            }
            if (cancelled) {
                // The subscriber is gone and nothing takes its events: holding them would fill the bounded buffer and
                // park the reader that this watch's connection (and every watch sharing it) depends on.
                dropped = true;
                return;
            }
            Pending p = new Pending(event, bytes);
            bufferedBytes += bytes;
            undeliveredTail = p;
            if (subscriber.get() == null) {
                blockingQueue.offer(p); // blocking-facade mode; bounded via wantsMoreFrames
                return;
            }
            buffer.addLast(p);
        }
        drain();
    }

    private void drain() {
        Flow.Subscriber<? super WatchEvent> sub = subscriber.get();
        synchronized (deliverLock) {
            // A request(n) from inside onNext lands here; the drain already running picks up its demand, so the
            // recursion stays one level deep (Reactive Streams 3.3).
            if (sub == null || draining) {
                return;
            }
            draining = true;
            try {
                while (!cancelled && demand > 0 && !buffer.isEmpty()) {
                    Pending p = buffer.pollFirst();
                    bufferedBytes -= p.bytes;
                    demand--;
                    try {
                        sub.onNext(p.event);
                    } catch (RuntimeException ex) {
                        cancelled = true;
                        dropped = true; // p, and what rides on it, was not taken
                        dropBuffered();
                        break;
                    }
                    handedOver(p);
                }
            } finally {
                draining = false;
            }
        }
    }

    /** Under deliverLock: the subscriber is gone, so what is held for it is dropped, positions riding on it too. */
    private void dropBuffered() {
        if (buffer.isEmpty()) {
            return;
        }
        dropped = true;
        Pending p;
        while ((p = buffer.pollFirst()) != null) {
            bufferedBytes -= p.bytes;
        }
        undeliveredTail = null;
    }

    /** Under deliverLock: the application has {@code p}, so the position that rode on it is released. */
    private void handedOver(Pending p) {
        if (undeliveredTail == p) {
            undeliveredTail = null;
        }
        if (p.after != null) {
            release(p.after);
        }
    }

    /** Sends the connection-level CURSOR_ACK (max applied S across shards) and checkpoints the cursor vector. */
    private void ackAndPersist() {
        sendAck();
        checkpoint();
    }

    private void sendAck() {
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
    }

    /**
     * The position now is released (published and persisted) once the application holds every event emitted
     * before it (W6-1 at-least-once): at once if it already does, else when it takes the last of them.
     */
    private void checkpoint() {
        synchronized (deliverLock) {
            if (closed.get() || dropped) {
                return; // the application lacks what came after the end or a dropped event: no later position (W6-1)
            }
            WatchCursor now = publishable();
            Pending tail = undeliveredTail;
            if (tail != null) {
                tail.after = now;
            } else {
                release(now);
            }
        }
    }

    /** Under deliverLock, so releases are persisted in the order they were taken. */
    private void release(WatchCursor position) {
        publishedCursor = position;
        if (cursorKey == null) {
            return;
        }
        try {
            persistGate.run(() -> cursorStore.save(cursorKey, position));
        } catch (RuntimeException e) {
            onWatchTerminal.accept(new UnavailableException("failed to persist the watch cursor: " + e.getMessage(),
                    e));
        }
    }

    /**
     * What may be published and persisted: the live cursor, or while a re-bootstrap is pending, what it owes. A shard
     * whose base is still owed on this connection stays at 0 in the live cursor until the base lands, since neither a
     * bookmark nor a commit advances it before then (W6-1), and a resume from 0 asks for its base again (W3-4a).
     */
    private WatchCursor publishable() {
        WatchCursor owed = owedFrom;
        if (owed == null) {
            return buildCursor();
        }
        if (owed.topologyEpoch() != topologyEpoch) {
            return owed;
        }
        Map<Integer, Long> merged = new java.util.HashMap<>(cursor);
        for (WatchCursor.Component c : owed.components()) {
            merged.merge(c.gid(), c.s(), Math::max);
        }
        return sorted(merged, topologyEpoch);
    }

    /** Builds the wire cursor: components sorted by UNSIGNED gid ascending; empty ⇒ from-now. */
    private WatchCursor buildCursor() {
        return sorted(cursor, topologyEpoch);
    }

    private static WatchCursor sorted(Map<Integer, Long> components, long epoch) {
        List<WatchCursor.Component> list = new ArrayList<>(components.size());
        components.forEach((gid, s) -> list.add(new WatchCursor.Component(gid, s)));
        list.sort(Comparator.comparingLong(c -> Integer.toUnsignedLong(c.gid())));
        return list.isEmpty() ? WatchCursor.fromNow(epoch) : new WatchCursor(epoch, list);
    }

    /**
     * A serving node behind a position this watch already held (replication lag) is honest, so this is retryable,
     * and it fails the connection rather than only this watch: another endpoint is what serves it. The session
     * retries such a refusal until a node has caught up, without spending its reconnect budgets on it.
     */
    private void refuseLagging(String why) {
        EdgeConnection c = connection;
        if (c != null) {
            c.failLagging(new UnavailableException("the serving node is behind this watch: " + why
                    + "; it is not applied, so the application never moves back (W3-6), and the watch reconnects"));
        }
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
