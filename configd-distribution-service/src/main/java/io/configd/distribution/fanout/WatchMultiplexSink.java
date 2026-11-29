package io.configd.distribution.fanout;

import io.configd.distribution.CommitNotification;
import io.configd.distribution.wire.ChainAttestation;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.ErrorCode;
import io.configd.store.ConfigMutation;
import io.configd.store.ConfigDelta;

import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;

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
 *                                         (one event per shard-commit; never split/coalesce)
 *                                         EXCEPT a full_chain_verify watch (W5-2 / W8-4a): the signed chain is
 *                                         forwarded as NOTIFY, each delta's leader signature verified and then
 *                                         re-signed over its gid (ServingNodeSigner). Never an unsigned
 *                                         WATCH_EVENT, never an unbound delta.
 *   HEARTBEAT(latestSeq, serverNow)    -&gt; Coordinator.onIdleProgress(serverNow) (the driver emits ONE
 *                                         coalesced N-component WATCH_PROGRESS per live watch; each
 *                                         component is that shard's drained cursor, clamped so it
 *                                         never advertises past what was actually drained)
 *   SNAPSHOT_{BEGIN,CHUNK,END}         -&gt; WATCH_SNAPSHOT_{BEGIN,CHUNK,END}(snapshotOwner, gid, ...)
 *                                         (this shard's catch-up maps to the FIXED drain-owning
 *                                         watch - captured once, not per-frame; the snapshot
 *                                         BYTES are pre-filtered to that watch's target by
 *                                         FilteringReplaySource; shared-drain boundary)
 *   ERROR_CLOSE(DEMOTED_TO_CATCHUP)    -&gt; passthrough (the connection-level demotion notice the
 *                                         core offers; a driver MUST tolerate it)
 *   close(code, msg)                   -&gt; per live watch: WATCH_CANCELED(watchId, code, -, msg)
 *                                         (surfaces a connection-level terminal, incl.
 *                                         GAP_UNRECOVERABLE, as a per-watch terminal),
 *                                         then delegate.close
 * </pre>
 * The per-watch terminals that originate in the <b>router</b> - {@code NOT_AUTHORIZED} rejects,
 * the coalesced {@code WATCH_CREATED}, and the coalesced {@code WATCH_PROGRESS} - are NOT produced
 * here; the driver emits them directly via {@link #offerWatchFrame(EdgeFrame)} (which bypasses
 * translation). So are a full_chain_verify watch's signed statements that span shards or are not
 * driven by a core's output: the W8-4d coverage statement (right after {@code WATCH_CREATED}) and the
 * W8-4c signed progress.
 *
 * <h2>Shared-drain boundary</h2>
 * All watches on a connection share the per-shard core drains, <b>one</b> cursor per shard, and
 * <b>one</b> connection-level backpressure fate. The drains start at the <b>first</b> watch's resume
 * cursor (demuxed per shard); a watch that needs to resume from an independent position MUST use a
 * separate connection. Backpressure is per-connection ({@code CURSOR_ACK} is a connection-level
 * scalar broadcast to every shard core), so a single slow/greedy shard substream can demote every
 * sibling - the head-of-line blocking inherent to one shared mTLS transport. Per-watch/per-shard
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
         * A shard core's idle heartbeat cadence fired; emit ONE coalesced {@code WATCH_PROGRESS}
         * per live watch (deduped so several idle shards in one sweep produce a single frame).
         *
         * @return the transport offer result - {@code false} means the outbound would block, which
         *         the triggering core reads as transport-gone (preserving the prior single-shard
         *         close-on-refused-heartbeat behavior exactly at {@code N = 1})
         */
        boolean onIdleProgress(long serverNowMillis);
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
     * mis-attributing the snapshot to a watch promised none. Tagging the fixed owner
     * means a snapshot to a since-canceled owner is simply discarded by the client (its watch is
     * gone), never mis-delivered to a live sibling.
     */
    private long snapshotOwnerWatchId = WatchRegistry.NO_WATCH;

    /** Session-thread-only close-once guard (the core closes at most once; defensive). */
    private boolean closed;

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

    /** Installs the key and topology epoch a shard_bound (bit4) watch's deltas are re-signed with (W8-4a). */
    void setChainSigning(ServingNodeSigner signer, long topologyEpoch) {
        this.chainSigner = signer;
        this.topologyEpoch = topologyEpoch;
    }

    /**
     * Emits a router-originated {@code WATCH_*} frame (a {@code WATCH_CREATED} ack for a
     * subsequent watch, or a {@code WATCH_CANCELED} reject/cancel) straight to the transport,
     * bypassing translation. These are already client-facing watch frames; translation only
     * applies to the core's connection-level output.
     */
    boolean offerWatchFrame(EdgeFrame frame) {
        return delegate.offer(frame);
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
            case EdgeFrame.SnapshotBegin sb -> delegate.offer(new EdgeFrame.WatchSnapshotBegin(
                    snapshotOwnerWatchId, gid, sb.snapshotSeq(), sb.chunkCount(), sb.totalBytes()));
            case EdgeFrame.SnapshotChunk sc -> delegate.offer(new EdgeFrame.WatchSnapshotChunk(
                    snapshotOwnerWatchId, gid, sc.index(), sc.bytes()));
            case EdgeFrame.SnapshotEnd se -> delegate.offer(new EdgeFrame.WatchSnapshotEnd(
                    snapshotOwnerWatchId, gid, se.snapshotSeq()));
            // The only ErrorClose the core OFFERS is the non-fatal DEMOTED_TO_CATCHUP notice
            // (terminal closes go via close()). Forward it verbatim - a driver MUST tolerate
            // the connection-level demotion; the WATCH_SNAPSHOT_* catch-up follows.
            case EdgeFrame.ErrorClose ec -> delegate.offer(ec);
            // Defensive: any other frame (none expected from the core on a watch connection)
            // forwards verbatim rather than being dropped.
            default -> delegate.offer(frame);
        };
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
        for (WatchRegistry.WatchEntry entry : registry.liveEntries()) {
            WatchTarget target = entry.target();
            if (target.fullChainVerify()) {
                if (!forwardSignedChain(entry, n)) {
                    return false;
                }
                continue;
            }
            for (CommitNotification cn : n.notifications()) {
                List<EdgeFrame.WatchChange> changes = filter(cn, target);
                if (changes.isEmpty()) {
                    continue; // no matching key for this watch - cursor advances via the next event / progress
                }
                EdgeFrame.WatchEvent event = new EdgeFrame.WatchEvent(
                        entry.watchId(), gid, cn.seq(), cn.commitTimestampMillis(), changes);
                if (!delegate.offer(event)) {
                    return false;
                }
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
