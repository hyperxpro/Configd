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
 * is dropped before any check. The cursor is persisted before the epoch high-water.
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

    private final ConcurrentHashMap<Integer, Long> cursor = new ConcurrentHashMap<>();
    private final Map<Integer, SnapshotReassembler> catchUp = new ConcurrentHashMap<>();

    private final java.util.concurrent.CompletableFuture<Void> created = new java.util.concurrent.CompletableFuture<>();
    private final java.util.concurrent.CompletableFuture<Void> watchTerminal = new java.util.concurrent.CompletableFuture<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);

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
        closed.set(true);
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
        this.connection = conn;
        conn.pinVersion(WIRE);
        catchUp.clear();
        this.watchId = watchIdMinter.getAsLong();
        onWatchIdAssigned.accept(watchId); // register for demux BEFORE sending, so the reply routes race-free
        int flags = target.flagBits();
        if (fullChain) {
            // Always: any catch-up (initial, gap or demotion) must be attested, and every delta gid-bound.
            flags |= EdgeFrame.WATCH_FLAG_SIGNED_BASE | EdgeFrame.WATCH_FLAG_SHARD_BOUND;
        }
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
        } catch (ConfigdException fatal) {
            onWatchTerminal.accept(fatal);
        }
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
        // The expected acknowledgement of our own WATCH_CANCEL (SERVER_SHUTDOWN on WATCH_CANCELED); the watch
        // is done. We already closed the session on cancel(); nothing more to do.
        closed.set(true);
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
            }
        }
    }

    /**
     * W8-4b: a catch-up snapshot on a full_chain_verify watch is accepted only with a base attestation whose
     * signature verifies and whose (gid, topologyEpoch, snapshotSeq) are exactly this substream's. A base older than
     * the cursor is discarded (never regress). The snapshot is whole-shard (match-all); the target filters locally.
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
        if (seq < cursor.get(e.gid())) {
            return; // an older (genuine) base: never regress
        }
        // The cursor alone cannot catch a stale base: a re-bootstrap (forced by an unsigned GAP_UNRECOVERABLE, an
        // unreadable cursor, or a fresh watch) starts it at 0. The epoch high-water survives all of those, so a base
        // must attest a floor at or above it. Not terminal - a lagging serving node sends such a base honestly - but
        // never applied: re-bootstrap on a new connection.
        long floor = verifier.baseFloor(e.gid());
        if (a.signingEpoch() < floor) {
            forceRebootstrap = true;
            throw new UnavailableException("base for " + where + " attests signing epoch " + a.signingEpoch()
                    + ", below the " + floor + " this client already holds for the shard: a stale or replayed base"
                    + " is never applied (W8-4b)");
        }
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
