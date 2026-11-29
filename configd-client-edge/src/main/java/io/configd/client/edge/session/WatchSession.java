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
 */
public final class WatchSession implements SessionAwareHandler, Flow.Publisher<WatchEvent> {

    private static final byte WIRE = EdgeFrameCodec.EDGE_WIRE_VERSION_V2;
    private static final int DELIVERY_BUFFER_CAP = 4096;

    private final WatchTarget target;
    private final io.configd.client.HostileServerLimits limits;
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
        this.limits = limits;
        this.cursorStore = cursorStore;
        this.cursorKey = cursorKey;
        this.demand = Long.MAX_VALUE; // unbounded until a reactive subscriber takes control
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
    }

    /** The current live cursor vector (a snapshot). */
    public WatchCursor cursorVector() {
        return fullChain != null ? fullChain.cursorVector() : buildCursor();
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
        WatchEvent e = blockingQueue.poll(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        EdgeConnection c = connection;
        if (c != null) {
            c.wakeReader(); // a drained blocking consumer un-parks the (backpressure-gated) reader
        }
        return e;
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
     * Switches this watch to shared-connection mode: it (re)starts from-now on every (re)connect (no independent
     * resume on a shared drain) and routes its own terminals to {@code perWatchTerminator} — which
     * ends only this watch and leaves the connection + sibling watches alive — instead of failing the
     * whole connection.
     */
    public void shareOn(java.util.function.Consumer<ConfigdException> perWatchTerminator,
                        java.util.function.LongConsumer watchIdSink,
                        java.util.function.LongSupplier watchIdMinter) {
        requireTrustedEdge("share a connection");
        this.resetCursorOnConnect = true;
        this.onWatchTerminal = perWatchTerminator;
        this.onWatchIdAssigned = watchIdSink;   // register the (fresh) watch_id BEFORE the WATCH_CREATE is sent
        this.watchIdMinter = watchIdMinter;     // mint from the connection-shared sequence (unique per connection)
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
    public void reBootstrapOnSameConnection(EdgeConnection conn) {
        requireTrustedEdge("re-bootstrap on a shared connection");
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

    @Override
    public void onSessionClosed() {
        if (fullChain != null) {
            fullChain.awaitQuiescent();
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
        if (forceRebootstrap) {
            // Re-bootstrap: drop the cursor, ask for a fresh snapshot + tail (the watch-plane-native recovery).
            forceRebootstrap = false;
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
        try {
            switch (frame) {
                case EdgeFrame.WatchCreated wc -> handleWatchCreated(wc);
                case EdgeFrame.WatchEvent we -> handleWatchEvent(we);
                case EdgeFrame.WatchProgress wp -> handleWatchProgress(wp);
                case EdgeFrame.WatchSnapshotBegin b -> reassemblerFor(b.gid()).begin(
                        new EdgeFrame.SnapshotBegin(b.snapshotSeq(), b.chunkCount(), b.totalBytes()));
                case EdgeFrame.WatchSnapshotChunk c -> {
                    SnapshotReassembler r = reassemblerFor(c.gid());
                    SnapshotReassembler.requireConnectionBudget(catchUp.values(), limits, c.bytes().length);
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
        if (terminal instanceof io.configd.client.GapUnrecoverableException
                || terminal instanceof io.configd.client.StaleTopologyException) {
            forceRebootstrap = true;
        }
        catchUp.clear();
    }

    @Override
    public boolean wantsMoreFrames() {
        if (fullChain != null) {
            return fullChain.wantsMoreFrames();
        }
        // Park the reader (→ the server's slow-consumer governor demotes us) when the consumer, reactive or
        // blocking, has fallen a full buffer behind. Only one of the two queues is populated at a time.
        synchronized (deliverLock) {
            return buffer.size() < DELIVERY_BUFFER_CAP && blockingQueue.size() < DELIVERY_BUFFER_CAP;
        }
    }

    // ---- the trusted-edge watch ------------------------------------------------------------------------------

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
        // The snapshot is prefix-filtered to the target, so it is the target's whole state within the shard: hand it
        // over as a base that replaces what the application held there, even when empty, so a key deleted while the
        // watch was behind (or across a restart) does not live on (W5-10a). Then resume tailing.
        List<ConfigChange> puts = new ArrayList<>();
        snapshot.data().forEach((key, vv) -> puts.add(ConfigChange.put(key, vv.valueUnsafe(), seq)));
        cursor.put(e.gid(), seq);
        emit(WatchEvent.base(e.gid(), seq, 0L, puts));
        ackAndPersist();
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
                cursorStore.save(cursorKey, buildCursor());
            } catch (RuntimeException e) {
                throw new UnavailableException("failed to persist the watch cursor: " + e.getMessage(), e);
            }
        }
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
