package io.configd.distribution.fanout;

import io.configd.distribution.CommitNotification;
import io.configd.distribution.wire.ChainAttestation;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigSigner;

import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * The serving node's signing role for full_chain_verify watches (RFC 02 W8-4a to W8-4d), shared by every
 * connection of one fan-out server.
 *
 * <p>{@link #shardBound} refuses to re-sign what it cannot first verify: the delta must carry the leader's
 * signature, over {@link ConfigDelta#signingPayload()}, with a positive epoch. Re-signing blindly would turn this
 * node into an oracle that launders whatever reached its buffer into a gid-bound statement.
 *
 * <p>Ed25519 is deterministic, so the re-signature of a given (gid, topology epoch, delta) never changes; it is
 * cached per {@code (gid, seq, topologyEpoch)} and commit timestamp, so N full_chain_verify connections cost one
 * signature per commit, not N. A hit also requires the leader signature to match, so a reused {@code seq} carrying a different delta (a
 * restored store) is never served a stale signature. Thread-safe: lock-free slots, last writer wins.
 */
public final class ServingNodeSigner {

    /** Cache slots; a direct-mapped table sized for a few seconds of a busy multi-shard write stream. */
    static final int CACHE_SLOTS = 4096;

    private record Entry(int gid, long seq, long topologyEpoch, long commitTs, byte[] leaderSignature,
                         ConfigDelta bound) {
    }

    private final ConfigSigner signer;
    private final AtomicReferenceArray<Entry> cache = new AtomicReferenceArray<>(CACHE_SLOTS);

    public ServingNodeSigner(ConfigSigner signer) {
        this.signer = Objects.requireNonNull(signer, "signer");
    }

    /** Signs an arbitrary statement (a base attestation, a signed progress or a signed coverage statement). */
    public byte[] sign(byte[] message) throws GeneralSecurityException {
        return signer.sign(message);
    }

    /**
     * The shard-bound form of {@code cn}'s delta for {@code gid} (W8-4a).
     *
     * @throws GeneralSecurityException if the delta is unsigned, has epoch 0, or its leader signature does not verify
     */
    public ConfigDelta shardBound(int gid, long topologyEpoch, CommitNotification cn) throws GeneralSecurityException {
        ConfigDelta delta = cn.delta();
        byte[] leaderSig = delta.signature();
        if (leaderSig == null || delta.epoch() == 0L) {
            throw new GeneralSecurityException("refusing to re-sign an unsigned or epoch-0 delta at seq " + cn.seq());
        }
        int slot = slotFor(gid, cn.seq());
        Entry hit = cache.get(slot);
        if (hit != null && hit.gid == gid && hit.seq == cn.seq() && hit.topologyEpoch == topologyEpoch
                && hit.commitTs == cn.commitTimestampMillis() && Arrays.equals(hit.leaderSignature, leaderSig)) {
            return hit.bound;
        }
        if (!signer.verify(delta.signingPayload(), leaderSig)) {
            throw new GeneralSecurityException("leader signature does not verify at seq " + cn.seq());
        }
        byte[] sig = signer.sign(ChainAttestation.shardBoundPayload(gid, topologyEpoch, cn.commitTimestampMillis(),
                delta));
        ConfigDelta bound = ChainAttestation.shardBound(gid, delta, sig);
        cache.set(slot, new Entry(gid, cn.seq(), topologyEpoch, cn.commitTimestampMillis(), leaderSig, bound));
        return bound;
    }

    private static int slotFor(int gid, long seq) {
        long h = seq * 0x9E3779B97F4A7C15L + gid;
        return (int) ((h ^ (h >>> 32)) & (CACHE_SLOTS - 1));
    }
}
