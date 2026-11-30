package io.configd.distribution.fanout;

import io.configd.distribution.CommitNotification;
import io.configd.distribution.wire.ChainAttestation;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.ErrorCode;
import io.configd.store.ConfigMutation;
import io.configd.store.ConfigDelta;

import java.security.GeneralSecurityException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * One shard's watch multiplex/filter veneer: a {@link TransportSink} <b>decorator</b> placed
 * between one per-shard {@link FanOutSessionCore} and the connection's real transport sink. Its
 * core drains that <b>one shard's</b> signed chain forward (one cursor, one ack); this decorator
 * <b>translates</b> the core's structured output into <b>per-watch</b> {@code WATCH_*} frames, each
 * <b>filtered by the watch's target</b> and <b>tagged with this sink's shard {@code gid}</b>.
 *
 * <p>At {@code N = 1} there is one sink (gid 0) over one core - byte-identical to the single-shard
 * drain. At {@code N > 1} the connection owns one sink per shard; the two cross-shard
 * frames - {@code WATCH_CREATED} (a vector of N {@link EdgeFrame.ShardMode}s) and
 * {@code WATCH_PROGRESS} (an N-component cursor vector) - cannot be built from one shard's state, so
 * this sink <b>forwards</b> its {@code SUBSCRIBE_OK} and its idle {@code HEARTBEAT} to the
 * driver-side {@link Coordinator}, which coalesces across the shards.
 *
 * <h2>Two modes (one decorator, always installed)</h2>
 * <ul>
 *   <li><b>Legacy passthrough</b> ({@code watchConnection == false}, the default): every
 *       {@code offer}/{@code close} delegates verbatim. A legacy {@code SUBSCRIBE}-first
 *       connection never flips the flag, so its {@code SUBSCRIBE_OK}/{@code NOTIFY}/
 *       {@code HEARTBEAT}/{@code SNAPSHOT_*}/{@code ERROR_CLOSE} pass through unchanged -
 *       the {@code 0x01} byte-identity guarantee.</li>
 *   <li><b>Watch translation</b> ({@code watchConnection == true}): the core's structured
 *       frames are mapped per the translation table below.</li>
 * </ul>
 *
 * <h2>Translation table</h2>
 * <pre>
 *   SUBSCRIBE_OK(latestSeq, mode)      -&gt; Coordinator.onShardCreated(gid, latestSeq, mode)
 *                                         (collected for the ONE coalesced WATCH_CREATED the driver
 *                                         emits after seeding every shard - a per-shard sink cannot
 *                                         build the N-ShardMode vector)
 *   NOTIFY([CommitNotification])       -&gt; per live watch, per notification: filter target; if any
 *                                         change matches, WATCH_EVENT(watchId, gid, seq, commitTs, changes)
 *                                         (one event per shard-commit; never split/coalesce). A
 *                                         NOTIFY that matched no watch is accepted with nothing sent,
 *                                         and the core does not count it as in flight or delivered
 *                                         EXCEPT a full_chain_verify watch (W5-2 / W8-4a): the signed chain is
 *                                         forwarded as NOTIFY, each delta's leader signature verified and then
 *                                         re-signed over its gid (ServingNodeSigner). Never an unsigned
 *                                         WATCH_EVENT, never an unbound delta.
 *   HEARTBEAT(latestSeq, serverNow)    -&gt; Coordinator.onIdleProgress(serverNow), which starts nothing:
 *                                         the driver sends each watch ONE coalesced N-component
 *                                         WATCH_PROGRESS when it has been told nothing about one of
 *                                         its shards for heartbeatMs (this sink reports every event
 *                                         and base END it sends, Coordinator.onWatchTold), a bounded
 *                                         number per sweep; each component is that shard's drained
 *                                         cursor, clamped so it never advertises past what was
 *                                         actually drained)
 *   SNAPSHOT_{BEGIN,CHUNK,END}         -&gt; WATCH_SNAPSHOT_{BEGIN,CHUNK,END}(snapshotOwner, gid, ...)
 *                                         (this shard's catch-up maps to the FIXED drain-owning
 *                                         watch - captured once, not per-frame; the snapshot
 *                                         BYTES are pre-filtered to that watch's target by
 *                                         FilteringReplaySource; every other watch owed a base gets
 *                                         its own from flushBases, tagged with its id); accepted and
 *                                         not sent once the owner is canceled (W5-8) or when it does
 *                                         not cover this shard (W2-8), so the core still cuts over
 *                                         and every live watch on the shard gets its own base; such
 *                                         a cutover is no data the client could ack, so it does not
 *                                         count toward the core's ack lag)
 *   ERROR_CLOSE(DEMOTED_TO_CATCHUP)    -&gt; passthrough (the connection-level demotion notice the
 *                                         core offers; a driver MUST tolerate it)
 *   close(code, msg)                   -&gt; per live watch: WATCH_CANCELED(watchId, code, -, msg)
 *                                         (surfaces a connection-level terminal, incl.
 *                                         GAP_UNRECOVERABLE, as a per-watch terminal),
 *                                         then delegate.close
 * </pre>
 * The per-watch frames that originate in the <b>router</b> - {@code WATCH_CREATED}, every
 * {@code WATCH_CANCELED} reject, cancel ack and revocation, and the coalesced {@code WATCH_PROGRESS} -
 * are NOT produced here; the driver emits them itself, its control frames ahead of every data frame
 * (this sink's delegate is the driver's data lane). So are a full_chain_verify watch's signed
 * statements that span shards or are not driven by a core's output: the W8-4d coverage statement
 * (right after {@code WATCH_CREATED}) and the W8-4c signed progress.
 *
 * <h2>Shared-drain boundary</h2>
 * All watches on a connection share the per-shard core drains, <b>one</b> cursor per shard, and
 * <b>one</b> connection-level backpressure fate. The drains start at the <b>first</b> watch's resume
 * cursor (demuxed per shard); a watch that needs to resume from an independent position MUST use a
 * separate connection. A base is not a resume, so a watch that joins asking for the existing state, and every
 * sibling of the owner when the shard re-snapshots, is owed one: {@link #flushBases} sends each its own, and the
 * driver does not drain the shard while one is on its way. Backpressure is per-connection ({@code CURSOR_ACK}
 * is a connection-level scalar broadcast to every shard core), so a single slow/greedy shard substream can
 * demote every sibling - the head-of-line blocking inherent to one shared mTLS transport. Per-watch/per-shard
 * flow-control and fairness do not exist yet.
 *
 * <h2>Threading</h2>
 * {@code watchConnection} is set by the reader thread (the first {@code WATCH_CREATE} decides
 * the connection type) and read by the session thread in {@link #offer}; it is therefore
 * {@code volatile}. Everything else (the registry, the {@link Coordinator} callbacks, all
 * translation) is session-thread-confined - a shard's core only calls {@code offer}/{@code close}
 * during the driver's single-threaded sequential sweep on the session-loop thread.
 */
final class WatchMultiplexSink implements TransportSink {

    /**
     * The cross-shard coalescing seam. A per-shard sink knows only its own shard, so the two frames
     * that carry an N-shard vector are built by the driver: a shard's {@code SUBSCRIBE_OK} is
     * collected for the one coalesced {@code WATCH_CREATED}, and a shard's idle heartbeat triggers
     * the one coalesced {@code WATCH_PROGRESS}. Both callbacks run on the session thread.
     */
    interface Coordinator {

        /**
         * A shard core acknowledged its {@code SUBSCRIBE_OK}; record its initial mode for the
         * coalesced {@code WATCH_CREATED} the driver emits after every covered shard is seeded.
         */
        void onShardCreated(int gid, long latestSeq, EdgeFrame.Mode mode);

        /**
         * A shard core's idle heartbeat cadence fired. The driver bookmarks each watch on a cadence of its own
         * ({@link #onWatchTold}), so a shard's idleness starts nothing.
         *
         * @return {@code true}: a heartbeat is never refused (the core reads a refused one as transport-gone)
         */
        boolean onIdleProgress(long serverNowMillis);

        /**
         * A frame that tells {@code watchId} its position on shard {@code gid} (a {@code WATCH_EVENT} or a base's
         * {@code WATCH_SNAPSHOT_END}) was accepted by the transport: the watch is not owed a bookmark of that shard
         * for another heartbeat interval.
         */
        void onWatchTold(long watchId, int gid);
    }

    private final TransportSink delegate;
    private final WatchRegistry registry;

    private final int gid;

    private final Coordinator coordinator;

    /** Reader-set, session-read: false means legacy passthrough (byte-identical), true means translate. */
    private volatile boolean watchConnection;

    /**
     * Session-thread-only: the watch that <b>owns this shard's drain</b> (the first authorized
     * watch, whose {@code onSubscribe} started the drain) - the id every {@code WATCH_SNAPSHOT_*}
     * frame from this shard is tagged with. Captured ONCE when the drain starts, NOT re-evaluated
     * per frame: a snapshot transfer pauses across ticks on backpressure, and if the owner cancels
     * mid-transfer, a per-frame re-pick would flip to a sibling that was acked {@code TAIL} -
     * mis-attributing the snapshot to a watch promised none. Once the fixed owner is canceled, the
     * rest of its snapshot is not sent at all (W5-8), never mis-delivered to a live sibling.
     */
    private long snapshotOwnerWatchId = WatchRegistry.NO_WATCH;

    /** Session-thread-only: whether the last catch-up END this sink accepted from its core went to the drain owner. */
    private boolean lastCatchUpServed = true;

    /** Session-thread-only: whether the last NOTIFY this sink accepted from its core put a frame on the wire. */
    private boolean lastNotifyDelivered = true;

    /** Session-thread-only: the highest position of a base whose END went out in the last {@link #flushBases}, or -1. */
    private long flushedBaseSeq = -1L;

    /** Session-thread-only close-once guard (the core closes at most once; defensive). */
    private boolean closed;

    /**
     * Session-thread-only: the bases this shard owes to watches that the drain owner's snapshot does not serve - a
     * watch that asked for {@code with_initial_snapshot} on an already-positioned drain, or a sibling of the owner
     * when this shard's drain re-snapshotted (W5-10a, W6-3). Sent one at a time, oldest first; only the head's
     * body is ever materialized.
     */
    private final ArrayDeque<OwedBase> owedBases = new ArrayDeque<>();

    /**
     * Session-thread-only: per watch owed a base here, the position its base was taken at ({@link Long#MAX_VALUE}
     * until it is on the wire). A notification at or below it is in the base, so the watch is not sent it; the
     * entry goes once the drain passes it.
     */
    private final Map<Long, Long> baseFloors = new HashMap<>();

    /**
     * Session-thread-only: watches acked {@code TAIL} at a position while this shard's drain was mid catch-up. The
     * drain resumes from the catch-up's position, so a watch whose position is below it would miss the commits in
     * between; it is owed a base when the catch-up ends there ({@link #endCatchUp}).
     */
    private final List<Joiner> midCatchUpJoiners = new ArrayList<>();

    private record Joiner(WatchRegistry.WatchEntry entry, long position) {
    }

    /** One watch's base of this shard: taken lazily at the head of the queue, then sent in bounded chunks. */
    private static final class OwedBase {
        final WatchRegistry.WatchEntry entry;
        long seq = -1L;
        List<EdgeFrame.SnapshotChunk> chunks;
        long totalBytes;
        boolean beginSent;
        int nextChunk;

        OwedBase(WatchRegistry.WatchEntry entry) {
            this.entry = entry;
        }
    }

    /** Session-thread-only: the serving node's signing role for shard_bound re-signing (null = none). */
    private ServingNodeSigner chainSigner;

    /** Session-thread-only: the topology epoch bound into every shard_bound signature. */
    private long topologyEpoch = io.configd.distribution.wire.WatchCursor.INITIAL_TOPOLOGY_EPOCH;

    WatchMultiplexSink(TransportSink delegate, WatchRegistry registry, int gid, Coordinator coordinator) {
        this.delegate = delegate;
        this.registry = registry;
        this.gid = gid;
        this.coordinator = coordinator;
    }

    // Router-facing controls (driver, session thread - except setWatchConnection).

    /** Flips this connection to watch translation (reader thread, on the first WATCH_CREATE). */
    void setWatchConnection(boolean watch) {
        this.watchConnection = watch;
    }

    boolean isWatchConnection() {
        return watchConnection;
    }

    void setSnapshotOwner(long watchId) {
        this.snapshotOwnerWatchId = watchId;
    }

    long snapshotOwner() {
        return snapshotOwnerWatchId;
    }

    /**
     * Owes {@code entry} a base of this shard: until it is on the wire the watch gets none of this shard's
     * notifications (they are in the base), and afterwards only those past it.
     */
    void oweBase(WatchRegistry.WatchEntry entry) {
        for (OwedBase b : owedBases) {
            if (b.entry.watchId() == entry.watchId() && b.chunks == null) {
                return; // one not taken yet will be taken late enough for this need too
            }
        }
        owedBases.addLast(new OwedBase(entry));
        baseFloors.put(entry.watchId(), Long.MAX_VALUE);
    }

    boolean basesOwed() {
        return !owedBases.isEmpty();
    }

    /**
     * Whether the core's last catch-up went to a watch: false when it was accepted and not sent because its drain
     * owner is gone or does not cover this shard. True on a legacy connection, whose catch-ups pass through.
     */
    boolean lastCatchUpServed() {
        return lastCatchUpServed;
    }

    /**
     * Whether the core's last NOTIFY reached a watch: false when it was accepted with nothing sent, because no live
     * watch matched any of its commits (or every one that did is still owed its base). True on a legacy connection,
     * whose NOTIFYs pass through.
     */
    boolean lastNotifyDelivered() {
        return lastNotifyDelivered;
    }

    /** The highest position of a base whose END went out in the last {@link #flushBases} call, or -1 if none did. */
    long flushedBaseSeq() {
        return flushedBaseSeq;
    }

    /** Records a watch acked {@code TAIL} at {@code position} while this shard's drain is mid catch-up. */
    void joinedMidCatchUp(WatchRegistry.WatchEntry entry, long position) {
        midCatchUpJoiners.add(new Joiner(entry, position));
    }

    /** Whether {@code watchId} is owed a base of this shard that is not fully on the wire yet. */
    boolean owesBase(long watchId) {
        Long floor = baseFloors.get(watchId);
        return floor != null && floor == Long.MAX_VALUE;
    }

    /** What one {@link #flushBases} pass did. */
    enum BaseFlush {
        /** Nothing is owed any more: the drain may run. */
        DONE,
        /** A frame went out, but more is owed: the drain stays paused. */
        PROGRESSED,
        /** Nothing went out (the transport would block, or the store is behind the drain): retry next sweep. */
        BLOCKED
    }

    /**
     * Sends the owed bases, oldest first, as {@code WATCH_SNAPSHOT_*} substreams tagged with each watch's id and this
     * shard's gid, filtered to its target. A base is taken from {@code replay} only when it reaches the head of the
     * queue and only at a position at or past {@code drainedCursor}, and the caller does not drain this shard while
     * one is owed: every commit up to the base is in it, and every later one is drained after its END, so the watch
     * has no gap, and the floor keeps the drain from sending it one twice. A refused offer pauses the transfer at that
     * frame, like the core's own catch-up; the transport's bound is the only buffer.
     */
    BaseFlush flushBases(long drainedCursor, io.configd.distribution.ReplaySource replay, int chunkBytes) {
        flushedBaseSeq = -1L;
        boolean progressed = false;
        while (!owedBases.isEmpty()) {
            OwedBase b = owedBases.peekFirst();
            if (registry.get(b.entry.watchId()) != b.entry) {
                owedBases.pollFirst(); // canceled or revoked meanwhile: its id is never reused, so nothing is owed
                baseFloors.remove(b.entry.watchId());
                continue;
            }
            if (b.chunks == null) {
                FilteringReplaySource filtered = new FilteringReplaySource(replay);
                filtered.setTarget(b.entry.target());
                io.configd.distribution.ReplaySource.Replay r = filtered.replayFromSnapshot();
                if (r.seq() < drainedCursor) {
                    return progressed ? BaseFlush.PROGRESSED : BaseFlush.BLOCKED; // the store trails the drain
                }
                byte[] body = io.configd.distribution.wire.EdgeSnapshotCodec.serialize(r.snapshot());
                b.seq = r.seq();
                b.chunks = io.configd.distribution.wire.EdgeSnapshotCodec.chunk(body, chunkBytes);
                b.totalBytes = body.length;
            }
            long id = b.entry.watchId();
            if (!b.beginSent) {
                if (!delegate.offer(new EdgeFrame.WatchSnapshotBegin(id, gid, b.seq, b.chunks.size(), b.totalBytes))) {
                    return progressed ? BaseFlush.PROGRESSED : BaseFlush.BLOCKED;
                }
                b.beginSent = true;
                progressed = true;
            }
            while (b.nextChunk < b.chunks.size()) {
                EdgeFrame.SnapshotChunk c = b.chunks.get(b.nextChunk);
                if (!delegate.offer(new EdgeFrame.WatchSnapshotChunk(id, gid, c.index(), c.bytes()))) {
                    return progressed ? BaseFlush.PROGRESSED : BaseFlush.BLOCKED;
                }
                b.nextChunk++;
                progressed = true;
            }
            if (!delegate.offer(new EdgeFrame.WatchSnapshotEnd(id, gid, b.seq))) {
                return progressed ? BaseFlush.PROGRESSED : BaseFlush.BLOCKED;
            }
            coordinator.onWatchTold(id, gid);
            flushedBaseSeq = Math.max(flushedBaseSeq, b.seq);
            owedBases.pollFirst();
            if (owedBasesFor(id) == 0) {
                baseFloors.put(id, b.seq);
            }
            progressed = true;
        }
        return BaseFlush.DONE;
    }

    private int owedBasesFor(long watchId) {
        int n = 0;
        for (OwedBase b : owedBases) {
            if (b.entry.watchId() == watchId) {
                n++;
            }
        }
        return n;
    }

    /** Installs the key and topology epoch a shard_bound (bit4) watch's deltas are re-signed with (W8-4a). */
    void setChainSigning(ServingNodeSigner signer, long topologyEpoch) {
        this.chainSigner = signer;
        this.topologyEpoch = topologyEpoch;
    }


    @Override
    public boolean offer(EdgeFrame frame) {
        if (!watchConnection) {
            return delegate.offer(frame);
        }
        return translate(frame);
    }

    @Override
    public void close(ErrorCode code, String message) {
        if (closed) {
            return;
        }
        closed = true;
        if (watchConnection) {
            for (WatchRegistry.WatchEntry e : registry.liveEntries()) {
                delegate.offer(new EdgeFrame.WatchCanceled(e.watchId(), code, null, message));
            }
        }
        delegate.close(code, message);
    }


    private boolean translate(EdgeFrame frame) {
        return switch (frame) {
            case EdgeFrame.SubscribeOk ok -> translateSubscribeOk(ok);
            case EdgeFrame.Notify n -> translateNotify(n);
            case EdgeFrame.Heartbeat hb -> coordinator.onIdleProgress(hb.serverNowMillis());
            case EdgeFrame.SnapshotBegin sb -> !ownerServedHere() || delegate.offer(new EdgeFrame.WatchSnapshotBegin(
                    snapshotOwnerWatchId, gid, sb.snapshotSeq(), sb.chunkCount(), sb.totalBytes()));
            case EdgeFrame.SnapshotChunk sc -> !ownerServedHere() || delegate.offer(new EdgeFrame.WatchSnapshotChunk(
                    snapshotOwnerWatchId, gid, sc.index(), sc.bytes()));
            case EdgeFrame.SnapshotEnd se -> endCatchUp(se);
            // The only ErrorClose the core OFFERS is the non-fatal DEMOTED_TO_CATCHUP notice
            // (terminal closes go via close()). Forward it verbatim - a driver MUST tolerate
            // the connection-level demotion; the WATCH_SNAPSHOT_* catch-up follows.
            case EdgeFrame.ErrorClose ec -> delegate.offer(ec);
            // Defensive: any other frame (none expected from the core on a watch connection)
            // forwards verbatim rather than being dropped.
            default -> delegate.offer(frame);
        };
    }

    /**
     * Whether the drain owner is still a live watch covering this shard. If not, the core's catch-up has no watch to
     * go to: the owner was canceled (W5-8: nothing more for it), or it never covered this shard (W2-8: a KEY owner on
     * another shard); every live watch that covers the shard is owed its own base instead.
     */
    private boolean ownerServedHere() {
        WatchRegistry.WatchEntry owner = registry.get(snapshotOwnerWatchId);
        if (owner == null) {
            return false;
        }
        for (int g : owner.coveredGids()) {
            if (g == gid) {
                return true;
            }
        }
        return false;
    }

    /** The catch-up's END: the core cuts over to its position once this is accepted. */
    private boolean endCatchUp(EdgeFrame.SnapshotEnd se) {
        boolean served = ownerServedHere();
        if (served && !delegate.offer(new EdgeFrame.WatchSnapshotEnd(snapshotOwnerWatchId, gid,
                se.snapshotSeq()))) {
            return false;
        }
        if (served) {
            coordinator.onWatchTold(snapshotOwnerWatchId, gid);
        }
        lastCatchUpServed = served;
        for (Joiner j : midCatchUpJoiners) {
            if (registry.get(j.entry().watchId()) == j.entry() && se.snapshotSeq() > j.position()) {
                oweBase(j.entry());
            }
        }
        midCatchUpJoiners.clear();
        return true;
    }

    private boolean translateSubscribeOk(EdgeFrame.SubscribeOk ok) {
        // A per-shard sink cannot build the N-ShardMode WATCH_CREATED vector; forward this shard's
        // initial mode to the driver, which emits the ONE coalesced WATCH_CREATED after seeding
        // every covered shard. Reads latestSeq + mode; ignores the 0x03 filtered bit (always false
        // on the watch plane - the watch cores drive fullStore/empty-prefixes, so no server filter).
        coordinator.onShardCreated(gid, Math.max(0L, ok.latestSeq()), ok.mode());
        return true;
    }

    private boolean translateNotify(EdgeFrame.Notify n) {
        // Fan this shard's NOTIFY out to each live watch, filtered by its target. One WATCH_EVENT per
        // (matching) shard-commit - never split, never coalesced - tagged with this shard's gid.
        // A watch whose target has no key on this shard matches nothing here (a KEY on another shard),
        // so per-shard cores need no per-watch coverage subsetting for delivery. A refused delegate.offer
        // is the shared-fate backpressure: return false so the core demotes (clears in-flight,
        // snapshots); the undelivered tail is re-driven and the driver dedups by seq. Iterate
        // watches outer / notifications inner so each (watch_id, gid) substream stays contiguous and
        // ascending in S.
        lastNotifyDelivered = false;
        for (WatchRegistry.WatchEntry entry : registry.liveEntries()) {
            WatchTarget target = entry.target();
            if (target.fullChainVerify()) {
                if (!forwardSignedChain(entry, n)) {
                    return false;
                }
                lastNotifyDelivered = true;
                continue;
            }
            Long floor = baseFloors.get(entry.watchId());
            for (CommitNotification cn : n.notifications()) {
                if (floor != null) {
                    if (cn.seq() <= floor) {
                        continue; // in the base this watch is owed or was sent
                    }
                    baseFloors.remove(entry.watchId());
                    floor = null;
                }
                List<EdgeFrame.WatchChange> changes = filter(cn, target);
                if (changes.isEmpty()) {
                    continue; // no matching key for this watch - cursor advances via the next event / progress
                }
                EdgeFrame.WatchEvent event = new EdgeFrame.WatchEvent(
                        entry.watchId(), gid, cn.seq(), cn.commitTimestampMillis(), changes);
                if (!delegate.offer(event)) {
                    return false;
                }
                lastNotifyDelivered = true;
                coordinator.onWatchTold(entry.watchId(), gid);
            }
        }
        return true; // all matching events accepted (or nothing matched: vacuously accepted)
    }

    /**
     * Forwards this shard's NOTIFY to a full_chain_verify watch. Without shard_bound the frame goes out verbatim -
     * the leader's own signatures, which name no shard, so the driver only admits that at N = 1. With shard_bound
     * every delta is re-signed over {@code (gid, topologyEpoch, commitTs, position, epoch, mutations)} and carries
     * the gid hint nonce; the re-encoded frames are re-batched under the NOTIFY caps because an originally unsigned
     * delta grows by the signature and nonce.
     */
    private boolean forwardSignedChain(WatchRegistry.WatchEntry entry, EdgeFrame.Notify n) {
        if ((entry.flags() & EdgeFrame.WATCH_FLAG_SHARD_BOUND) == 0 || chainSigner == null) {
            // Unreachable: the driver admits full_chain_verify only with bit4 and a key, and refuses it otherwise with
            // BAD_SUBSCRIBE; this is the same refusal, late. Never forward unbound.
            close(ErrorCode.BAD_SUBSCRIBE, "full_chain_verify watch without shard_bound signing");
            return false;
        }
        List<CommitNotification> batch = new ArrayList<>();
        int batchBytes = 4;
        for (CommitNotification cn : n.notifications()) {
            ConfigDelta bound;
            try {
                bound = chainSigner.shardBound(gid, topologyEpoch, cn);
            } catch (GeneralSecurityException | RuntimeException e) {
                // RFC 02 W8-4a / W6-4: the verifiable chain from the watch's cursor is broken at this delta, so it
                // cannot be served from there; the driver re-bootstraps from a signed base instead of retrying the
                // same cursor into the same refusal. (SERVER_SHUTDOWN on WATCH_CANCELED is the cancel-ack, RFC 07.)
                close(ErrorCode.GAP_UNRECOVERABLE, "shard_bound re-signing refused: " + e.getMessage());
                return false;
            }
            int bytes = notificationWireBytes(bound);
            if (!batch.isEmpty() && (batch.size() == EdgeFrameCodec.MAX_NOTIFY_BATCH
                    || batchBytes + bytes > EdgeFrameCodec.MAX_NOTIFY_BATCH_BYTES)) {
                if (!delegate.offer(new EdgeFrame.Notify(batch))) {
                    return false;
                }
                batch = new ArrayList<>();
                batchBytes = 4;
            }
            batch.add(new CommitNotification(cn.seq(), cn.commitTimestampMillis(), bound));
            batchBytes += bytes;
        }
        return batch.isEmpty() || delegate.offer(new EdgeFrame.Notify(batch));
    }

    /**
     * The F6-3 encoded size of one re-signed notification (four u64, batchLen + batch, sigLen + signature, epoch,
     * nonceLen + nonce); an originally nonce-less delta grows by the 8-byte hint, hence the re-batching above.
     */
    private static int notificationWireBytes(ConfigDelta bound) {
        int batchLen = io.configd.store.CommandCodec.encodeBatch(bound.mutations()).length;
        return 4 * Long.BYTES + 4 + batchLen + 4 + ChainAttestation.SIGNATURE_LEN + Long.BYTES + 4
                + io.configd.store.ConfigDelta.NONCE_LEN;
    }

    /**
     * The per-watch routing filter: the matching changes of one shard-commit for one
     * target. Distinct from authorization (the gate already authorized the whole target) -
     * this is pure routing over the already-verified, server-authoritative stream.
     */
    private static List<EdgeFrame.WatchChange> filter(CommitNotification cn, WatchTarget target) {
        List<ConfigMutation> mutations = cn.delta().mutations();
        List<EdgeFrame.WatchChange> changes = new ArrayList<>(mutations.size());
        for (ConfigMutation m : mutations) {
            if (!target.matches(m.key())) {
                continue;
            }
            if (m instanceof ConfigMutation.Put put) {
                // valueUnsafe() is the store's internal array; WatchChange.put clones it once.
                changes.add(EdgeFrame.WatchChange.put(put.key(), put.valueUnsafe()));
            } else {
                changes.add(EdgeFrame.WatchChange.delete(m.key()));
            }
        }
        return changes;
    }
}
