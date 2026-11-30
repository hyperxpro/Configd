package io.configd.client.edge;

import io.configd.client.ChainVerificationException;
import io.configd.client.ConfigdException;
import io.configd.client.CursorStore;
import io.configd.client.GapUnrecoverableException;
import io.configd.client.ProtocolViolationException;
import io.configd.client.edge.session.EdgeConnection;
import io.configd.client.edge.session.PersistenceGate;
import io.configd.client.edge.session.SignedChainVerifier;
import io.configd.client.edge.session.SnapshotReassembler;
import io.configd.distribution.CommitNotification;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.EdgeSnapshotCodec;
import io.configd.distribution.wire.WatchCursor;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigMutation;
import io.configd.store.ConfigSnapshot;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One full-store or prefix subscription over one {@link EdgeConnection}. It maintains a verified
 * {@link LocalConfigView} by applying the hydration snapshot and the signed delta chain (via
 * {@link SignedChainVerifier} / {@link SnapshotReassembler}), drives {@code CURSOR_ACK} flow-control, and
 * exposes the change stream two ways:
 *
 * <ul>
 *   <li><b>Reactive</b> — a single-subscriber {@link Flow.Publisher Flow.Publisher&lt;ConfigChange&gt;} whose
 *       {@code request(n)} demand gates the {@code CURSOR_ACK} cadence: a subscriber that stops requesting stops
 *       the client acking, so the server demotes it. No subscriber ⇒ the client drains and acks
 *       promptly (a good transport citizen) and the {@link #view()} stays current.</li>
 *   <li><b>Blocking</b> — {@link #view()} for point reads and {@link #awaitHydrated(Duration)} for the
 *       reference / conformance driver.</li>
 * </ul>
 *
 * <p><b>The stream converges to the view.</b> A subscriber that subscribes before the subscription hydrates
 * reproduces {@link #view()} by applying the stream in order. One that subscribes later receives only the changes
 * applied after it subscribed, and holds the view from the next base on. Whenever the subscription loads a snapshot (the initial hydration, a catch-up after
 * a demotion, a re-bootstrap after a gap or a broken snapshot, a reconnect the server answers with a snapshot, the
 * first hydration after a process restart), the stream carries it as one contiguous <i>base</i>, every change at
 * the snapshot's sequence {@code s}:
 * <ol>
 *   <li>a {@code DELETE} for every key the view held before the snapshot and the snapshot does not hold;</li>
 *   <li>a {@code PUT} for every key the snapshot holds, changed or not;</li>
 *   <li>one {@link ConfigChange.Kind#BASE BASE} change, delivered even when the snapshot is empty.</li>
 * </ol>
 * An application whose state lives no longer than this subscription can ignore {@code BASE}: the {@code DELETE}s
 * remove exactly what disappeared, and a handler that acts on a deletion (revoking a credential, dropping an ACL
 * entry) sees each one. The view cannot name keys it never held, and a restarted process starts with an empty view,
 * so an application whose state outlives the subscription relies on {@code BASE} instead. A base replaces the whole
 * subscription: the subscribe plane has one position and no shards, unlike a watch, whose bases are per shard (RFC 06
 * F6-6b, RFC 02 W5-10a). A prefix subscription stores and streams only the keys under its prefixes, whatever the
 * server sends.
 *
 * <p><b>Positions, and the rule for state that outlives the process.</b> Every change carries its position
 * {@code (topologyEpoch, version)}, compared lexicographically, epoch first ({@link ConfigChange}): a reshard (a new
 * topology epoch) restarts versions, so a position of a newer epoch is later whatever its version. A {@code BASE} at
 * {@code (e, s)} replaces every key the application holds from an older epoch, or from epoch {@code e} at a version
 * below {@code s}: the base has just PUT each key that exists at {@code (e, s)}, so every other key is gone. An
 * application whose state outlives the process therefore persists each key with the position of its latest change,
 * and the position of the last change it applied; it ignores a {@code PUT}, {@code DELETE} or {@code BASE} below that
 * position. A restarted subscription re-hydrates from a snapshot, and its persisted cursor, the only floor it has
 * after a restart, is not saved together with the application's state, so a serving node that lags behind the
 * application can serve it an older snapshot; ignoring that older base and its changes keeps the application from
 * moving back. Within one process the subscription itself never streams a snapshot below what its view holds within
 * one epoch.
 *
 * <p><b>Resume and the persisted cursor.</b> The view lives only in memory, so a subscription whose view this process
 * has not yet hydrated sends its {@code SUBSCRIBE} at cursor 0, whatever cursor was persisted. A server that holds
 * data answers a cursor-0 {@code SUBSCRIBE} with a snapshot, which the stream receives as a base. Once the view is
 * hydrated, a reconnect resumes at the cursor (and from 0 after a gap). The persisted cursor is the floor across
 * restarts: the subscription never hydrates from a snapshot below it, and it refuses a {@code TAIL} answer to a
 * cursor-0 {@code SUBSCRIBE} while the floor is above 0, since that server holds nothing at or above the floor. In
 * both cases it reconnects and asks again, and {@link #awaitHydrated} keeps waiting. {@link #awaitHydrated} returns
 * once the view holds a complete state: a snapshot is applied, a hydrated view resumed {@code TAIL}, or a
 * {@code TAIL} from 0 has reached the frontier its {@code SUBSCRIBE_OK} reported (RFC 06 F10-1f).
 *
 * <p><b>Topology epoch.</b> The cursor belongs to a topology epoch, persisted with it and named in every
 * {@code SUBSCRIBE} ({@link WatchCursor#INITIAL_TOPOLOGY_EPOCH} until the subscription learns another). A server at
 * another epoch refuses a positioned {@code SUBSCRIBE} with {@code STALE_TOPOLOGY}, after which the subscription
 * re-subscribes from 0; the server answers that with a snapshot naming its epoch, and the subscription adopts the
 * epoch and drops the floor, whose positions belong to the old one (RFC 06 F5-3). The stream carries the new epoch
 * from that snapshot's base on.
 *
 * <p><b>Delivery bound.</b> What the subscription holds for a subscriber that has not taken it yet is bounded in
 * changes (4096) and in bytes (the smaller of
 * {@link io.configd.client.HostileServerLimits#maxSnapshotTotalBytes()} and 64 MiB). Past either bound the reader
 * parks, the client stops acknowledging, and the server's slow-consumer ladder acts; nothing is dropped. A base is
 * buffered whole, so a large snapshot can exceed the byte bound by itself; the reader parks after it. A subscriber that
 * cancels (or whose {@code onNext} throws) takes nothing again: what is held for it is dropped, and from then on the
 * subscription behaves as one with no subscriber, so the view stays current.
 *
 * <p>Fail-closed on a crypto-verification failure ({@link ChainVerificationException}, tears the connection
 * down); re-bootstrap on a chain gap or a truncated snapshot ({@link GapUnrecoverableException} — the client
 * reconnects and re-{@code SUBSCRIBE}s from scratch). Reconnect/resume are driven by {@link ConfigdEdgeClient}
 * through {@link #onConnected(EdgeConnection)}.
 *
 * <p><b>Server-side filtered ({@code 0x03}) sessions.</b> When the {@code SUBSCRIBE_OK} confirms
 * filtering, the delivered chain is intentionally non-contiguous (the server drops whole out-of-prefix signed
 * deltas), so gap detection relaxes to <b>forward-only</b>: a delta whose {@code fromVersion} jumps <i>ahead</i>
 * of the applied version is the expected shape and is applied, and the cursor tracks a dense covered-S advanced
 * by the {@code HEARTBEAT}; only a position that <i>regresses below</i> the applied version is a genuine gap.
 * Every filtered behaviour is gated on the confirm bit, so a classic ({@code 0x01}/{@code 0x02}) session — or a
 * {@code 0x03} edge whose server is not filtering — keeps the strict-contiguity path byte-for-byte.
 */
public final class Subscription implements InboundFrameHandler, Flow.Publisher<ConfigChange>, AutoCloseable {

    private static final int DEFAULT_DELIVERY_BUFFER = 4096;
    /** The most bytes of changes held for the subscriber before the reader parks (the full_chain_verify bound). */
    private static final long DELIVERY_BYTES_CEILING = 64L << 20;
    /** About what one buffered change holds beyond its key and value. */
    private static final long CHANGE_OVERHEAD = 48L;

    private final SubscribeOptions options;
    private final boolean fullStore;
    private final List<String> prefixes;
    private final byte wireVersion;
    private final SignedChainVerifier verifier;
    private final SnapshotReassembler reassembler;
    private final LocalConfigView view;
    private final CursorStore cursorStore;
    private final String cursorKey;

    private volatile EdgeConnection connection;
    private volatile long cursor;               // highest applied notification seq S (resume position, and floor)
    private volatile long topologyEpoch;        // the topology epoch cursor positions belong to
    private volatile boolean viewHydrated;      // the view holds a state this process applied (a base, or TAIL from 0)
    private long hydrateTarget = -1;            // reader thread: the frontier a TAIL from 0 must reach to hydrate
    private volatile long latestServerSeq;      // server frontier, from SUBSCRIBE_OK/HEARTBEAT (staleness)
    private volatile boolean forceRebootstrap;  // re-SUBSCRIBE at 0 after a gap / truncated snapshot
    private volatile boolean snapshotExpected;  // a snapshot flow is coming (SNAPSHOT_FIRST or DEMOTED_TO_CATCHUP)
    private volatile boolean filtered;          // 0x03 server-side-filtered session: forward-only gap

    private final CompletableFuture<Long> hydrated = new CompletableFuture<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    /** Sealed on close: no cursor or epoch write starts after {@link #close()} returns. */
    private final PersistenceGate persistGate = new PersistenceGate();
    private final long closeBoundMs;

    private final AtomicReference<Flow.Subscriber<? super ConfigChange>> subscriber = new AtomicReference<>();
    private final Object deliverLock = new Object();
    private final ArrayDeque<Buffered> deliveryBuffer = new ArrayDeque<>();
    private final int deliveryBufferCap = DEFAULT_DELIVERY_BUFFER;
    private final long deliveryBytesCap;
    private long bufferedBytes;  // guarded by deliverLock: the bytes of the changes in deliveryBuffer
    private long demand;         // guarded by deliverLock
    private long deliveredSeq;   // highest notification seq fully delivered to the subscriber (guarded)
    private boolean cancelled;   // guarded by deliverLock
    private boolean draining;    // guarded by deliverLock: a drain is running further up this thread's stack

    private record Buffered(ConfigChange change, long ackSeq) {
        // ackSeq >= 0 iff this is the last change of its notification (delivering it advances deliveredSeq).
    }

    private Subscription(SubscribeOptions options, boolean fullStore, List<String> prefixes,
                         SignedChainVerifier verifier, SnapshotReassembler reassembler,
                         LocalConfigView view, CursorStore cursorStore) {
        this.options = options;
        this.fullStore = fullStore;
        this.prefixes = List.copyOf(prefixes);
        this.wireVersion = (options.acceptFiltered() && !fullStore)
                ? EdgeFrameCodec.EDGE_WIRE_VERSION_V3 : EdgeFrameCodec.EDGE_WIRE_VERSION;
        this.verifier = verifier;
        this.reassembler = reassembler;
        this.view = view;
        this.cursorStore = cursorStore;
        this.cursorKey = "sub:" + (fullStore ? "full" : String.join(",", this.prefixes));
        Optional<WatchCursor> saved = cursorStore.load(cursorKey);
        this.cursor = saved.map(Subscription::scalarOf).orElse(0L);
        this.topologyEpoch = saved.map(WatchCursor::topologyEpoch).orElse(WatchCursor.INITIAL_TOPOLOGY_EPOCH);
        this.demand = Long.MAX_VALUE; // unbounded until a reactive subscriber takes control
        this.deliveryBytesCap = Math.min(reassembler.maxTotalBytes(), DELIVERY_BYTES_CEILING);
        this.closeBoundMs = reassembler.limits().handshakeTimeoutMs();
    }

    static Subscription create(SubscribeOptions options, boolean fullStore, List<String> prefixes,
                               SignedChainVerifier verifier, SnapshotReassembler reassembler,
                               LocalConfigView view, CursorStore cursorStore) {
        return new Subscription(options, fullStore, prefixes, verifier, reassembler, view, cursorStore);
    }

    public LocalConfigView view() {
        return view;
    }

    /** Blocks until the view holds a complete state (see "Resume and the persisted cursor" above). */
    public long awaitHydrated(Duration timeout) throws InterruptedException, TimeoutException {
        try {
            return hydrated.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof ConfigdException ce) {
                throw ce;
            }
            throw new IllegalStateException("hydration failed", cause);
        }
    }

    /** The highest applied notification seq; before this process hydrates the view, the persisted floor. */
    public long cursor() {
        return cursor;
    }

    /** The topology epoch the cursor belongs to (RFC 06 F5-3). */
    public long topologyEpoch() {
        return topologyEpoch;
    }

    /** The server's latest known seq (frontier), for a staleness estimate. */
    public long serverFrontier() {
        return latestServerSeq;
    }

    /**
     * Ends the subscription and its connection. Once it returns, no thread of the subscription writes its cursor or
     * epoch store again: a write in flight is waited for (bounded by the handshake timeout), and is atomic, so it
     * leaves a complete record or none.
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        EdgeConnection c = connection;
        if (c != null) {
            c.close();
        }
        closePersistence();
        synchronized (deliverLock) {
            Flow.Subscriber<? super ConfigChange> s = subscriber.get();
            if (s != null && !cancelled) {
                cancelled = true;
            }
        }
    }

    @Override
    public void subscribe(Flow.Subscriber<? super ConfigChange> sub) {
        java.util.Objects.requireNonNull(sub, "subscriber");
        if (!subscriber.compareAndSet(null, sub)) {
            sub.onSubscribe(new NoopSubscription());
            sub.onError(new IllegalStateException("a Subscription supports a single reactive subscriber"));
            return;
        }
        synchronized (deliverLock) {
            demand = 0; // the subscriber now controls demand via request(n)
        }
        sub.onSubscribe(new ReactiveSubscription());
    }

    private final class ReactiveSubscription implements Flow.Subscription {
        @Override
        public void request(long n) {
            if (n <= 0) {
                failSubscriber(new IllegalArgumentException("request(n) requires n > 0 (Reactive Streams §3.9)"));
                return;
            }
            synchronized (deliverLock) {
                demand = demand + n < 0 ? Long.MAX_VALUE : demand + n;
            }
            long acked = drainToSubscriber();
            EdgeConnection c = connection;
            if (c != null && acked >= 0) {
                sendCursorAck(acked);
                c.wakeReader(); // freed buffer space / new demand — resume reads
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

    /** (Re)sends the {@code SUBSCRIBE} on a freshly authenticated connection, at the persisted resume cursor. */
    public void onConnected(EdgeConnection conn) {
        this.connection = conn;
        conn.pinVersion(wireVersion);
        reassembler.reset();
        long resume = (forceRebootstrap || !viewHydrated) ? 0L : cursor;
        forceRebootstrap = false;
        EdgeFrame.Subscribe subscribe = new EdgeFrame.Subscribe(
                fullStore, prefixes, topologyEpoch, resume, -1L,
                options.edgeId(), options.acceptFiltered() && !fullStore);
        try {
            conn.send(subscribe, wireVersion);
            conn.armIdleDeadline(); // now streaming — a HEARTBEAT-silence gap is a liveness failure
        } catch (IOException io) {
            conn.fail(new io.configd.client.UnavailableException("failed to send SUBSCRIBE: " + io.getMessage(), io));
        }
    }

    /** Called by the client when it has permanently given up (no more reconnects): terminate the stream. */
    public void onClientGaveUp(ConfigdException error) {
        if (!hydrated.isDone()) {
            hydrated.completeExceptionally(error);
        }
        failSubscriber(error);
    }

    @Override
    public void onFrame(EdgeFrame frame) {
        try {
            switch (frame) {
                case EdgeFrame.SubscribeOk ok -> handleSubscribeOk(ok);
                case EdgeFrame.Notify notify -> handleNotify(notify);
                case EdgeFrame.SnapshotBegin begin -> reassembler.begin(begin);
                case EdgeFrame.SnapshotChunk chunk -> reassembler.chunk(chunk);
                case EdgeFrame.SnapshotEnd end -> handleSnapshotEnd(end);
                default -> {
                }
            }
        } catch (ConfigdException fatal) {
            failConnection(fatal);
        }
    }

    @Override
    public void onHeartbeat(EdgeFrame.Heartbeat heartbeat) {
        this.latestServerSeq = heartbeat.latestSeq();
        // On filtered (0x03) session, latestSeq is the drained-through covered-S (everything matching prefixes
        // has been delivered or filtered out, not the raw buffer tip). Advance the dense cursor monotonically
        // so reconnect resumes near head and the ack watermark climbs past filtered-out skips.
        if (filtered && viewHydrated && heartbeat.latestSeq() > cursor) {
            cursor = heartbeat.latestSeq();
            persistCursor();
            sendCursorAck(drainToSubscriber());
            completeHydrationIfCaughtUp();
        }
    }

    @Override
    public void onCatchUp() {
        this.snapshotExpected = true;
    }

    @Override
    public void onTerminal(ConfigdException terminal) {
        // Gap or topology change: force re-bootstrap from cursor 0 on next reconnect.
        if (terminal instanceof GapUnrecoverableException
                || terminal instanceof io.configd.client.StaleTopologyException) {
            forceRebootstrap = true;
        }
        reassembler.reset();
    }

    @Override
    public boolean wantsMoreFrames() {
        synchronized (deliverLock) {
            return deliveryBuffer.size() < deliveryBufferCap && bufferedBytes < deliveryBytesCap;
        }
    }

    private void handleSubscribeOk(EdgeFrame.SubscribeOk ok) {
        this.latestServerSeq = ok.latestSeq();
        // Server's confirm selects filtered-stream mode: dense covered-S cursor and forward-only gap detection.
        // Gate filtered behaviour on this bit so classic sessions keep strict-contiguity byte-for-byte.
        this.filtered = ok.filtered();
        if (ok.mode() == EdgeFrame.Mode.TAIL) {
            if (!viewHydrated) {
                // The SUBSCRIBE asked from 0, so TAIL replays from genesis into the empty view. A server that holds
                // data answers 0 with a snapshot, so TAIL while the floor is above 0 means it holds nothing we had.
                if (cursor > 0) {
                    refuseLagging(new GapUnrecoverableException("the server answered TAIL from 0 (frontier "
                            + ok.latestSeq() + ") below this subscription's floor " + cursor
                            + "; an empty view needs a snapshot at or above it"));
                    return;
                }
                viewHydrated = true;
            }
            hydrateTarget = ok.latestSeq();
            completeHydrationIfCaughtUp();
        } else {
            snapshotExpected = true;
        }
    }

    private void handleSnapshotEnd(EdgeFrame.SnapshotEnd end) {
        byte[] body = reassembler.endBody(end);
        EdgeSnapshotCodec.Parsed parsed;
        try {
            parsed = EdgeSnapshotCodec.deserializeWithTrailer(body);
        } catch (RuntimeException decodeFailure) {
            throw new GapUnrecoverableException("snapshot body failed to decode — discarding, will re-bootstrap: "
                    + decodeFailure.getMessage());
        }
        ConfigSnapshot snapshot = parsed.snapshot();
        long servedEpoch = parsed.topologyEpoch();
        if (servedEpoch != 0L && servedEpoch != topologyEpoch) {
            topologyEpoch = servedEpoch;
            cursor = 0L; // the floor is a position of the old epoch
        }
        if (snapshot.version() < cursor) {
            if (!viewHydrated) {
                // Nothing to keep here (a lagging replica): ask again, possibly of another endpoint.
                forceRebootstrap = true;
                refuseLagging(new GapUnrecoverableException("snapshot at " + snapshot.version()
                        + " is below this subscription's floor " + cursor + "; re-subscribing"));
                return;
            }
            // The view holds a complete state at the floor; this server's tail links to it once it passes it, and
            // the deltas up to it are redeliveries.
            sendCursorAck(cursor);
            return;
        }
        ConfigSnapshot previous = view.snapshot();
        view.loadSnapshot(snapshot);
        viewHydrated = true;
        cursor = snapshot.version();
        bufferBase(previous, view.snapshot());
        snapshotExpected = false;
        persistCursor();
        if (!hydrated.isDone()) {
            hydrated.complete(cursor);
        }
        drainToSubscriber();
        sendCursorAck(cursor);
    }

    /**
     * Hands {@code base} to the subscriber as a replacement of {@code previous}. The deletes make a subscriber that
     * only applies PUT and DELETE converge; the closing BASE covers state the previous view never held (a restart).
     * The snapshot is acknowledged when it is applied, not when its base is delivered, so none of these changes
     * carries an ack position.
     */
    private void bufferBase(ConfigSnapshot previous, ConfigSnapshot base) {
        long s = base.version();
        long epoch = topologyEpoch;
        synchronized (deliverLock) {
            deliveredSeq = Math.max(deliveredSeq, s);
            if (subscriber.get() == null || cancelled) {
                return;
            }
            // Deletes first: a value that is gone (a revoked credential) stops being live as early as possible.
            previous.data().forEach((key, vv) -> {
                if (!base.containsKey(key)) {
                    buffer(new Buffered(ConfigChange.delete(key, s, epoch), -1L));
                }
            });
            base.data().forEach((key, vv) ->
                    buffer(new Buffered(ConfigChange.put(key, vv.valueUnsafe(), s, epoch), -1L)));
            buffer(new Buffered(ConfigChange.base(s, epoch), -1L));
        }
    }

    private void handleNotify(EdgeFrame.Notify notify) {
        if (!viewHydrated) {
            // Only after a snapshot was refused for being below the floor: these deltas have no base here.
            forceRebootstrap = true;
            throw new GapUnrecoverableException("a NOTIFY arrived before the view had a base; re-bootstrapping");
        }
        for (CommitNotification notification : notify.notifications()) {
            ConfigDelta delta = notification.delta();
            long currentVersion = view.currentVersion();
            if (delta.toVersion() <= currentVersion) {
                continue; // a redelivery (RFC 02 W6-1): dropped before verification, never a verification failure
            }
            verifier.verify(delta);
            // Classic (0x01/0x02): gap if fromVersion != applied. Filtered (0x03): forward jump is OK
            // (out-of-prefix deltas dropped), only regression below applied is a gap. Forward-applied deltas
            // apply cleanly via applyDelta stamps to toVersion regardless of fromVersion.
            boolean gap = filtered
                    ? delta.fromVersion() < currentVersion
                    : delta.fromVersion() != currentVersion;
            if (gap) {
                forceRebootstrap = true;
                throw new GapUnrecoverableException("chain gap: delta.fromVersion " + delta.fromVersion()
                        + (filtered ? " < applied version " : " != applied version ") + currentVersion
                        + " — re-bootstrapping");
            }
            view.applyDelta(delta, notification.commitTimestampMillis());
            persistGate.run(() -> verifier.recordApplied(delta));
            cursor = notification.seq();
            bufferChanges(delta, notification.seq());
        }
        long acked = drainToSubscriber();
        persistCursor();
        sendCursorAck(acked);
        completeHydrationIfCaughtUp();
    }

    private void completeHydrationIfCaughtUp() {
        if (viewHydrated && !hydrated.isDone() && cursor >= hydrateTarget) {
            hydrated.complete(cursor);
        }
    }

    private void bufferChanges(ConfigDelta delta, long notifSeq) {
        long epoch = topologyEpoch;
        synchronized (deliverLock) {
            if (cancelled) {
                // No subscriber takes changes any more: nothing is held for it, and the view and the ack go on as
                // with no subscriber, rather than park the reader behind a full buffer.
                deliveredSeq = Math.max(deliveredSeq, notifSeq);
                return;
            }
            for (ConfigMutation m : delta.mutations()) {
                if (!view.covers(m.key())) {
                    continue;
                }
                ConfigChange change = switch (m) {
                    case ConfigMutation.Put put ->
                            ConfigChange.put(put.key(), put.valueUnsafe(), delta.toVersion(), epoch);
                    case ConfigMutation.Delete del -> ConfigChange.delete(del.key(), delta.toVersion(), epoch);
                };
                buffer(new Buffered(change, -1L));
            }
            ackThrough(notifSeq);
        }
    }

    /** Guarded by deliverLock: no subscriber takes what is buffered, so it is dropped and counts as delivered. */
    private void dropBuffered() {
        deliveryBuffer.clear();
        bufferedBytes = 0;
        deliveredSeq = Math.max(deliveredSeq, cursor);
    }

    /** Guarded by deliverLock: appends {@code b} to the delivery buffer and counts its bytes. */
    private void buffer(Buffered b) {
        deliveryBuffer.addLast(b);
        bufferedBytes += bytesOf(b.change());
    }

    private static long bytesOf(ConfigChange c) {
        return CHANGE_OVERHEAD + 2L * c.key().length() + c.valueLength();
    }

    /**
     * Marks {@code notifSeq} delivered once everything buffered so far is: the last buffered change carries it, or,
     * with nothing buffered (no covered key in the notification), it is delivered already. Guarded by deliverLock.
     */
    private void ackThrough(long notifSeq) {
        Buffered last = deliveryBuffer.peekLast();
        if (last == null) {
            deliveredSeq = Math.max(deliveredSeq, notifSeq);
        } else {
            deliveryBuffer.pollLast();
            deliveryBuffer.addLast(new Buffered(last.change(), Math.max(last.ackSeq(), notifSeq)));
        }
    }

    /**
     * Hands buffered changes to the subscriber while it has demand and returns the delivered position, or {@code -1}
     * when called from inside {@code onNext} (a {@code request} the subscriber makes there): the drain already
     * running picks up the new demand, so the recursion stays one level deep (Reactive Streams 3.3) and that drain's
     * caller acknowledges.
     */
    private long drainToSubscriber() {
        Flow.Subscriber<? super ConfigChange> sub = subscriber.get();
        synchronized (deliverLock) {
            if (sub == null || cancelled) {
                dropBuffered();
                return cursor;
            }
            if (draining) {
                return -1L;
            }
            draining = true;
            try {
                while (!cancelled && demand > 0 && !deliveryBuffer.isEmpty()) {
                    Buffered b = deliveryBuffer.pollFirst();
                    bufferedBytes -= bytesOf(b.change());
                    demand--;
                    try {
                        sub.onNext(b.change());
                    } catch (RuntimeException ex) {
                        cancelled = true;
                        dropBuffered();
                        break;
                    }
                    if (b.ackSeq() >= 0) {
                        deliveredSeq = Math.max(deliveredSeq, b.ackSeq());
                    }
                }
            } finally {
                draining = false;
            }
            return deliveredSeq;
        }
    }

    private void sendCursorAck(long seq) {
        EdgeConnection c = connection;
        if (c == null || seq < 0) {
            return;
        }
        try {
            c.send(new EdgeFrame.CursorAck(seq), wireVersion);
        } catch (IOException io) {
        }
    }

    private void persistCursor() {
        persistGate.run(() -> cursorStore.save(cursorKey, WatchCursor.of(topologyEpoch, 0, cursor)));
    }

    /** No cursor or epoch write starts after this returns; one in flight is waited for (bounded). */
    void closePersistence() {
        persistGate.seal(closeBoundMs);
    }

    private void failConnection(ConfigdException error) {
        EdgeConnection c = connection;
        if (c != null) {
            c.fail(error);
        }
    }

    /** The serving node is behind the floor: the session retries until a node has caught up, never giving up. */
    private void refuseLagging(ConfigdException refusal) {
        EdgeConnection c = connection;
        if (c != null) {
            c.failLagging(refusal);
        }
    }

    private void failSubscriber(Throwable error) {
        Flow.Subscriber<? super ConfigChange> sub = subscriber.get();
        synchronized (deliverLock) {
            if (sub != null && !cancelled) {
                cancelled = true;
                sub.onError(error);
            }
        }
    }

    private static long scalarOf(WatchCursor cursor) {
        return cursor.components().isEmpty() ? 0L : cursor.components().get(0).s();
    }

    public Optional<byte[]> get(String key) {
        return view.get(key);
    }
}
