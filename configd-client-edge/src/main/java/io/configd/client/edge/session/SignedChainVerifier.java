package io.configd.client.edge.session;

import io.configd.client.ChainVerificationException;
import io.configd.client.EpochStore;
import io.configd.distribution.CommitNotification;
import io.configd.distribution.wire.ChainAttestation;
import io.configd.store.ConfigDelta;

import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.security.Signature;
import java.security.SignatureException;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Verifies signed delta chain: VERIFY mode (with key, fail-closed on crypto failures, replay detection via
 * epoch monotonic) or TRUST-UNVERIFIED (explicit opt-out, no cryptographic check). Ed25519 verification via
 * signingPayload(); byte-identical to server's ConfigSigner. Single-threaded (the subscribe reader, or one
 * full_chain_verify watch's event loop), except {@link #persist(EpochCheckpoint)}, which touches only the store.
 *
 * <p>Two surfaces. The subscribe plane ({@link #verify}/{@link #recordApplied}) checks the leader's own signature
 * and keeps shard 0's high-water, persisting each advance at once - unchanged. The {@code full_chain_verify} watch
 * plane ({@link #verifyShardBound}, {@link #verifyBase}, {@link #advance}, {@link #persistEpochs}) checks the
 * serving node's gid-bound statements (RFC 02 W8-4a / W8-4b) and keeps its high-water per {@code gid}, because
 * each shard's state machine counts signing epochs independently, at two scopes:
 * <ul>
 *   <li>the <b>watch's own</b> high-water ({@link #bindWatchScope}; persisted under the watch's cursor key), which
 *       every delta must exceed. It is per watch because cursors are: a watch whose cursor lags another's must not
 *       be held to the other's high-water, or after a restart it would reject its own genuine redelivery;</li>
 *   <li>the <b>client-wide</b> high-water (the {@link EpochStore}'s per-gid value), which a delta must also exceed
 *       when it anchors a from-now component - so a fresh watch cannot be started on a captured older delta.</li>
 * </ul>
 * Advances are persisted only when the caller says so, after it has persisted the cursor: an epoch durable ahead
 * of its cursor would make every redelivered delta look like a replay and end the connection on every retry.
 */
public final class SignedChainVerifier {

    private static final String ALGORITHM = "Ed25519";

    private final boolean verify;
    private final PublicKey key;
    private final EpochStore epochStore;
    private final Map<Integer, Long> highWater = new HashMap<>();
    private final Set<Integer> unpersisted = new LinkedHashSet<>();
    private final Map<Integer, Long> watchHighWater = new HashMap<>();
    private final Set<Integer> watchUnpersisted = new LinkedHashSet<>();
    /** The cursor persistence key of the one watch this verifier serves, or null if that watch is not persisted. */
    private String watchScope;

    private SignedChainVerifier(boolean verify, PublicKey key, EpochStore epochStore) {
        this.verify = verify;
        this.key = key;
        this.epochStore = epochStore;
        if (verify) {
            highWater.put(0, epochStore.load());
        }
    }

    public static SignedChainVerifier verifying(PublicKey leaderKey, EpochStore epochStore) {
        Objects.requireNonNull(leaderKey, "leaderKey");
        Objects.requireNonNull(epochStore, "epochStore");
        return new SignedChainVerifier(true, leaderKey, epochStore);
    }

    public static SignedChainVerifier trustUnverified() {
        return new SignedChainVerifier(false, null, null);
    }

    public boolean isVerifying() {
        return verify;
    }

    /** Verifies authenticity and replay-freshness (VERIFY) or no-op (TRUST-UNVERIFIED). */
    public void verify(ConfigDelta delta) {
        if (!verify) {
            return;
        }
        byte[] signature = delta.signature();
        if (signature == null) {
            throw new ChainVerificationException(
                    "unsigned delta rejected [" + delta.fromVersion() + "->" + delta.toVersion()
                            + "]: VERIFY mode requires a signature");
        }
        if (delta.epoch() == 0L) {
            throw new ChainVerificationException(
                    "signed delta with epoch 0 rejected [" + delta.fromVersion() + "->" + delta.toVersion()
                            + "]: a signature requires epoch > 0 (the version-position binding)");
        }
        if (!ed25519Verify(delta.signingPayload(), signature)) {
            throw new ChainVerificationException(
                    "delta signature verification failed [" + delta.fromVersion() + "->" + delta.toVersion()
                            + "]");
        }
        long highestSeenEpoch = highestSeenEpoch(0);
        if (delta.epoch() <= highestSeenEpoch) {
            throw new ChainVerificationException(
                    "epoch replay rejected [" + delta.fromVersion() + "->" + delta.toVersion() + "]: epoch "
                            + delta.epoch() + " <= highest-seen " + highestSeenEpoch);
        }
    }

    /** Advances epoch high-water after delta applied (VERIFY) or no-op (TRUST-UNVERIFIED). */
    public void recordApplied(ConfigDelta delta) {
        if (!verify) {
            return;
        }
        if (delta.epoch() > highestSeenEpoch(0)) {
            highWater.put(0, delta.epoch());
            epochStore.save(delta.epoch());
        }
    }

    public long highestSeenEpoch() {
        return highestSeenEpoch(0);
    }

    /** Shard {@code gid}'s in-memory high-water (loaded from the {@link EpochStore} on first use). */
    public long highestSeenEpoch(int gid) {
        Long v = highWater.get(gid);
        if (v != null) {
            return v;
        }
        long loaded;
        try {
            loaded = verify ? epochStore.load(gid) : 0L;
        } catch (RuntimeException e) {
            throw new ChainVerificationException("cannot load the epoch high-water of shard "
                    + Integer.toUnsignedString(gid) + ": " + e.getMessage(), e);
        }
        highWater.put(gid, loaded);
        return loaded;
    }

    /**
     * Binds this verifier to one full_chain_verify watch's cursor persistence key, under which its own per-gid
     * high-water is persisted ({@code null}: the watch is not persisted, so its high-water lives only in memory).
     */
    public void bindWatchScope(String watchKey) {
        this.watchScope = watchKey;
    }

    /** The bound watch's own high-water for shard {@code gid} (loaded on first use when the watch is persisted). */
    public long watchHighWater(int gid) {
        Long v = watchHighWater.get(gid);
        if (v != null) {
            return v;
        }
        long loaded;
        try {
            loaded = (verify && watchScope != null) ? epochStore.load(watchScope, gid) : 0L;
        } catch (RuntimeException e) {
            throw new ChainVerificationException("cannot load the watch's epoch high-water of shard "
                    + Integer.toUnsignedString(gid) + ": " + e.getMessage(), e);
        }
        watchHighWater.put(gid, loaded);
        return loaded;
    }

    /**
     * Verifies one delta forwarded under WATCH_CREATE bit4 (W8-4a): a signature exists, the signing epoch is
     * positive and above the watch's high-water for {@code gid} (and, when the delta {@code anchors} a from-now
     * component, above the client-wide high-water too), and the serving node's signature covers
     * {@link ChainAttestation#shardBoundPayload} for exactly this {@code gid} and {@code topologyEpoch}. Does not
     * advance the high-water ({@link #advance} does, once the caller has also checked contiguity).
     */
    public void verifyShardBound(int gid, long topologyEpoch, CommitNotification notification, boolean anchors) {
        requireVerifying();
        ConfigDelta delta = notification.delta();
        String where = "[shard " + Integer.toUnsignedString(gid) + " " + delta.fromVersion() + "->"
                + delta.toVersion() + "]";
        byte[] signature = delta.signature();
        if (signature == null) {
            throw new ChainVerificationException("unsigned delta rejected " + where);
        }
        if (delta.epoch() == 0L) {
            throw new ChainVerificationException("delta with signing epoch 0 rejected " + where);
        }
        byte[] payload = ChainAttestation.shardBoundPayload(gid, topologyEpoch,
                notification.commitTimestampMillis(), delta);
        if (!ed25519Verify(payload, signature)) {
            throw new ChainVerificationException("shard-bound delta signature verification failed " + where);
        }
        long hw = anchors ? Math.max(watchHighWater(gid), clientWideNow(gid)) : watchHighWater(gid);
        if (delta.epoch() <= hw) {
            throw new ChainVerificationException("epoch replay rejected " + where + ": epoch " + delta.epoch()
                    + " <= highest-seen " + hw);
        }
    }

    /** Verifies a base attestation (W8-4b) over the SHA-256 of the snapshot body prefix it attests. */
    public void verifyBase(ChainAttestation.BaseAttestation attestation, byte[] bodyDigest) {
        requireVerifying();
        if (!ed25519Verify(attestation.signingPayload(bodyDigest), attestation.signature())) {
            throw new ChainVerificationException("base attestation signature verification failed for shard "
                    + Integer.toUnsignedString(attestation.gid()) + " at seq " + attestation.snapshotSeq());
        }
    }

    /**
     * The lowest {@code signingEpoch} a base attestation for shard {@code gid} may carry (W8-4b): the larger of the
     * watch's own and the client-wide high-water. A genuine base at or after every position this client has applied
     * attests a floor at least this high; a lower one (including the "not determined" 0 once anything was applied)
     * is a captured older state - applying it would move the shard backwards. A base, like an anchoring delta, starts
     * a component afresh, so the client-wide high-water bounds it too.
     */
    public long baseFloor(int gid) {
        requireVerifying();
        return Math.max(watchHighWater(gid), clientWideNow(gid));
    }

    /**
     * Shard {@code gid}'s client-wide high-water re-read from the shared {@link EpochStore}, merged into this
     * verifier's own. Each watch has its own verifier, so the cached value can lag what another watch in this
     * process has raised and persisted since; a fresh start (a base, an anchoring delta) is held to the current one.
     */
    private long clientWideNow(int gid) {
        long cached = highestSeenEpoch(gid);
        long stored;
        try {
            stored = epochStore.load(gid);
        } catch (RuntimeException e) {
            throw new ChainVerificationException("cannot load the epoch high-water of shard "
                    + Integer.toUnsignedString(gid) + ": " + e.getMessage(), e);
        }
        if (stored > cached) {
            highWater.put(gid, stored);
            return stored;
        }
        return cached;
    }

    /**
     * Verifies a W8-4c signed progress statement for {@code gid}, bound to {@code topologyEpoch} and to the watch's
     * {@code clientNonce} (its random watch_id), so a statement recorded on any other watch never verifies here.
     */
    public void verifyProgress(int gid, long topologyEpoch, ChainAttestation.SignedProgress progress,
                               long clientNonce) {
        requireVerifying();
        byte[] payload = ChainAttestation.SignedProgress.signingPayload(gid, topologyEpoch, progress.latestSeq(),
                progress.signingEpoch(), progress.serverNowMillis(), clientNonce);
        if (!ed25519Verify(payload, progress.signature())) {
            throw new ChainVerificationException("signed progress verification failed for shard "
                    + Integer.toUnsignedString(gid) + " (wrong key, wrong watch, or tampered)");
        }
    }

    /**
     * Verifies a W8-4d signed coverage statement, bound to {@code topologyEpoch} and to the watch's
     * {@code clientNonce}, so a statement recorded on any other watch or connection never verifies here.
     */
    public void verifyCoverage(long topologyEpoch, ChainAttestation.SignedCoverage coverage, long clientNonce) {
        requireVerifying();
        byte[] payload = ChainAttestation.SignedCoverage.signingPayload(topologyEpoch, coverage.gids(), clientNonce);
        if (!ed25519Verify(payload, coverage.signature())) {
            throw new ChainVerificationException("signed coverage verification failed (wrong key, wrong watch, or "
                    + "tampered)");
        }
    }

    /** Raises shard {@code gid}'s watch and client-wide high-water; durable only after {@link #persistEpochs}. */
    public void advance(int gid, long epoch) {
        requireVerifying();
        if (epoch > watchHighWater(gid)) {
            watchHighWater.put(gid, epoch);
            if (watchScope != null) {
                watchUnpersisted.add(gid);
            }
        }
        if (epoch > highestSeenEpoch(gid)) {
            highWater.put(gid, epoch);
            unpersisted.add(gid);
        }
    }

    /**
     * Persists every high-water raised by {@link #advance} since the last call - the watch's own first, then the
     * client-wide one. Call after the cursor is saved.
     */
    public void persistEpochs() {
        persist(takeCheckpoint());
    }

    /**
     * Takes (and forgets) every high-water raised by {@link #advance} since the last checkpoint, as an immutable
     * value another thread can {@link #persist} after it saved the cursor these advances belong to.
     */
    EpochCheckpoint takeCheckpoint() {
        if (!verify) {
            return EpochCheckpoint.EMPTY;
        }
        Map<Integer, Long> watch = new HashMap<>();
        for (Integer gid : watchUnpersisted) {
            watch.put(gid, watchHighWater.get(gid));
        }
        watchUnpersisted.clear();
        Map<Integer, Long> client = new HashMap<>();
        for (Integer gid : unpersisted) {
            client.put(gid, highWater.get(gid));
        }
        unpersisted.clear();
        return new EpochCheckpoint(watchScope, Map.copyOf(watch), Map.copyOf(client));
    }

    /** Writes a checkpoint: the watch's own high-water first, then the client-wide one. Touches only the store. */
    void persist(EpochCheckpoint checkpoint) {
        if (!verify) {
            return;
        }
        checkpoint.watch().forEach((gid, epoch) -> epochStore.save(checkpoint.watchScope(), gid, epoch));
        checkpoint.client().forEach(epochStore::save);
    }

    /** High-water values not yet durable; {@link #merge} folds a failed write into the next one. */
    record EpochCheckpoint(String watchScope, Map<Integer, Long> watch, Map<Integer, Long> client) {
        static final EpochCheckpoint EMPTY = new EpochCheckpoint(null, Map.of(), Map.of());

        boolean isEmpty() {
            return watch.isEmpty() && client.isEmpty();
        }

        EpochCheckpoint merge(EpochCheckpoint later) {
            Map<Integer, Long> w = new HashMap<>(watch);
            later.watch.forEach((g, e) -> w.merge(g, e, Math::max));
            Map<Integer, Long> c = new HashMap<>(client);
            later.client.forEach((g, e) -> c.merge(g, e, Math::max));
            String scope = later.watchScope != null ? later.watchScope : watchScope;
            return new EpochCheckpoint(scope, Map.copyOf(w), Map.copyOf(c));
        }
    }

    private void requireVerifying() {
        if (!verify) {
            throw new ChainVerificationException(
                    "full_chain_verify requires VERIFY mode: no leader key is configured");
        }
    }

    private boolean ed25519Verify(byte[] data, byte[] signature) {
        try {
            Signature sig = Signature.getInstance(ALGORITHM);
            sig.initVerify(key);
            sig.update(data);
            return sig.verify(signature);
        } catch (SignatureException e) {
            // Corrupted signatures (invalid Ed25519 point) throw rather than return false; treat as failed.
            return false;
        } catch (GeneralSecurityException e) {
            // Verification setup fault is fail-closed: never accept unverifiable delta.
            return false;
        }
    }
}
