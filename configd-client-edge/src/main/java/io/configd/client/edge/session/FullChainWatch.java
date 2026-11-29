package io.configd.client.edge.session;

import io.configd.client.ChainVerificationException;
import io.configd.client.ConfigdClientConfig;
import io.configd.client.ConfigdException;
import io.configd.client.CursorStore;
import io.configd.client.GapUnrecoverableException;
import io.configd.client.HostileServerLimits;
import io.configd.client.ProtocolViolationException;
import io.configd.client.StaleStreamException;
import io.configd.client.StaleTopologyException;
import io.configd.client.UnavailableException;
import io.configd.client.edge.ConfigChange;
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

import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * One full_chain_verify watch (RFC 02 W8-4a / W8-4b / W8-4c) as an explicit state machine driven by a single
 * serial event loop.
 *
 * <p><b>States.</b> {@code S0} connecting; {@code S0b} a connection's reader is live but it is not authenticated
 * (no {@code WATCH_CREATE} sent on it); {@code S1} {@code WATCH_CREATE} sent, awaiting {@code WATCH_CREATED};
 * {@code S2} created with a re-bootstrap floor still pending; {@code S3} streaming; {@code S4} a re-bootstrap was
 * decided and the connection is going down; {@code S5} no connection, awaiting the session's reconnect or give-up;
 * terminal {@code T1} stale (W8-4c), {@code T2} failed, and {@code C} closed by the application. The pending
 * re-bootstrap travels with the state ({@link Connecting}, {@link ReaderLive}, {@link Backoff}); the per-connection
 * negotiation ({@link Link}) lives only in {@code S1}..{@code S3}, so nothing negotiated on one connection is ever
 * consulted on another.
 *
 * <p><b>Events and rules.</b> Every input is an {@link Event} handled by {@link #dispatch} as an explicit switch
 * over (event, state): the reader's frames, cancels and terminals (each tagged with its connection), the session's
 * reader start, authentication, backoff start and expiry and give-up, timer ticks, the application's close, and
 * persistence results. An event that does not apply in a state follows one of three rules: <i>terminal</i> (any
 * W8-4a rule 4 violation, from a live or a not-yet-created connection), <i>drop</i> (anything from a connection the
 * watch already left, anything in a terminal state, advisories that do not apply), or <i>retry</i> (hand the
 * connection's end to the session, which reconnects or gives up). {@code FullChainWatchStateTableTest} pins the
 * whole matrix.
 *
 * <p><b>Threading.</b> Only the loop lane touches the state. The reader, the timer, the session and the
 * application only enqueue. Writes to the socket run on an outbound lane, cursor and epoch writes on a
 * persistence lane (its result comes back as an event), and every application callback on the delivery lane
 * ({@link WatchDelivery}); none of them can block the loop, so the staleness check, evaluated after every event in
 * every non-terminal state, always runs.
 *
 * <p><b>Invariants.</b> One terminal ({@link #terminate}, entered at most once, after which every event is dropped
 * and nothing is emitted); a terminal within {@code maxStaleness} (plus one timer period) of the last fresh point
 * in every state; the cursor persisted before the epoch high-water; a pending floor persisted as
 * {@code max(cursor, floor)} and any reconnect while one is pending asking for the base; a {@code WATCH_CANCELED}
 * ack honoured only in {@code C}.
 */
final class FullChainWatch {

    static final byte WIRE = EdgeFrameCodec.EDGE_WIRE_VERSION_V2;
    static final int BACKLOG_CAP = 4096;
    /** How long a terminal may sit behind a blocked subscriber before the futures complete without it. */
    static final long TERMINAL_HANDOFF_GRACE_MS = 1_000;

    enum Phase {
        S0_CONNECTING, S0B_READER_LIVE, S1_AWAIT_CREATED, S2_AWAIT_BASE, S3_STREAMING, S4_REBOOTSTRAP_PENDING,
        S5_BACKOFF, T1_STALE, T2_FAILED, C_CLOSED;

        boolean terminal() {
            return this == T1_STALE || this == T2_FAILED || this == C_CLOSED;
        }
    }

    sealed interface State {
        Phase phase();
    }

    record Connecting(boolean rebootstrap) implements State {
        public Phase phase() {
            return Phase.S0_CONNECTING;
        }
    }

    record ReaderLive(WatchLink conn, boolean rebootstrap) implements State {
        public Phase phase() {
            return Phase.S0B_READER_LIVE;
        }
    }

    record AwaitCreated(Link link) implements State {
        public Phase phase() {
            return Phase.S1_AWAIT_CREATED;
        }
    }

    record AwaitBase(Link link) implements State {
        public Phase phase() {
            return Phase.S2_AWAIT_BASE;
        }
    }

    record Streaming(Link link) implements State {
        public Phase phase() {
            return Phase.S3_STREAMING;
        }
    }

    record RebootstrapPending(WatchLink conn) implements State {
        public Phase phase() {
            return Phase.S4_REBOOTSTRAP_PENDING;
        }
    }

    record Backoff(boolean rebootstrap) implements State {
        public Phase phase() {
            return Phase.S5_BACKOFF;
        }
    }

    record Stale(StaleStreamException cause) implements State {
        public Phase phase() {
            return Phase.T1_STALE;
        }
    }

    record Failed(ConfigdException cause) implements State {
        public Phase phase() {
            return Phase.T2_FAILED;
        }
    }

    record Closed() implements State {
        public Phase phase() {
            return Phase.C_CLOSED;
        }
    }

    sealed interface Event {
    }

    /** The session is about to start {@code conn}'s reader (before it authenticates). */
    record ReaderStarting(WatchLink conn) implements Event {
    }

    /** {@code conn} authenticated: (re)create the watch on it. */
    record ConnectionUp(WatchLink conn) implements Event {
    }

    /** A frame read on {@code source} ({@code null}: untagged, from the watch's current reader). */
    record Frame(WatchLink source, EdgeFrame frame) implements Event {
    }

    /** A {@code WATCH_CANCELED} other than {@code SERVER_SHUTDOWN} (forbidden, gap, stale topology, ...). */
    record PerWatchEnded(WatchLink source, ConfigdException error) implements Event {
    }

    /** A {@code WATCH_CANCELED(SERVER_SHUTDOWN)}: an ack only after this watch's own {@code WATCH_CANCEL}. */
    record CancelAck(WatchLink source) implements Event {
    }

    record ConnectionDown(WatchLink source, ConfigdException error) implements Event {
    }

    record BackoffStarted() implements Event {
    }

    record BackoffExpired() implements Event {
    }

    record GaveUp(ConfigdException error) implements Event {
    }

    record Tick() implements Event {
    }

    record Close(CompletableFuture<Void> done) implements Event {
    }

    /** The result of one cursor-then-epoch write ({@code failure} null on success). */
    record Persisted(UnavailableException failure) implements Event {
    }

    record Arm(long maxStalenessMs, LongSupplier clock) implements Event {
    }

    /** Completes once every event enqueued before it has been handled. */
    record Barrier(CompletableFuture<Void> reached) implements Event {
    }

    private static final Tick TICK = new Tick();

    /** What this watch negotiated on one connection, and what it has seen there. */
    static final class Link {
        final WatchLink conn;
        final long watchId;
        final int flags;
        final long topologyEpoch;
        boolean created;
        final Map<Integer, Long> progressLatestSeq = new HashMap<>();
        final Map<Integer, Long> progressServerNow = new HashMap<>();
        final Map<Integer, ChainAttestation.SignedProgress> pendingProgress = new HashMap<>();
        final Map<Integer, SnapshotReassembler> catchUp = new HashMap<>();

        Link(WatchLink conn, long watchId, int flags, long topologyEpoch) {
            this.conn = conn;
            this.watchId = watchId;
            this.flags = flags;
            this.topologyEpoch = topologyEpoch;
        }

        boolean negotiated(int flag) {
            return (flags & flag) != 0;
        }
    }

    private enum Source { LIVE, PENDING, STALE }

    private final WatchTarget target;
    private final SignedChainVerifier verifier;
    private final HostileServerLimits limits;
    private final CursorStore cursorStore;
    private final String cursorKey;
    private final Executor backing;
    private final LongSupplier watchIdMinter;

    private final SerialLane loop;
    private final SerialLane outbound;
    private final SerialLane persistence;
    private final WatchDelivery delivery;

    // Loop-confined.
    private State state;
    private final Map<Integer, Long> cursor = new HashMap<>();
    /** W8-4a rule 10: per shard, the position held before the last forced re-bootstrap, until its base lands. */
    private final Map<Integer, Long> floors = new HashMap<>();
    /** W8-4c: per covered shard, the wall-clock instant it stops being fresh. */
    private final Map<Integer, Long> freshUntil = new HashMap<>();
    /** What this watch last handed to the cursor store (or found there at start): the persisted floor source. */
    private Map<Integer, Long> persistedShadow = Map.of();
    private long watchFreshUntil = Long.MAX_VALUE;
    private long maxStalenessMs = ConfigdClientConfig.DEFAULT_FULL_CHAIN_MAX_STALENESS.toMillis();
    private LongSupplier clock = System::currentTimeMillis;
    private long terminatedAtMs;
    private boolean createdSignalled;

    /** Persistence-lane-confined: epochs a failed write could not make durable, folded into the next one. */
    private SignedChainVerifier.EpochCheckpoint unwritten = SignedChainVerifier.EpochCheckpoint.EMPTY;

    // Published for other threads.
    private volatile WatchCursor publishedCursor;
    private volatile long publishedWatchId;
    private volatile boolean ended;
    private volatile WatchLink readerLink;
    private volatile ScheduledFuture<?> ticks;
    private final AtomicInteger queuedFrames = new AtomicInteger();
    private final CompletableFuture<Void> created = new CompletableFuture<>();
    private final CompletableFuture<Void> watchTerminal = new CompletableFuture<>();

    FullChainWatch(WatchTarget target, SignedChainVerifier verifier, HostileServerLimits limits,
                   CursorStore cursorStore, String cursorKey, Optional<WatchCursor> resumeFrom, Executor backing) {
        this(target, verifier, limits, cursorStore, cursorKey, resumeFrom, backing, new SecureRandom()::nextLong);
    }

    FullChainWatch(WatchTarget target, SignedChainVerifier verifier, HostileServerLimits limits,
                   CursorStore cursorStore, String cursorKey, Optional<WatchCursor> resumeFrom, Executor backing,
                   LongSupplier watchIdMinter) {
        if (!verifier.isVerifying()) {
            throw new IllegalArgumentException(
                    "a full_chain_verify watch requires a verifying SignedChainVerifier (configure verifyWith)");
        }
        this.target = target;
        this.verifier = verifier;
        this.limits = limits;
        this.cursorStore = cursorStore;
        this.cursorKey = cursorKey;
        this.backing = backing;
        // The watch_id doubles as the W8-4c client nonce, so it must be unpredictable, not a counter.
        this.watchIdMinter = watchIdMinter;
        verifier.bindWatchScope(cursorKey);
        this.loop = new SerialLane("fcv-loop", backing);
        this.outbound = new SerialLane("fcv-outbound", backing);
        this.persistence = new SerialLane("fcv-persistence", backing);
        this.delivery = new WatchDelivery(new SerialLane("fcv-delivery", backing), this::wakeReader);

        // Seed: an explicit resume, else the persisted cursor, else from-now. A persisted cursor that exists but
        // cannot be read is a forced re-bootstrap (W8-4a rule 9), never a silent from-now.
        boolean rebootstrap = false;
        WatchCursor start = WatchCursor.fromNow();
        CursorStore.Loaded persisted = cursorKey == null ? null : cursorStore.loadChecked(cursorKey);
        if (persisted != null && persisted.status() == CursorStore.Status.PRESENT) {
            persistedShadow = toMap(persisted.cursor());
        }
        if (resumeFrom.isPresent()) {
            start = resumeFrom.get();
        } else if (persisted != null) {
            switch (persisted.status()) {
                case PRESENT -> start = persisted.cursor();
                case UNREADABLE -> rebootstrap = true;
                default -> {
                }
            }
        }
        for (WatchCursor.Component c : start.components()) {
            cursor.put(c.gid(), c.s());
        }
        this.state = new Connecting(rebootstrap);
        publish();
    }

    // ---- inputs: any thread; each only enqueues -------------------------------------------------------------

    void post(Event event) {
        if (event instanceof Frame) {
            queuedFrames.incrementAndGet();
        }
        loop.execute(() -> handle(event));
    }

    void enforceFreshness(long maxStalenessMs, LongSupplier wallClock, ScheduledExecutorService scheduler) {
        post(new Arm(maxStalenessMs, wallClock));
        long period = Math.max(20L, Math.min(1_000L, maxStalenessMs / 4));
        ScheduledFuture<?> t = scheduler.scheduleAtFixedRate(() -> post(TICK), period, period, TimeUnit.MILLISECONDS);
        this.ticks = t;
        watchTerminal.whenComplete((v, ex) -> t.cancel(false));
    }

    /** The application's close: enqueues it and waits (bounded) until the cancel is on the wire. */
    void close() {
        CompletableFuture<Void> done = new CompletableFuture<>();
        post(new Close(done));
        awaitQuietly(done);
    }

    /** Waits (bounded) until every event already enqueued is handled and every write it started is durable. */
    void awaitQuiescent() {
        CompletableFuture<Void> reached = new CompletableFuture<>();
        post(new Barrier(reached));
        if (awaitQuietly(reached)) {
            CompletableFuture<Void> written = new CompletableFuture<>();
            persistence.execute(() -> written.complete(null));
            awaitQuietly(written);
        }
    }

    private boolean awaitQuietly(CompletableFuture<Void> f) {
        if (loop.inLane() || outbound.inLane() || persistence.inLane()) {
            return false; // a lane must never wait for itself or a sibling
        }
        try {
            f.get(limits.handshakeTimeoutMs(), TimeUnit.MILLISECONDS);
            return true;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException ignored) {
            // bounded: the caller proceeds
        }
        return false;
    }

    // ---- outputs: any thread ---------------------------------------------------------------------------------

    WatchCursor cursorVector() {
        return publishedCursor;
    }

    long watchId() {
        return publishedWatchId;
    }

    boolean isEnded() {
        return ended;
    }

    CompletableFuture<Void> created() {
        return created;
    }

    CompletableFuture<Void> watchTerminal() {
        return watchTerminal;
    }

    void subscribe(Flow.Subscriber<? super WatchEvent> sub) {
        delivery.subscribe(sub);
    }

    WatchEvent poll(long timeoutMs) throws InterruptedException {
        return delivery.poll(timeoutMs);
    }

    /** Parks the reader once a full buffer waits on either side of the loop (the existing backpressure bound). */
    boolean wantsMoreFrames() {
        return queuedFrames.get() < BACKLOG_CAP && delivery.backlog() < BACKLOG_CAP;
    }

    /** For tests on a manual executor: the current phase. */
    Phase phase() {
        return state.phase();
    }

    /** For tests on a manual executor: whether a re-bootstrap floor is still waiting for its base. */
    boolean floorPending() {
        return !floors.isEmpty();
    }

    private void wakeReader() {
        WatchLink r = readerLink;
        if (r != null) {
            r.wakeReader();
        }
    }

    // ---- the loop --------------------------------------------------------------------------------------------

    private void handle(Event event) {
        if (event instanceof Frame && queuedFrames.decrementAndGet() == BACKLOG_CAP / 2) {
            wakeReader();
        }
        try {
            dispatch(event);
        } catch (RuntimeException fault) {
            // Not a verdict on the stream: a defect here. Fail closed rather than continue in an unknown state.
            if (!state.phase().terminal()) {
                terminate(new Failed(new ProtocolViolationException(
                        "full_chain_verify watch state machine fault: " + fault, fault)));
            }
        }
        if (!state.phase().terminal()) {
            checkFreshness(); // the one place W8-4c is evaluated: after every event, in every non-terminal state
        }
        publish();
    }

    private void dispatch(Event event) {
        switch (event) {
            case Arm a -> {
                maxStalenessMs = a.maxStalenessMs();
                clock = a.clock();
                watchFreshUntil = clock.getAsLong() + maxStalenessMs;
            }
            case Barrier b -> b.reached().complete(null);
            case Close c -> close(c.done());
            case Tick t -> {
                if (state.phase().terminal()) {
                    graceCheck();
                }
            }
            default -> {
                if (!state.phase().terminal()) {
                    dispatchLive(event);
                } // T1 / T2 / C: every other event is dropped; nothing is ever emitted after the terminal
            }
        }
    }

    private void dispatchLive(Event event) {
        switch (event) {
            case ReaderStarting r -> {
                state = new ReaderLive(r.conn(), carriedRebootstrap());
                readerLink = r.conn();
            }
            case ConnectionUp u -> connectionUp(u.conn());
            case Frame f -> frame(f.source(), f.frame());
            case PerWatchEnded p -> {
                if (classify(p.source()) == Source.LIVE) {
                    retry(p.error(), forcesRebootstrap(p.error()));
                } // before WATCH_CREATE (no watch exists on that connection to end), or a connection left behind
            }
            case CancelAck c -> {
                if (classify(c.source()) == Source.LIVE) {
                    // Not an ack: this watch never sent WATCH_CANCEL (C would have dropped it). WATCH_CANCELED is
                    // unsigned, so a relay can forge it; treat it as the server ending the watch, retryable.
                    retry(new UnavailableException("the server ended the watch (SERVER_SHUTDOWN) without a "
                            + "WATCH_CANCEL from this client"), false);
                }
            }
            case ConnectionDown d -> connectionDown(d.source(), d.error());
            case BackoffStarted b -> {
                if (state instanceof Connecting || state instanceof ReaderLive) {
                    state = new Backoff(carriedRebootstrap()); // a reconnect attempt failed before it was up
                }
            }
            case BackoffExpired b -> {
                if (state instanceof Backoff bo) {
                    state = new Connecting(bo.rebootstrap());
                }
            }
            case GaveUp g -> terminate(g.error() instanceof StaleStreamException s ? new Stale(s) : new Failed(g.error()));
            case Persisted p -> {
                if (p.failure() != null && liveLink() != null) {
                    retry(p.failure(), false);
                } // with no live connection the next write carries what this one could not
            }
            case Arm a -> throw new IllegalStateException("handled in dispatch");
            case Barrier b -> throw new IllegalStateException("handled in dispatch");
            case Close c -> throw new IllegalStateException("handled in dispatch");
            case Tick t -> {
                // freshness is evaluated after every event
            }
        }
    }

    // ---- connection lifecycle --------------------------------------------------------------------------------

    private void connectionUp(WatchLink conn) {
        if (conn.closedFuture().isDone()) {
            return; // it ended before it was up; its ConnectionDown (or the session's backoff) moves the state
        }
        // Any reconnect while a floor is pending asks for the base again: resuming would send the pending shard at
        // 0 without with_initial_snapshot, where no delta and no anchoring progress may be accepted for it.
        boolean rebootstrap = carriedRebootstrap() || !floors.isEmpty();
        conn.pinVersion(WIRE);
        int flags = target.flagBits() | EdgeFrame.WATCH_FLAG_SIGNED_BASE | EdgeFrame.WATCH_FLAG_SHARD_BOUND
                | EdgeFrame.WATCH_FLAG_SIGNED_PROGRESS;
        WatchCursor resume;
        if (rebootstrap) {
            // An unsigned GAP/STALE, a broken snapshot or an unreadable cursor can trigger this: it must never let an
            // older (genuine) base roll the watch back, so remember where it was, live or persisted.
            cursor.forEach((g, s) -> floors.merge(g, s, Math::max));
            persistedShadow.forEach((g, s) -> floors.merge(g, s, Math::max));
            cursor.clear();
            resume = WatchCursor.fromNow();
            flags |= EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT;
        } else {
            resume = buildCursor();
        }
        long watchId = watchIdMinter.getAsLong();
        Link link = new Link(conn, watchId, flags, resume.topologyEpoch());
        state = new AwaitCreated(link);
        readerLink = conn;
        publishedWatchId = watchId;
        EdgeFrame.WatchCreate create = new EdgeFrame.WatchCreate(
                watchId, target.scope(), target.targetKindByte(), target.pathBytes(), resume, flags);
        outbound.execute(() -> {
            try {
                conn.send(create, WIRE);
                conn.armIdleDeadline();
            } catch (IOException io) {
                conn.fail(new UnavailableException("failed to send WATCH_CREATE: " + io.getMessage(), io));
            }
        });
    }

    private void connectionDown(WatchLink source, ConfigdException error) {
        WatchLink current = currentConn();
        if (current == null || (source != null && source != current)) {
            return; // no connection to bring down, or one this watch already left
        }
        state = new Backoff(carriedRebootstrap() || forcesRebootstrap(error));
    }

    /** Hands the live connection's end to the session, which reconnects (backoff) or gives up. */
    private void retry(ConfigdException error, boolean rebootstrap) {
        WatchLink conn = currentConn();
        state = rebootstrap && conn != null ? new RebootstrapPending(conn) : new Backoff(rebootstrap);
        if (conn != null) {
            conn.fail(error);
        }
    }

    private boolean carriedRebootstrap() {
        return switch (state) {
            case Connecting c -> c.rebootstrap();
            case ReaderLive r -> r.rebootstrap();
            case Backoff b -> b.rebootstrap();
            case RebootstrapPending p -> true;
            case AwaitCreated a -> false;
            case AwaitBase a -> false;
            case Streaming s -> false;
            case Stale s -> false;
            case Failed f -> false;
            case Closed c -> false;
        };
    }

    private static boolean forcesRebootstrap(ConfigdException error) {
        return error instanceof GapUnrecoverableException || error instanceof StaleTopologyException;
    }

    private Link liveLink() {
        return switch (state) {
            case AwaitCreated a -> a.link();
            case AwaitBase a -> a.link();
            case Streaming s -> s.link();
            default -> null;
        };
    }

    /** The connection the watch is on in this state: the live one, the one being authenticated, or the dying one. */
    private WatchLink currentConn() {
        Link live = liveLink();
        if (live != null) {
            return live.conn;
        }
        return switch (state) {
            case ReaderLive r -> r.conn();
            case RebootstrapPending p -> p.conn();
            default -> null;
        };
    }

    private Source classify(WatchLink source) {
        Link live = liveLink();
        if (source == null) {
            return live != null ? Source.LIVE : Source.PENDING; // untagged: the watch's current reader
        }
        if (live != null && source == live.conn) {
            return Source.LIVE;
        }
        if (state instanceof ReaderLive r && r.conn() == source) {
            return Source.PENDING;
        }
        return Source.STALE;
    }

    // ---- frames ----------------------------------------------------------------------------------------------

    private void frame(WatchLink source, EdgeFrame frame) {
        switch (classify(source)) {
            case STALE -> {
                // From a connection this watch already left: whatever it says, nothing of it is applied.
            }
            case PENDING -> beforeCreate(frame);
            case LIVE -> {
                Link link = liveLink();
                if (link == null) {
                    beforeCreate(frame); // an untagged frame with no live connection
                } else {
                    liveFrame(link, frame);
                }
            }
        }
    }

    /**
     * W8-4a rule 4 on a connection that has no watch yet: the reader starts before authentication, and an honest
     * server sends nothing for a watch it was not asked to create, so every watch-plane frame here is refused.
     */
    private void beforeCreate(EdgeFrame frame) {
        String what = switch (frame) {
            case EdgeFrame.WatchEvent we -> {
                terminate(new Failed(unsignedEvent(we)));
                yield null;
            }
            case EdgeFrame.WatchCreated ignored -> "WATCH_CREATED";
            case EdgeFrame.WatchSnapshotBegin ignored -> "WATCH_SNAPSHOT_BEGIN";
            case EdgeFrame.WatchSnapshotChunk c when c.index() == ChainAttestation.PROGRESS_CHUNK_INDEX ->
                    "signed progress";
            case EdgeFrame.WatchSnapshotChunk ignored -> "WATCH_SNAPSHOT_CHUNK";
            case EdgeFrame.WatchSnapshotEnd ignored -> "WATCH_SNAPSHOT_END";
            case EdgeFrame.Notify ignored -> "NOTIFY";
            default -> null; // WATCH_PROGRESS (unsigned, never used here) and frames outside the watch plane
        };
        if (what != null) {
            terminate(new Failed(new ChainVerificationException(what + " on a connection before this watch's "
                    + "WATCH_CREATE: no full_chain_verify watch exists there yet")));
        }
    }

    /** The W8-4a dispatch on the live connection: everything not provably from the key holder is refused. */
    private void liveFrame(Link link, EdgeFrame frame) {
        try {
            switch (frame) {
                case EdgeFrame.WatchCreated wc -> watchCreated(link, wc);
                case EdgeFrame.WatchEvent we -> throw unsignedEvent(we);
                case EdgeFrame.WatchProgress ignored -> {
                    // Unsigned: advancing cursor[gid] on it would let an intermediary make the next genuine deltas
                    // look redelivered and be dropped. Every commit arrives as a signed delta, so nothing is lost.
                }
                case EdgeFrame.WatchSnapshotBegin b -> {
                    requireSignedBaseFor(link, b.gid(), "WATCH_SNAPSHOT_BEGIN");
                    reassemblerFor(link, b.gid()).begin(new EdgeFrame.SnapshotBegin(b.snapshotSeq(), b.chunkCount(),
                            b.totalBytes()));
                }
                case EdgeFrame.WatchSnapshotChunk c when c.index() == ChainAttestation.PROGRESS_CHUNK_INDEX ->
                        signedProgress(link, c);
                case EdgeFrame.WatchSnapshotChunk c -> {
                    requireSignedBaseFor(link, c.gid(), "WATCH_SNAPSHOT_CHUNK");
                    reassemblerFor(link, c.gid()).chunk(new EdgeFrame.SnapshotChunk(c.index(), c.bytes()));
                }
                case EdgeFrame.WatchSnapshotEnd e -> {
                    requireSignedBaseFor(link, e.gid(), "WATCH_SNAPSHOT_END");
                    signedBaseEnd(link, e);
                }
                case EdgeFrame.Notify n -> notify(link, n);
                default -> {
                    // SUBSCRIBE_OK etc. do not belong to the watch plane; ignore benignly.
                }
            }
        } catch (ChainVerificationException rejected) {
            terminate(new Failed(rejected)); // W8-4a rule 4: terminal in every state
        } catch (ConfigdException connectionEnd) {
            // A structurally broken snapshot (GAP: re-bootstrap), or anything else the session classifies.
            retry(connectionEnd, forcesRebootstrap(connectionEnd));
        }
    }

    private static ChainVerificationException unsignedEvent(EdgeFrame.WatchEvent we) {
        return new ChainVerificationException("WATCH_EVENT on a full_chain_verify watch (shard "
                + Integer.toUnsignedString(we.gid()) + ", S " + we.s()
                + "): an unsigned, edge-filtered event is not accepted in this mode");
    }

    private void watchCreated(Link link, EdgeFrame.WatchCreated wc) {
        for (EdgeFrame.ShardMode sm : wc.shards()) {
            if (sm.mode() == EdgeFrame.Mode.SNAPSHOT_FIRST && !link.negotiated(EdgeFrame.WATCH_FLAG_SIGNED_BASE)) {
                throw new ChainVerificationException("SNAPSHOT_FIRST for shard "
                        + Integer.toUnsignedString(sm.gid()) + " without a negotiated signed base");
            }
        }
        link.created = true;
        for (EdgeFrame.ShardMode sm : wc.shards()) {
            cursor.putIfAbsent(sm.gid(), 0L); // the covered shard set (from-now components at 0)
        }
        if (!createdSignalled) {
            createdSignalled = true;
            delivery.runInOrder(() -> created.complete(null));
        }
        long deadline = clock.getAsLong() + maxStalenessMs;
        for (EdgeFrame.ShardMode sm : wc.shards()) {
            freshUntil.putIfAbsent(sm.gid(), deadline);
        }
        state = floors.isEmpty() ? new Streaming(link) : new AwaitBase(link);
    }

    private void requireSignedBaseFor(Link link, int gid, String frameName) {
        if (!link.negotiated(EdgeFrame.WATCH_FLAG_SIGNED_BASE)) {
            throw new ChainVerificationException(frameName + " on a full_chain_verify watch that did not negotiate "
                    + "signed_base: an unauthenticated base state is not accepted");
        }
        requireCovered(link, gid, frameName);
    }

    private void requireCovered(Link link, int gid, String what) {
        if (!link.created) {
            throw new ChainVerificationException(what + " before WATCH_CREATED");
        }
        if (!cursor.containsKey(gid)) {
            throw new ChainVerificationException(what + " for shard " + Integer.toUnsignedString(gid)
                    + ", which this watch does not cover");
        }
    }

    private SnapshotReassembler reassemblerFor(Link link, int gid) {
        return link.catchUp.computeIfAbsent(gid, g -> new SnapshotReassembler(limits));
    }

    /**
     * W8-4c: verify one signed progress statement - signature over (gid, topologyEpoch, latestSeq, signingEpoch,
     * serverNowMillis, watch_id), latestSeq never regressing and serverNowMillis strictly advancing on this
     * connection - then mark the shard fresh once the cursor has reached latestSeq. A from-now shard with no
     * position yet is anchored at latestSeq: that is the signed meaning of "now".
     */
    private void signedProgress(Link link, EdgeFrame.WatchSnapshotChunk c) {
        int gid = c.gid();
        if (!link.negotiated(EdgeFrame.WATCH_FLAG_SIGNED_PROGRESS)) {
            throw new ChainVerificationException("signed progress on a watch that did not negotiate signed_progress");
        }
        requireCovered(link, gid, "signed progress");
        ChainAttestation.SignedProgress p;
        try {
            p = ChainAttestation.SignedProgress.decodeValue(c.bytes());
        } catch (IllegalArgumentException malformed) {
            throw new ChainVerificationException("malformed signed progress for shard "
                    + Integer.toUnsignedString(gid) + ": " + malformed.getMessage(), malformed);
        }
        if (c.watchId() != link.watchId) {
            throw new ChainVerificationException("signed progress for another watch_id");
        }
        verifier.verifyProgress(gid, link.topologyEpoch, p, link.watchId);
        Long prevSeq = link.progressLatestSeq.get(gid);
        if (prevSeq != null && p.latestSeq() < prevSeq) {
            throw new ChainVerificationException("signed progress of shard " + Integer.toUnsignedString(gid)
                    + " regressed: latestSeq " + p.latestSeq() + " < " + prevSeq);
        }
        Long prevNow = link.progressServerNow.get(gid);
        if (prevNow != null && p.serverNowMillis() <= prevNow) {
            throw new ChainVerificationException("signed progress of shard " + Integer.toUnsignedString(gid)
                    + " did not advance (serverNowMillis " + p.serverNowMillis() + " <= " + prevNow + "): replayed");
        }
        link.progressLatestSeq.put(gid, p.latestSeq());
        link.progressServerNow.put(gid, p.serverNowMillis());
        long known = cursor.get(gid);
        boolean fromNow = known == 0L && !link.negotiated(EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT)
                && !floors.containsKey(gid);
        if (fromNow && p.latestSeq() > 0L) {
            cursor.put(gid, p.latestSeq());
            verifier.advance(gid, p.signingEpoch());
            checkpoint(link);
        }
        link.pendingProgress.put(gid, p);
        settleProgress(link, gid);
    }

    /** Marks {@code gid} fresh if its cursor has reached the latest pending signed progress statement. */
    private void settleProgress(Link link, int gid) {
        ChainAttestation.SignedProgress p = link.pendingProgress.get(gid);
        if (p != null && cursor.getOrDefault(gid, 0L) >= p.latestSeq()) {
            link.pendingProgress.remove(gid);
            freshUntil.merge(gid, p.serverNowMillis() + maxStalenessMs, Math::max);
        }
    }

    /**
     * W8-4a, per delta: drop a redelivery ({@code S <= cursor[gid]}) before any check, so a crash between the
     * cursor and epoch saves can never turn a resume into a replay reject; then verify the gid-bound signature and
     * epoch, require the unsigned {@code seq} to equal the signed {@code toVersion} and {@code fromVersion} to equal
     * {@code cursor[gid]} (a component still at 0 on a watch that did not request a base is from-now and is anchored
     * by its first verified delta), and only then advance the cursor by {@code toVersion} and emit. A rejected delta
     * emits nothing; the deltas before it in the same NOTIFY were emitted and their progress is persisted.
     */
    private void notify(Link link, EdgeFrame.Notify n) {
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
                requireCovered(link, gid, "NOTIFY");
                long known = cursor.get(gid);
                if (notification.seq() <= known) {
                    continue; // at-least-once redelivery (W6-1)
                }
                if (known == 0L && floors.getOrDefault(gid, 0L) > 0L) {
                    throw new ChainVerificationException("delta for shard " + Integer.toUnsignedString(gid)
                            + " before the base requested by a re-bootstrap from position " + floors.get(gid));
                }
                // Only a pure from-now component may be anchored by a delta. Once a base was requested the shard
                // starts at the attested base (or at version 0 if it is empty), so a delta cannot stand in for it.
                boolean anchoring = known == 0L && !link.negotiated(EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT);
                verifier.verifyShardBound(gid, link.topologyEpoch, notification, anchoring);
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
                    delivery.offer(new WatchEvent(gid, delta.toVersion(), notification.commitTimestampMillis(),
                            matching));
                }
            }
        } finally {
            if (advanced) {
                // Asynchronous and never throwing: a failed write comes back as an event, so it can neither
                // replace a verification failure of this NOTIFY nor block the loop.
                checkpoint(link);
                for (Integer g : List.copyOf(link.pendingProgress.keySet())) {
                    settleProgress(link, g);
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
    private void signedBaseEnd(Link link, EdgeFrame.WatchSnapshotEnd e) {
        SnapshotReassembler r = reassemblerFor(link, e.gid());
        long beginSeq = r.snapshotSeq();
        byte[] body = r.endBody(new EdgeFrame.SnapshotEnd(e.snapshotSeq())); // structural failure -> re-bootstrap
        link.catchUp.remove(e.gid());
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
        if (a.gid() != e.gid() || a.topologyEpoch() != link.topologyEpoch || a.snapshotSeq() != e.snapshotSeq()
                || beginSeq != e.snapshotSeq() || parsed.snapshot().version() != e.snapshotSeq()) {
            throw new ChainVerificationException("base attestation " + a + " does not describe " + where
                    + " (begin seq " + beginSeq + ", body seq " + parsed.snapshot().version()
                    + ", topology epoch " + link.topologyEpoch + ")");
        }
        verifier.verifyBase(a, ChainAttestation.sha256Prefix(body, parsed.trailerStart()));
        long seq = e.snapshotSeq();
        long live = cursor.get(e.gid());
        if (seq < live && !floors.containsKey(e.gid())) {
            return; // an older (genuine) base on a live position: discarded, never a regression
        }
        // Two floors survive the cleared cursor of every re-bootstrap path: the position held before it and the
        // epoch high-water (watch and client-wide). A base below either is a captured older state. Not terminal - a
        // lagging serving node sends one honestly - but never applied: re-bootstrap on a new connection. A relay
        // that keeps offering it is ended by the W8-4c staleness bound, not by the reconnect budget.
        long seqFloor = Math.max(live, floors.getOrDefault(e.gid(), 0L));
        long epochFloor = verifier.baseFloor(e.gid());
        if (seq < seqFloor || a.signingEpoch() < epochFloor) {
            retry(new UnavailableException("base for " + where + " (signing epoch " + a.signingEpoch()
                    + ") is below what this client already holds for the shard (position " + seqFloor
                    + ", epoch " + epochFloor + "): a stale or replayed base is never applied (W8-4b)"), true);
            return;
        }
        floors.remove(e.gid());
        cursor.put(e.gid(), seq);
        verifier.advance(e.gid(), a.signingEpoch());
        List<ConfigChange> changes = new ArrayList<>();
        parsed.snapshot().data().forEach((key, vv) -> {
            if (target.matches(key)) {
                changes.add(ConfigChange.put(key, vv.valueUnsafe(), seq));
            }
        });
        if (!changes.isEmpty()) {
            delivery.offer(new WatchEvent(e.gid(), seq, a.commitTimestampMillis(), changes));
        }
        checkpoint(link);
        settleProgress(link, e.gid());
        if (floors.isEmpty() && state instanceof AwaitBase ab) {
            state = new Streaming(ab.link());
        }
    }

    // ---- freshness, terminal, persistence --------------------------------------------------------------------

    private void checkFreshness() {
        long now = clock.getAsLong();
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
        if (staleShard != null) {
            terminate(new Stale(new StaleStreamException("full_chain_verify watch is stale: shard " + staleShard
                    + " has had no verified signed progress it caught up with for more than " + maxStalenessMs
                    + " ms (W8-4c) - the stream may be withheld, frozen or replayed")));
        }
    }

    /**
     * The single completion path. Entered at most once (callers check the phase); afterwards {@link #dispatch}
     * drops every event, so nothing more is applied or emitted. The live connection, if any, is failed with the
     * cause so the session stops; the application learns the end on the delivery lane, after every event emitted
     * before it.
     */
    private void terminate(State terminal) {
        WatchLink conn = currentConn();
        state = terminal;
        ended = true;
        terminatedAtMs = clock.getAsLong();
        ConfigdException cause = causeOf(terminal);
        if (cause != null && conn != null) {
            conn.fail(cause); // a no-op on a connection that already ended
        }
        delivery.end(cause, () -> completeTerminal(cause));
    }

    private static ConfigdException causeOf(State terminal) {
        return switch (terminal) {
            case Stale s -> s.cause();
            case Failed f -> f.cause();
            default -> null;
        };
    }

    private void completeTerminal(ConfigdException cause) {
        if (cause == null) {
            watchTerminal.complete(null); // an application close is a normal end
            return;
        }
        created.completeExceptionally(cause);
        watchTerminal.completeExceptionally(cause);
    }

    /** A subscriber blocked in onNext must not keep the end from the application's futures indefinitely. */
    private void graceCheck() {
        if (!watchTerminal.isDone() && clock.getAsLong() - terminatedAtMs >= TERMINAL_HANDOFF_GRACE_MS) {
            ConfigdException cause = causeOf(state);
            backing.execute(() -> completeTerminal(cause));
        }
    }

    private void close(CompletableFuture<Void> done) {
        if (state.phase().terminal()) {
            done.complete(null);
            return;
        }
        Link live = liveLink();
        terminate(new Closed());
        if (live == null) {
            done.complete(null);
            return;
        }
        outbound.execute(() -> {
            try {
                live.conn.send(new EdgeFrame.WatchCancel(live.watchId), WIRE); // best-effort cancel
            } catch (IOException ignored) {
                // the connection is going away anyway
            } finally {
                done.complete(null);
            }
        });
    }

    /**
     * Acks the max applied S on the live connection and schedules one cursor-then-epoch write. The snapshot of both
     * is taken here, on the loop, so the write can never pair a cursor with an epoch from a later delta.
     */
    private void checkpoint(Link link) {
        long maxS = 0L;
        for (long s : cursor.values()) {
            maxS = Math.max(maxS, s);
        }
        EdgeFrame.CursorAck ack = new EdgeFrame.CursorAck(maxS);
        WatchLink conn = link.conn;
        outbound.execute(() -> {
            try {
                conn.send(ack, WIRE);
            } catch (IOException ignored) {
                // reconnect re-creates and re-acks
            }
        });
        WatchCursor toSave = cursorKey == null ? null : persistableCursor();
        if (toSave != null) {
            persistedShadow = toMap(toSave);
        }
        SignedChainVerifier.EpochCheckpoint epochs = verifier.takeCheckpoint();
        persistence.execute(() -> write(toSave, epochs));
    }

    /** Persistence lane: the cursor first, then the epochs it covers; the result comes back as an event. */
    private void write(WatchCursor toSave, SignedChainVerifier.EpochCheckpoint epochs) {
        SignedChainVerifier.EpochCheckpoint pending = unwritten.merge(epochs);
        UnavailableException failure = null;
        if (toSave != null) {
            try {
                cursorStore.save(cursorKey, toSave);
            } catch (RuntimeException e) {
                failure = new UnavailableException("failed to persist the watch cursor: " + e.getMessage(), e);
            }
        }
        if (failure == null) {
            try {
                verifier.persist(pending);
                pending = SignedChainVerifier.EpochCheckpoint.EMPTY;
            } catch (RuntimeException e) {
                failure = new UnavailableException("failed to persist the epoch high-water: " + e.getMessage(), e);
            }
        }
        unwritten = pending;
        post(new Persisted(failure));
    }

    /**
     * The cursor to persist. A shard waiting for the base of a forced re-bootstrap sits at 0 in memory, and a
     * persisted 0 reads back as a from-now component that a restart would anchor at the next signed "now",
     * skipping everything after its old position (W6-1, W8-4a rule 10). Such a shard is persisted at its floor.
     */
    private WatchCursor persistableCursor() {
        if (floors.isEmpty()) {
            return buildCursor();
        }
        Map<Integer, Long> merged = new HashMap<>(cursor);
        floors.forEach((g, floor) -> merged.merge(g, floor, Math::max));
        return sorted(merged);
    }

    private void publish() {
        publishedCursor = buildCursor();
    }

    /** The wire cursor: components sorted by UNSIGNED gid ascending; empty means from-now. */
    private WatchCursor buildCursor() {
        return cursor.isEmpty() ? WatchCursor.fromNow() : sorted(cursor);
    }

    private static WatchCursor sorted(Map<Integer, Long> components) {
        List<WatchCursor.Component> list = new ArrayList<>(components.size());
        components.forEach((gid, s) -> list.add(new WatchCursor.Component(gid, s)));
        list.sort(Comparator.comparingLong(c -> Integer.toUnsignedLong(c.gid())));
        return new WatchCursor(list);
    }

    private static Map<Integer, Long> toMap(WatchCursor c) {
        Map<Integer, Long> m = new HashMap<>();
        for (WatchCursor.Component x : c.components()) {
            m.put(x.gid(), x.s());
        }
        return Map.copyOf(m);
    }
}
