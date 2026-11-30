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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * One full_chain_verify watch (RFC 02 W8-4a / W8-4b / W8-4c) as an explicit state machine driven by a single
 * serial event loop.
 *
 * <p><b>States.</b> {@code S0} connecting; {@code S0b} a connection's reader is live but it is not authenticated
 * (no {@code WATCH_CREATE} sent on it); {@code S1} {@code WATCH_CREATE} sent, awaiting {@code WATCH_CREATED};
 * {@code S1b} created, awaiting the signed coverage statement (W8-4d) that says which shards the watch covers;
 * {@code S2} covered with a re-bootstrap floor still pending; {@code S3} streaming; {@code S4} a re-bootstrap was
 * decided and the connection is going down; {@code S5} no connection, awaiting the session's reconnect or give-up;
 * terminal {@code T1} stale (W8-4c), {@code T2} failed, and {@code C} closed by the application. The per-connection
 * negotiation ({@link Link}) lives only in {@code S1}..{@code S3}, so nothing negotiated on one connection is ever
 * consulted on another. What must survive every connection lives on the watch: the owed re-bootstrap
 * ({@code rebootstrapOwed}), the per-shard floors, the covered set and the freshness deadlines.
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
 * every non-terminal state, always runs. None of them can grow without bound either: acks coalesce to the latest,
 * writes to the store merge into one pending write, and the reader parks while frames, events (both counted in
 * bytes too) or socket writes back up.
 *
 * <p><b>Invariants.</b> One terminal ({@link #terminate}, entered at most once, after which every event is dropped
 * and nothing is emitted); a terminal within {@code maxStaleness} (plus one timer period) of the last fresh point
 * in every state; nothing accepted from a connection before its verified coverage statement, and staleness judged
 * over the signed covered set; a position persisted and published only once the application holds every event
 * before it, and the cursor persisted before the epoch high-water; a shard at position 0 resumed only by asking
 * for its base; no position of one topology epoch sent at another; a pending floor persisted as
 * {@code max(cursor, floor)}, an unknown one (unreadable cursor) never persisted over, and any reconnect while a
 * re-bootstrap or a floor is pending asking for the base; every base handed to the application as a
 * {@link WatchEvent.Kind#BASE} replacement, including an empty one for every shard a signed new topology epoch
 * drops, before any position of that epoch is persisted; a {@code WATCH_CANCELED} ack honoured only in {@code C}.
 */
final class FullChainWatch {

    static final byte WIRE = EdgeFrameCodec.EDGE_WIRE_VERSION_V2;
    static final int BACKLOG_CAP = 4096;
    /** The most bytes of frames waiting for the loop, or of events waiting for the application, before parking. */
    static final long BACKLOG_BYTES_CEILING = 64L << 20;
    /** Writes waiting for the socket before the reader parks; acks coalesce, so an honest stream needs a few. */
    static final int OUTBOUND_CAP = 64;
    /** Signed progress statements held per shard while its cursor is behind them. */
    static final int PENDING_PROGRESS_CAP = 16;
    /** How long a terminal may sit behind a blocked subscriber before the futures complete without it. */
    static final long TERMINAL_HANDOFF_GRACE_MS = 1_000;

    enum Phase {
        S0_CONNECTING, S0B_READER_LIVE, S1_AWAIT_CREATED, S1B_AWAIT_COVERAGE, S2_AWAIT_BASE, S3_STREAMING,
        S4_REBOOTSTRAP_PENDING, S5_BACKOFF, T1_STALE, T2_FAILED, C_CLOSED;

        boolean terminal() {
            return this == T1_STALE || this == T2_FAILED || this == C_CLOSED;
        }
    }

    sealed interface State {
        Phase phase();
    }

    record Connecting() implements State {
        public Phase phase() {
            return Phase.S0_CONNECTING;
        }
    }

    record ReaderLive(WatchLink conn) implements State {
        public Phase phase() {
            return Phase.S0B_READER_LIVE;
        }
    }

    record AwaitCreated(Link link) implements State {
        public Phase phase() {
            return Phase.S1_AWAIT_CREATED;
        }
    }

    record AwaitCoverage(Link link) implements State {
        public Phase phase() {
            return Phase.S1B_AWAIT_COVERAGE;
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

    record Backoff() implements State {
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
        /** This WATCH_CREATE asked for a base for every shard because a re-bootstrap was owed. */
        final boolean rebootstrap;
        /** This WATCH_CREATE named a topology epoch other than the watch's: its coverage, once verified, proves it. */
        final boolean epochChange;
        /** The unsigned WATCH_CREATED shard list, held until the signed coverage confirms it. */
        int[] claimedGids;
        final Map<Integer, Long> progressLatestSeq = new HashMap<>();
        final Map<Integer, Long> progressServerNow = new HashMap<>();
        /** Per shard, the verified statements its cursor has not reached yet, oldest first. */
        final Map<Integer, ArrayDeque<ChainAttestation.SignedProgress>> pendingProgress = new HashMap<>();
        final Map<Integer, SnapshotReassembler> catchUp = new HashMap<>();
        /** The latest CURSOR_ACK not yet written (-1: none); only the latest matters, so acks coalesce here. */
        final AtomicLong ackToSend = new AtomicLong(-1L);
        final AtomicBoolean ackScheduled = new AtomicBoolean();

        Link(WatchLink conn, long watchId, int flags, long topologyEpoch, boolean rebootstrap, boolean epochChange) {
            this.conn = conn;
            this.watchId = watchId;
            this.flags = flags;
            this.topologyEpoch = topologyEpoch;
            this.rebootstrap = rebootstrap;
            this.epochChange = epochChange;
        }

        boolean negotiated(int flag) {
            return (flags & flag) != 0;
        }
    }

    private enum Source { LIVE, PENDING, STALE }

    /** SAVE: cursor then epochs; EPOCHS_ONLY: the watch is not persisted; HOLD: the position is unknown (rule 9). */
    private enum WriteMode { SAVE, EPOCHS_ONLY, HOLD }

    /** One checkpoint: the cursor to publish (and in SAVE mode persist) and the epoch advances it covers. */
    private record PersistPoint(WatchCursor cursor, WriteMode mode, SignedChainVerifier.EpochCheckpoint epochs)
            implements WatchDelivery.Checkpoint {
        @Override
        public WatchDelivery.Checkpoint merge(WatchDelivery.Checkpoint later) {
            PersistPoint l = (PersistPoint) later;
            return new PersistPoint(l.cursor, l.mode, epochs.merge(l.epochs));
        }
    }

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
    /** Sealed when the session closes: no store write starts after that (see {@link #sealPersistence}). */
    private final PersistenceGate persistGate = new PersistenceGate();
    /** Runs every application callback, so an application call made from one ({@code onNext}) is on this lane. */
    private final SerialLane deliveryLane;
    private final WatchDelivery delivery;

    // Loop-confined.
    private State state;
    private final Map<Integer, Long> cursor = new HashMap<>();
    /**
     * W8-4a rules 9 and 10: the next WATCH_CREATE must ask for the base of every shard. Set by every forced
     * re-bootstrap; cleared only once a connection that asked for it has a verified coverage statement, which turns
     * it into a floor per covered shard. Never derived from the connection state, so no reconnect can lose it.
     */
    private boolean rebootstrapOwed;
    /** W8-4a rule 10: per shard, the position held before the last forced re-bootstrap, until its base lands. */
    private final Map<Integer, Long> floors = new HashMap<>();
    /**
     * The persisted cursor existed but could not be read, so the true position of every shard is unknown until
     * each has a verified base. Until then the cursor is not persisted: the unreadable record is what makes a
     * restart re-bootstrap again, and any value written over it could only be a position the watch never held.
     */
    private boolean positionUnknown;
    /** W8-4d: the shards a key holder signed that this watch covers; null until the first verified statement. */
    private Set<Integer> coveredSet;
    /** W8-4c: per covered shard, the wall-clock instant it stops being fresh. */
    private final Map<Integer, Long> freshUntil = new HashMap<>();
    /** What this watch last handed to the cursor store (or found there at start): the persisted floor source. */
    private Map<Integer, Long> persistedShadow = Map.of();
    private long watchFreshUntil = Long.MAX_VALUE;
    private long maxStalenessMs = ConfigdClientConfig.DEFAULT_FULL_CHAIN_MAX_STALENESS.toMillis();
    private LongSupplier clock = System::currentTimeMillis;
    private long terminatedAtMs;
    private boolean createdSignalled;
    /**
     * The topology epoch the cursor, the floors and the covered set belong to. It changes only when a serving node
     * signs coverage at another epoch (W8-4d), never on the unsigned STALE_TOPOLOGY that suggested trying it.
     */
    private long topologyEpoch;
    /** The epoch the next WATCH_CREATE names: {@link #topologyEpoch}, or a higher one a STALE_TOPOLOGY suggested. */
    private long attemptEpoch;

    /** Persistence-lane-confined: epochs a failed write could not make durable, folded into the next one. */
    private SignedChainVerifier.EpochCheckpoint unwritten = SignedChainVerifier.EpochCheckpoint.EMPTY;
    /** Released checkpoints not yet written, merged into one: a stalled store holds one write, not one per frame. */
    private final Object writeSlotLock = new Object();
    private PersistPoint writeSlot; // guarded by writeSlotLock
    private boolean writeScheduled; // guarded by writeSlotLock

    // Published for other threads.
    private volatile WatchCursor publishedCursor;
    private volatile long publishedWatchId;
    private volatile boolean ended;
    private volatile WatchLink readerLink;
    private final long backlogBytesCap;
    private final AtomicInteger queuedFrames = new AtomicInteger();
    private final AtomicLong queuedFrameBytes = new AtomicLong();
    private final AtomicInteger outboundQueued = new AtomicInteger();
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
        this.deliveryLane = new SerialLane("fcv-delivery", backing);
        this.delivery = new WatchDelivery(deliveryLane, this::wakeReader, c -> released((PersistPoint) c));
        this.backlogBytesCap = Math.min(limits.maxSnapshotTotalBytes(), BACKLOG_BYTES_CEILING);

        // Seed: an explicit resume, else the persisted cursor, else from-now. A persisted cursor that exists but
        // cannot be read is a forced re-bootstrap (W8-4a rule 9), never a silent from-now.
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
                case UNREADABLE -> {
                    rebootstrapOwed = true;
                    positionUnknown = true;
                }
                default -> {
                }
            }
        }
        for (WatchCursor.Component c : start.components()) {
            cursor.put(c.gid(), c.s());
        }
        this.topologyEpoch = start.topologyEpoch();
        this.attemptEpoch = topologyEpoch;
        this.state = new Connecting();
        this.publishedCursor = start;
    }

    // ---- inputs: any thread; each only enqueues -------------------------------------------------------------

    void post(Event event) {
        if (event instanceof Frame f) {
            queuedFrames.incrementAndGet();
            queuedFrameBytes.addAndGet(weight(f.frame()));
        }
        loop.execute(() -> handle(event));
    }

    void enforceFreshness(long maxStalenessMs, LongSupplier wallClock, ScheduledExecutorService scheduler) {
        post(new Arm(maxStalenessMs, wallClock));
        long period = Math.max(20L, Math.min(1_000L, maxStalenessMs / 4));
        ScheduledFuture<?> t = scheduler.scheduleAtFixedRate(() -> post(TICK), period, period, TimeUnit.MILLISECONDS);
        watchTerminal.whenComplete((v, ex) -> t.cancel(false));
    }

    /** The application's close: enqueues it and waits (bounded) until the cancel is on the wire. */
    void close() {
        CompletableFuture<Void> done = new CompletableFuture<>();
        post(new Close(done));
        awaitQuietly(done);
    }

    /**
     * Waits (bounded) until every event already enqueued is handled, the application has been handed what it can
     * take, and every write those deliveries released is durable.
     */
    void awaitQuiescent() {
        CompletableFuture<Void> reached = new CompletableFuture<>();
        post(new Barrier(reached));
        if (!awaitQuietly(reached)) {
            return;
        }
        CompletableFuture<Void> delivered = new CompletableFuture<>();
        delivery.runInOrder(() -> delivered.complete(null));
        if (awaitQuietly(delivered)) {
            CompletableFuture<Void> written = new CompletableFuture<>();
            persistence.execute(() -> written.complete(null));
            awaitQuietly(written);
        }
    }

    private boolean awaitQuietly(CompletableFuture<Void> f) {
        if (loop.inLane() || outbound.inLane() || persistence.inLane() || deliveryLane.inLane()) {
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

    /**
     * The position the application holds: what the last checkpoint released after delivery carried, the same value
     * the cursor store is given. A shard that owes a base appears at its floor, and a shard known to be at 0 as 0,
     * so resuming from this cursor never resumes from-now past a commit the application did not get.
     */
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

    /**
     * Parks the reader once a full buffer waits on either side of the loop, counted in frames or events and in
     * bytes, or once writes back up behind the socket. Each bound is checked before the next frame is read, so a
     * side holds at most its cap plus one frame's worth.
     */
    boolean wantsMoreFrames() {
        return queuedFrames.get() < BACKLOG_CAP && queuedFrameBytes.get() < backlogBytesCap
                && delivery.backlog() < BACKLOG_CAP && delivery.backlogBytes() < backlogBytesCap
                && outboundQueued.get() < OUTBOUND_CAP;
    }

    /** For tests: the bytes of events waiting for the application. */
    long deliveryBacklogBytes() {
        return delivery.backlogBytes();
    }

    /** For tests on a manual executor: the current phase. */
    Phase phase() {
        return state.phase();
    }

    /** For tests on a manual executor: the loop's own cursor (ahead of {@link #cursorVector} until delivery). */
    WatchCursor liveCursor() {
        return buildCursor();
    }

    /** For tests on a manual executor: the topology epoch the watch's positions belong to. */
    long topologyEpoch() {
        return topologyEpoch;
    }

    /** For tests on a manual executor: whether a re-bootstrap floor is still waiting for its base. */
    boolean floorPending() {
        return !floors.isEmpty();
    }

    /** For tests on a manual executor: whether the next WATCH_CREATE must ask for the base. */
    boolean baseOwed() {
        return rebootstrapOwed || !floors.isEmpty() || cursor.containsValue(0L) || attemptEpoch != topologyEpoch;
    }

    /** For tests on a manual executor: whether an unreadable cursor's position is still unknown (never saved over). */
    boolean positionUnknown() {
        return positionUnknown;
    }

    private void wakeReader() {
        WatchLink r = readerLink;
        if (r != null) {
            r.wakeReader();
        }
    }

    // ---- the loop --------------------------------------------------------------------------------------------

    private void handle(Event event) {
        if (event instanceof Frame f) {
            long w = weight(f.frame());
            long bytesLeft = queuedFrameBytes.addAndGet(-w);
            boolean bytesCrossed = bytesLeft < backlogBytesCap / 2 && bytesLeft + w >= backlogBytesCap / 2;
            if (queuedFrames.decrementAndGet() == BACKLOG_CAP / 2 || bytesCrossed) {
                wakeReader();
            }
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
                state = new ReaderLive(r.conn());
                readerLink = r.conn();
            }
            case ConnectionUp u -> connectionUp(u.conn());
            case Frame f -> frame(f.source(), f.frame());
            case PerWatchEnded p -> {
                if (classify(p.source()) == Source.LIVE) {
                    noteTopologyHint(p.error());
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
                    state = new Backoff(); // a reconnect attempt failed before it was up
                }
            }
            case BackoffExpired b -> {
                if (state instanceof Backoff) {
                    state = new Connecting();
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
        // Only the connection whose reader this watch saw start, and has not seen end, can carry the watch. A
        // reader that died before authentication ends the connection (ConnectionDown) before its ConnectionUp
        // may be handled, while its closed future can still be incomplete: creating there would strand the watch
        // on a dead connection and ignore the backoff that follows.
        if (!(state instanceof ReaderLive r) || r.conn() != conn || conn.closedFuture().isDone()) {
            return;
        }
        // Any reconnect while a re-bootstrap or a floor is pending asks for the base again: resuming would send the
        // pending shard at 0 without with_initial_snapshot, where no delta and no anchoring progress may be
        // accepted for it. So does a shard whose position is 0: on the wire 0 means from-now (W3-4), so the only
        // way to resume it without skipping its first commits is to ask for its base. A from-now watch has no
        // component at all until its first coverage, so it stays from-now only until it has a position.
        boolean epochChange = attemptEpoch != topologyEpoch;
        boolean rebootstrap = epochChange || rebootstrapOwed || !floors.isEmpty() || cursor.containsValue(0L);
        conn.pinVersion(WIRE);
        int flags = target.flagBits() | EdgeFrame.WATCH_FLAG_SIGNED_BASE | EdgeFrame.WATCH_FLAG_SHARD_BOUND
                | EdgeFrame.WATCH_FLAG_SIGNED_PROGRESS;
        WatchCursor resume;
        if (epochChange) {
            // No position of this epoch is sent to the other; they stay as floors here until a signed coverage
            // statement proves the other epoch, since the STALE_TOPOLOGY that suggested it is unsigned.
            resume = WatchCursor.fromNow(attemptEpoch);
            flags |= EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT;
        } else if (rebootstrap) {
            // An unsigned GAP/STALE, a broken snapshot or an unreadable cursor can trigger this: it must never let an
            // older (genuine) base roll the watch back, so remember where it was, live or persisted.
            cursor.forEach((g, s) -> floors.merge(g, s, Math::max));
            persistedShadow.forEach((g, s) -> floors.merge(g, s, Math::max));
            cursor.clear();
            resume = WatchCursor.fromNow(topologyEpoch);
            flags |= EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT;
        } else {
            resume = buildCursor();
        }
        long watchId = watchIdMinter.getAsLong();
        Link link = new Link(conn, watchId, flags, resume.topologyEpoch(), rebootstrap, epochChange);
        state = new AwaitCreated(link);
        readerLink = conn;
        publishedWatchId = watchId;
        EdgeFrame.WatchCreate create = new EdgeFrame.WatchCreate(
                watchId, target.scope(), target.targetKindByte(), target.pathBytes(), resume, flags);
        send(() -> {
            try {
                conn.send(create, WIRE);
                conn.armIdleDeadline();
            } catch (IOException io) {
                conn.fail(new UnavailableException("failed to send WATCH_CREATE: " + io.getMessage(), io));
            }
        });
    }

    /** Every socket write goes through here, so the reader parks while writes back up (wantsMoreFrames). */
    private void send(Runnable write) {
        outboundQueued.incrementAndGet();
        outbound.execute(() -> {
            try {
                write.run();
            } finally {
                outboundQueued.decrementAndGet();
            }
        });
    }

    /**
     * A STALE_TOPOLOGY that names the serving node's current epoch: the next WATCH_CREATE names it, if it is above
     * the watch's own. It is unsigned, so nothing else changes until a coverage statement at that epoch verifies;
     * a lower epoch (a node behind the topology this watch already holds) is never followed.
     */
    private void noteTopologyHint(ConfigdException error) {
        if (error instanceof StaleTopologyException stale) {
            stale.serverTopologyEpoch().ifPresent(e -> attemptEpoch = Math.max(topologyEpoch, e));
        }
    }

    private void connectionDown(WatchLink source, ConfigdException error) {
        WatchLink current = currentConn();
        if (current == null || (source != null && source != current)) {
            return; // no connection to bring down, or one this watch already left
        }
        noteTopologyHint(error);
        if (forcesRebootstrap(error)) {
            rebootstrapOwed = true;
        }
        state = new Backoff();
    }

    /** Hands the live connection's end to the session, which reconnects (backoff) or gives up. */
    private void retry(ConfigdException error, boolean rebootstrap) {
        retry(error, rebootstrap, false);
    }

    /** As above; {@code lagging}: the serving node is behind this watch, which the session never gives up on. */
    private void retry(ConfigdException error, boolean rebootstrap, boolean lagging) {
        WatchLink conn = currentConn();
        if (rebootstrap) {
            rebootstrapOwed = true;
        }
        state = rebootstrap && conn != null ? new RebootstrapPending(conn) : new Backoff();
        if (conn != null) {
            if (lagging) {
                conn.failLagging(error);
            } else {
                conn.fail(error);
            }
        }
    }

    private static boolean forcesRebootstrap(ConfigdException error) {
        return error instanceof GapUnrecoverableException || error instanceof StaleTopologyException;
    }

    private Link liveLink() {
        return switch (state) {
            case AwaitCreated a -> a.link();
            case AwaitCoverage a -> a.link();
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
            case EdgeFrame.WatchSnapshotChunk c when c.index() == ChainAttestation.COVERAGE_CHUNK_INDEX ->
                    "signed coverage";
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
                case EdgeFrame.WatchSnapshotChunk c when c.index() == ChainAttestation.COVERAGE_CHUNK_INDEX ->
                        signedCoverage(link, c);
                case EdgeFrame.WatchSnapshotChunk c -> {
                    requireSignedBaseFor(link, c.gid(), "WATCH_SNAPSHOT_CHUNK");
                    SnapshotReassembler r = reassemblerFor(link, c.gid());
                    SnapshotReassembler.requireConnectionBudget(link.catchUp.values(), limits, c.bytes().length);
                    r.chunk(new EdgeFrame.SnapshotChunk(c.index(), c.bytes()));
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

    /**
     * W5-5: the one WATCH_CREATED of this connection. Its shard list is unsigned, so it only records the claim the
     * signed coverage statement must then confirm (W8-4d); nothing is created, covered or made fresh by it.
     */
    private void watchCreated(Link link, EdgeFrame.WatchCreated wc) {
        if (!(state instanceof AwaitCreated)) {
            throw new ChainVerificationException("a second WATCH_CREATED for this watch on one connection: an honest"
                    + " server sends exactly one (W5-5)");
        }
        for (EdgeFrame.ShardMode sm : wc.shards()) {
            if (sm.mode() == EdgeFrame.Mode.SNAPSHOT_FIRST && !link.negotiated(EdgeFrame.WATCH_FLAG_SIGNED_BASE)) {
                throw new ChainVerificationException("SNAPSHOT_FIRST for shard "
                        + Integer.toUnsignedString(sm.gid()) + " without a negotiated signed base");
            }
        }
        link.claimedGids = wc.shards().stream().mapToInt(EdgeFrame.ShardMode::gid).toArray();
        state = new AwaitCoverage(link);
    }

    /**
     * W8-4d: the serving node's signed statement of exactly which shards it streams to this watch. It must verify
     * with this connection's nonce and topology epoch, equal the WATCH_CREATED list, and equal what earlier
     * connections of the watch were signed to cover. Only then is the watch created: the covered set, the shards'
     * freshness deadlines and a pending re-bootstrap's floors all come from the signed set.
     */
    private void signedCoverage(Link link, EdgeFrame.WatchSnapshotChunk c) {
        switch (state) {
            case AwaitCoverage ignored -> {
            }
            case AwaitCreated ignored -> throw new ChainVerificationException("signed coverage before WATCH_CREATED");
            default -> throw new ChainVerificationException("a second signed coverage statement on one connection");
        }
        if (c.watchId() != link.watchId || c.gid() != ChainAttestation.COVERAGE_CHUNK_GID) {
            throw new ChainVerificationException("signed coverage for another watch_id or with a shard in its header");
        }
        ChainAttestation.SignedCoverage coverage;
        try {
            coverage = ChainAttestation.SignedCoverage.decodeValue(c.bytes());
        } catch (IllegalArgumentException malformed) {
            throw new ChainVerificationException("malformed signed coverage: " + malformed.getMessage(), malformed);
        }
        verifier.verifyCoverage(link.topologyEpoch, coverage, link.watchId);
        int[] signed = coverage.gids();
        int[] claimed = link.claimedGids.clone();
        sortUnsigned(claimed);
        if (!Arrays.equals(signed, claimed)) {
            throw new ChainVerificationException("WATCH_CREATED lists shards " + gidList(claimed)
                    + " but the serving node signed coverage of " + gidList(signed) + " (W8-4d)");
        }
        Set<Integer> covered = new HashSet<>();
        for (int g : signed) {
            covered.add(g);
        }
        List<Integer> dropped = List.of();
        if (link.epochChange) {
            dropped = heldOutside(covered);
            adoptEpoch(link.topologyEpoch);
        }
        if (coveredSet != null && !coveredSet.equals(covered)) {
            throw new ChainVerificationException("the signed coverage changed between connections of one watch in "
                    + "topology epoch " + link.topologyEpoch + ": " + coveredSet + " then " + covered);
        }
        for (Integer g : cursor.keySet()) {
            requireInSigned(covered, g, "the watch cursor");
        }
        for (Integer g : floors.keySet()) {
            requireInSigned(covered, g, "a re-bootstrap floor");
        }
        coveredSet = Set.copyOf(covered);
        long deadline = clock.getAsLong() + maxStalenessMs;
        for (int g : signed) {
            cursor.putIfAbsent(g, 0L); // from-now components at 0
            freshUntil.putIfAbsent(g, deadline);
            if (link.negotiated(EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT) && cursor.get(g) == 0L) {
                floors.putIfAbsent(g, 0L); // asked for, a shard with no known position owes its base (W5-10a)
            }
        }
        if (link.rebootstrap) {
            rebootstrapOwed = false; // carried on by the per-shard floors from here
        }
        // A key holder signed that the new epoch has none of these shards, so the target holds nothing there: that
        // empty base is offered ahead of the checkpoint below, so no position of the new epoch is persisted before
        // the application has it (a restart that lost it would re-hydrate from the old epoch and offer it again).
        for (int g : dropped) {
            delivery.offer(WatchEvent.base(g, 0L, 0L, List.of(), topologyEpoch), EVENT_OVERHEAD);
        }
        state = floors.isEmpty() ? new Streaming(link) : new AwaitBase(link);
        settleKnownPosition();
        // The covered shards now have positions (0 included), which Watch.cursor() carries before awaitCreated
        // returns: the release is ordered ahead of the completion on the delivery side.
        checkpoint(link);
        if (!createdSignalled) {
            createdSignalled = true;
            delivery.runInOrder(() -> created.complete(null));
        }
    }

    /** The shards this watch holds a position, a floor or a signed coverage of that {@code covered} lacks. */
    private List<Integer> heldOutside(Set<Integer> covered) {
        Set<Integer> held = new HashSet<>(cursor.keySet());
        held.addAll(floors.keySet());
        held.addAll(persistedShadow.keySet());
        if (coveredSet != null) {
            held.addAll(coveredSet);
        }
        held.removeAll(covered);
        List<Integer> out = new ArrayList<>(held);
        out.sort(Comparator.comparingLong(Integer::toUnsignedLong));
        return out;
    }

    /**
     * A key holder signed coverage at {@code epoch}, which this watch's positions do not belong to. A reshard
     * renumbers shards, so none of them carries over: the cursor, the floors, the persisted shadow and the covered
     * set are dropped, and every shard of the new epoch owes its base (floor 0, set by the caller's coverage path).
     * The signing-epoch high-waters stay: they are replay floors, never positions, and only ever rise.
     */
    private void adoptEpoch(long epoch) {
        cursor.clear();
        floors.clear();
        persistedShadow = Map.of();
        coveredSet = null;
        freshUntil.clear();
        topologyEpoch = epoch;
        attemptEpoch = epoch;
    }

    private static void requireInSigned(Set<Integer> covered, int gid, String holder) {
        if (!covered.contains(gid)) {
            throw new ChainVerificationException(holder + " names shard " + Integer.toUnsignedString(gid)
                    + ", which the signed coverage does not include");
        }
    }

    private void requireSignedBaseFor(Link link, int gid, String frameName) {
        if (!link.negotiated(EdgeFrame.WATCH_FLAG_SIGNED_BASE)) {
            throw new ChainVerificationException(frameName + " on a full_chain_verify watch that did not negotiate "
                    + "signed_base: an unauthenticated base state is not accepted");
        }
        requireCovered(link, gid, frameName);
    }

    /** Data is accepted only once this connection's coverage is verified, and only for a shard it covers. */
    private void requireCovered(Link link, int gid, String what) {
        switch (state) {
            case AwaitCreated ignored -> throw new ChainVerificationException(what + " before WATCH_CREATED");
            case AwaitCoverage ignored -> throw new ChainVerificationException(what
                    + " before the signed coverage statement (W8-4d)");
            default -> {
            }
        }
        if (!coveredSet.contains(gid)) {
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
        } else if (known == 0L && p.latestSeq() == 0L && Long.valueOf(0L).equals(floors.get(gid))) {
            // Owed a base with floor 0 (no position it could roll back) and signed, for this connection's nonce, to
            // be at version 0: the shard has never been written, so its base is the empty state at 0 (W5-10a). The
            // statement cannot be replayed, so it needs no signing-epoch floor the way an attestation does.
            floors.remove(gid);
            delivery.offer(WatchEvent.base(gid, 0L, p.serverNowMillis(), List.of(), topologyEpoch), EVENT_OVERHEAD);
            baseLanded();
            checkpoint(link);
        }
        ArrayDeque<ChainAttestation.SignedProgress> pending =
                link.pendingProgress.computeIfAbsent(gid, g -> new ArrayDeque<>());
        if (!pending.isEmpty() && pending.peekLast().latestSeq() == p.latestSeq()) {
            pending.pollLast(); // the later statement for the same position says strictly more
        }
        pending.addLast(p);
        if (pending.size() > PENDING_PROGRESS_CAP) {
            pending.pollFirst(); // fails closed: the oldest claim is the one given up
        }
        settleProgress(link, gid);
    }

    /**
     * Marks {@code gid} fresh up to the newest pending signed progress statement its cursor has reached. Each
     * statement counts on its own, so a cursor that catches up with an older one is fresh from that one even while
     * a newer one is still ahead of it.
     */
    private void settleProgress(Link link, int gid) {
        ArrayDeque<ChainAttestation.SignedProgress> pending = link.pendingProgress.get(gid);
        if (pending == null) {
            return;
        }
        long at = cursor.getOrDefault(gid, 0L);
        ChainAttestation.SignedProgress reached = null;
        while (!pending.isEmpty() && pending.peekFirst().latestSeq() <= at) {
            reached = pending.pollFirst();
        }
        if (reached != null) {
            freshUntil.merge(gid, reached.serverNowMillis() + maxStalenessMs, Math::max);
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
                if (known == 0L && floors.containsKey(gid)) {
                    // Owed a base, and the signed fromVersion 0 proves the shard's state there was empty: that is
                    // its base, so the application replaces what it held for the shard before applying the delta.
                    floors.remove(gid);
                    delivery.offer(WatchEvent.base(gid, 0L, notification.commitTimestampMillis(), List.of(),
                            topologyEpoch), EVENT_OVERHEAD);
                    baseLanded();
                }
                cursor.put(gid, delta.toVersion());
                advanced = true;
                List<ConfigChange> matching = new ArrayList<>();
                long bytes = EVENT_OVERHEAD;
                for (ConfigMutation m : delta.mutations()) {
                    if (!target.matches(m.key())) {
                        continue;
                    }
                    bytes += changeBytes(m.key(), m instanceof ConfigMutation.Put put ? put.valueUnsafe() : null);
                    matching.add(switch (m) {
                        case ConfigMutation.Put put ->
                                ConfigChange.put(put.key(), put.valueUnsafe(), delta.toVersion(), topologyEpoch);
                        case ConfigMutation.Delete del ->
                                ConfigChange.delete(del.key(), delta.toVersion(), topologyEpoch);
                    });
                }
                if (!matching.isEmpty()) {
                    delivery.offer(new WatchEvent(gid, delta.toVersion(), notification.commitTimestampMillis(),
                            matching, WatchEvent.Kind.CHANGES, topologyEpoch), bytes);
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
        if (seq <= live && !floors.containsKey(e.gid())) {
            // An older base on a live position would be a regression. One at exactly the live position tells the
            // application nothing its verified chain did not, and the attestation carries no nonce, so a relay
            // could replay it at will to fill the delivery buffer with copies of the shard. Discarded, not
            // terminal: an honest node's W6-3 catch-up of an idle shard can land exactly at the live position.
            return;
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
                    + ", epoch " + epochFloor + "): a stale or replayed base is never applied (W8-4b)"), true, true);
            return;
        }
        floors.remove(e.gid());
        cursor.put(e.gid(), seq);
        verifier.advance(e.gid(), a.signingEpoch());
        List<ConfigChange> puts = new ArrayList<>();
        long[] bytes = {EVENT_OVERHEAD};
        parsed.snapshot().data().forEach((key, vv) -> {
            if (target.matches(key)) {
                puts.add(ConfigChange.put(key, vv.valueUnsafe(), seq, topologyEpoch));
                bytes[0] += changeBytes(key, vv.valueUnsafe());
            }
        });
        // Emitted even when empty: a base replaces the target's state within the shard, so an empty one is how
        // the application learns that every key it held there is gone (W5-10a).
        delivery.offer(WatchEvent.base(e.gid(), seq, a.commitTimestampMillis(), puts, topologyEpoch), bytes[0]);
        baseLanded();
        checkpoint(link);
        settleProgress(link, e.gid());
    }

    /** A shard's owed base landed: once none is owed, the watch streams and its position is known again. */
    private void baseLanded() {
        if (floors.isEmpty() && state instanceof AwaitBase ab) {
            state = new Streaming(ab.link());
        }
        settleKnownPosition();
    }

    private void settleKnownPosition() {
        if (positionUnknown && !rebootstrapOwed && floors.isEmpty()) {
            positionUnknown = false;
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
        send(() -> {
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
     * Acks the max applied S on the live connection and hands one cursor-plus-epochs checkpoint to delivery, which
     * releases it for publishing and persisting once the application holds every event before it. The snapshot of
     * both is taken here, on the loop, so a write can never pair a cursor with an epoch from a later delta.
     */
    private void checkpoint(Link link) {
        long maxS = 0L;
        for (long s : cursor.values()) {
            maxS = Math.max(maxS, s);
        }
        link.ackToSend.set(maxS);
        if (link.ackScheduled.compareAndSet(false, true)) {
            WatchLink conn = link.conn;
            send(() -> {
                link.ackScheduled.set(false);
                long ack = link.ackToSend.getAndSet(-1L);
                if (ack < 0) {
                    return;
                }
                try {
                    conn.send(new EdgeFrame.CursorAck(ack), WIRE);
                } catch (IOException ignored) {
                    // reconnect re-creates and re-acks
                }
            });
        }
        SignedChainVerifier.EpochCheckpoint epochs = verifier.takeCheckpoint();
        WatchCursor position = persistableCursor();
        WriteMode mode;
        if (positionUnknown) {
            // Neither the cursor (see positionUnknown) nor, so it is never durable ahead of one, the epochs: they
            // are folded into the first write once every shard's position is known.
            mode = WriteMode.HOLD;
        } else if (cursorKey == null) {
            mode = WriteMode.EPOCHS_ONLY;
        } else {
            mode = WriteMode.SAVE;
            persistedShadow = toMap(position);
        }
        delivery.checkpoint(new PersistPoint(position, mode, epochs));
    }

    /**
     * A checkpoint the application has caught up with (called under the delivery lock, so in checkpoint order):
     * publish it, and merge it into the one pending write, so a stalled store holds one write, never a queue.
     */
    private void released(PersistPoint p) {
        publishedCursor = p.cursor();
        synchronized (writeSlotLock) {
            writeSlot = writeSlot == null ? p : (PersistPoint) writeSlot.merge(p);
            if (writeScheduled) {
                return;
            }
            writeScheduled = true;
        }
        persistence.execute(this::writeLatest);
    }

    private void writeLatest() {
        PersistPoint p;
        synchronized (writeSlotLock) {
            p = writeSlot;
            writeSlot = null;
            writeScheduled = false;
        }
        if (p != null) {
            write(p);
        }
    }

    /**
     * Stops every later store write and waits (bounded) for the one in flight. Called once the session has closed and
     * {@link #awaitQuiescent} made durable what the application was handed, so no thread of this watch touches the
     * cursor or epoch store after its session's close returns.
     */
    void sealPersistence() {
        persistGate.seal(limits.handshakeTimeoutMs());
    }

    /** Persistence lane: the cursor first, then the epochs it covers; the result comes back as an event. */
    private void write(PersistPoint p) {
        if (p.mode() == WriteMode.HOLD) {
            unwritten = unwritten.merge(p.epochs());
            return;
        }
        persistGate.run(() -> writeNow(p));
    }

    private void writeNow(PersistPoint p) {
        SignedChainVerifier.EpochCheckpoint pending = unwritten.merge(p.epochs());
        UnavailableException failure = null;
        if (p.mode() == WriteMode.SAVE) {
            try {
                cursorStore.save(cursorKey, p.cursor());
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
     * The cursor to persist and publish. A shard waiting for the base of a forced re-bootstrap sits at 0 in memory
     * while its true position is its floor; it is persisted at the floor, so a restart resumes from there
     * (W8-4a rule 10). A shard at 0 with no floor is at position 0 and is kept: a restart that reads a 0 asks
     * for the base, never resumes it from-now.
     */
    private WatchCursor persistableCursor() {
        if (floors.isEmpty()) {
            return buildCursor();
        }
        Map<Integer, Long> merged = new HashMap<>(cursor);
        floors.forEach((g, floor) -> merged.merge(g, floor, Math::max));
        return sorted(merged);
    }

    /** The wire cursor: components sorted by UNSIGNED gid ascending; empty means from-now. */
    private WatchCursor buildCursor() {
        return cursor.isEmpty() ? WatchCursor.fromNow(topologyEpoch) : sorted(cursor);
    }

    private WatchCursor sorted(Map<Integer, Long> components) {
        List<WatchCursor.Component> list = new ArrayList<>(components.size());
        components.forEach((gid, s) -> list.add(new WatchCursor.Component(gid, s)));
        list.sort(Comparator.comparingLong(c -> Integer.toUnsignedLong(c.gid())));
        return new WatchCursor(topologyEpoch, list);
    }

    static final long EVENT_OVERHEAD = 64;

    /** About what one change holds in memory: its key and value, and a little more. */
    static long changeBytes(String key, byte[] value) {
        return 48L + 2L * key.length() + (value == null ? 0 : value.length);
    }

    /** About what a frame holds in memory while it waits for the loop: its payload bytes, and a little more. */
    private static long weight(EdgeFrame frame) {
        return switch (frame) {
            case EdgeFrame.WatchSnapshotChunk c -> EVENT_OVERHEAD + c.bytes().length;
            case EdgeFrame.Notify n -> {
                long w = EVENT_OVERHEAD;
                for (CommitNotification cn : n.notifications()) {
                    w += 160; // the delta's header, signature and nonce
                    for (ConfigMutation m : cn.delta().mutations()) {
                        w += changeBytes(m.key(), m instanceof ConfigMutation.Put p ? p.valueUnsafe() : null);
                    }
                }
                yield w;
            }
            default -> EVENT_OVERHEAD; // a WATCH_EVENT included: it ends this watch, whatever it holds
        };
    }

    private static void sortUnsigned(int[] gids) {
        for (int i = 0; i < gids.length; i++) {
            gids[i] ^= Integer.MIN_VALUE;
        }
        Arrays.sort(gids);
        for (int i = 0; i < gids.length; i++) {
            gids[i] ^= Integer.MIN_VALUE;
        }
    }

    private static String gidList(int[] gids) {
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < gids.length; i++) {
            sb.append(i == 0 ? "" : ",").append(Integer.toUnsignedString(gids[i]));
        }
        return sb.append('}').toString();
    }

    private static Map<Integer, Long> toMap(WatchCursor c) {
        Map<Integer, Long> m = new HashMap<>();
        for (WatchCursor.Component x : c.components()) {
            m.put(x.gid(), x.s());
        }
        return Map.copyOf(m);
    }
}
