package io.configd.distribution.wire;

import io.configd.store.CommandCodec;
import io.configd.store.ConfigDelta;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Objects;

/**
 * The signed statements a serving node makes to a {@code full_chain_verify} watch (RFC 02 W8-4a / W8-4b), shared
 * by the server (which signs) and the driver (which verifies) so both build byte-identical messages.
 *
 * <ul>
 *   <li><b>Shard-bound delta</b> (WATCH_CREATE bit4, W8-4a). The leader's delta payload
 *       ({@link ConfigDelta#signingPayload()}) does not name the shard, and one key signs every shard, so a relay
 *       could present shard 1's delta as shard 0's. Under bit4 the serving node re-signs each forwarded delta over
 *       {@link #shardBoundPayload} and carries the gid in the delta's 8-byte {@code nonce} field as a routing hint
 *       ({@link #shardHintNonce}); the hint is only a hint, the gid the verifier trusts is the one inside the
 *       signature.</li>
 *   <li><b>Base attestation</b> (WATCH_CREATE bit3, W8-4b). A catch-up snapshot body carries an Ed25519 signature
 *       over {@link BaseAttestation#signingPayload} in snapshot-trailer TLV {@link #BASE_ATTEST_TLV_TAG}.</li>
 *   <li><b>Signed progress</b> (WATCH_CREATE bit5, W8-4c) and <b>signed coverage</b> (bit5, W8-4d), each carried in a
 *       {@code WATCH_SNAPSHOT_CHUNK} at a reserved index and bound to the watch's random {@code watch_id}.</li>
 * </ul>
 *
 * <p>Both messages start with an ASCII domain string ({@code 'c'} = 0x63); a leader delta payload starts with the
 * {@code BATCH} type byte 0x03, so no signature produced for one purpose verifies as another.
 */
public final class ChainAttestation {

    // Every domain string ends in NUL, so no domain is a prefix of another domain plus field bytes.

    /** Domain-separation prefix of the base attestation (W8-4b). */
    public static final String BASE_ATTEST_DOMAIN = "configd/base-attest/v1\u0000";

    /** Domain-separation prefix of the shard-bound delta re-signature (W8-4a). */
    public static final String SHARD_DELTA_DOMAIN = "configd/shard-delta/v1\u0000";

    /** Domain-separation prefix of the signed progress statement (W8-4c). */
    public static final String SHARD_PROGRESS_DOMAIN = "configd/shard-progress/v1\u0000";

    /**
     * The {@code WATCH_SNAPSHOT_CHUNK.index} that marks a signed progress statement on a {@code signed_progress}
     * (bit5) watch. No real transfer can reach it (a snapshot's chunk count is capped far below), and the frame is
     * sent only on connections that set bit5 (upgrade contract C3a).
     */
    public static final int PROGRESS_CHUNK_INDEX = Integer.MAX_VALUE;

    /** Length of a {@link SignedProgress} body: three u64 + the signature. */
    public static final int PROGRESS_VALUE_LEN = 3 * Long.BYTES + 64;

    /** Domain-separation prefix of the signed coverage statement (W8-4d). */
    public static final String WATCH_COVERAGE_DOMAIN = "configd/watch-coverage/v1\u0000";

    /**
     * The {@code WATCH_SNAPSHOT_CHUNK.index} that marks a signed coverage statement on a {@code signed_progress}
     * (bit5) watch; like {@link #PROGRESS_CHUNK_INDEX} no transfer can reach it.
     */
    public static final int COVERAGE_CHUNK_INDEX = Integer.MAX_VALUE - 1;

    /** The {@code gid} field of a coverage chunk: the statement names its shards in its body, so the field is 0. */
    public static final int COVERAGE_CHUNK_GID = 0;

    /** Snapshot-trailer TLV tag carrying a {@link BaseAttestation} (F7-2; 0x0001 is signing_epoch). */
    public static final int BASE_ATTEST_TLV_TAG = 0x0002;

    /** First four bytes of a shard-hint nonce: ASCII {@code "GID1"}. */
    public static final int SHARD_HINT_MAGIC = 0x47494431;

    /** An Ed25519 signature is always 64 bytes. */
    public static final int SIGNATURE_LEN = 64;

    /** Length of the {@link #BASE_ATTEST_TLV_TAG} value: gid u32 + four u64 + the signature. */
    public static final int BASE_ATTEST_VALUE_LEN = 4 + 4 * Long.BYTES + SIGNATURE_LEN;

    private static final byte[] BASE_DOMAIN_BYTES = BASE_ATTEST_DOMAIN.getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SHARD_DOMAIN_BYTES = SHARD_DELTA_DOMAIN.getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PROGRESS_DOMAIN_BYTES = SHARD_PROGRESS_DOMAIN.getBytes(StandardCharsets.US_ASCII);
    private static final byte[] COVERAGE_DOMAIN_BYTES = WATCH_COVERAGE_DOMAIN.getBytes(StandardCharsets.US_ASCII);
    private static final int SHA256_LEN = 32;

    private ChainAttestation() {
    }

    /** The 8-byte nonce a shard-bound delta carries: {@code BE32(SHARD_HINT_MAGIC) || BE32(gid)}. */
    public static byte[] shardHintNonce(int gid) {
        return ByteBuffer.allocate(ConfigDelta.NONCE_LEN).putInt(SHARD_HINT_MAGIC).putInt(gid).array();
    }

    /** True iff {@code nonce} has the {@link #shardHintNonce} shape. */
    public static boolean isShardHintNonce(byte[] nonce) {
        return nonce != null && nonce.length == ConfigDelta.NONCE_LEN
                && ByteBuffer.wrap(nonce).getInt() == SHARD_HINT_MAGIC;
    }

    /** The gid carried by a shard-hint nonce (full u32 range). */
    public static int shardHintGid(byte[] nonce) {
        if (!isShardHintNonce(nonce)) {
            throw new IllegalArgumentException("not a shard-hint nonce");
        }
        return ByteBuffer.wrap(nonce).getInt(4);
    }

    /**
     * The message the serving node signs for one forwarded delta under bit4:
     * <pre>
     *   "configd/shard-delta/v1\0" || BE32(gid) || BE64(topologyEpoch) || BE64(commitTimestampMillis)
     *     || BE64(fromVersion) || BE64(toVersion) || BE64(epoch) || encodeBatch(mutations)
     * </pre>
     * The leader's nonce is not part of it (it is replaced by the shard hint); the mutation blob is the same
     * canonical {@code encodeBatch} the leader signs.
     */
    public static byte[] shardBoundPayload(int gid, long topologyEpoch, long commitTimestampMillis,
                                           ConfigDelta delta) {
        Objects.requireNonNull(delta, "delta");
        byte[] batch = CommandCodec.encodeBatch(delta.mutations());
        return ByteBuffer.allocate(SHARD_DOMAIN_BYTES.length + 4 + 5 * Long.BYTES + batch.length)
                .put(SHARD_DOMAIN_BYTES)
                .putInt(gid)
                .putLong(topologyEpoch)
                .putLong(commitTimestampMillis)
                .putLong(delta.fromVersion())
                .putLong(delta.toVersion())
                .putLong(delta.epoch())
                .put(batch)
                .array();
    }

    /** {@code delta} with its signature and nonce replaced by the serving node's shard-bound re-signature. */
    public static ConfigDelta shardBound(int gid, ConfigDelta delta, byte[] signature) {
        Objects.requireNonNull(signature, "signature");
        return new ConfigDelta(delta.fromVersion(), delta.toVersion(), delta.mutations(), signature,
                delta.epoch(), shardHintNonce(gid));
    }

    /** SHA-256 of {@code data[0, length)}. */
    public static byte[] sha256Prefix(byte[] data, int length) {
        Objects.requireNonNull(data, "data");
        if (length < 0 || length > data.length) {
            throw new IllegalArgumentException("prefix length out of range: " + length);
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(data, 0, length);
            return md.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * The base attestation (W8-4b), carried as the value of snapshot-trailer TLV {@link #BASE_ATTEST_TLV_TAG}:
     * <pre>
     *   [4 u32] gid  [8 u64] topologyEpoch  [8 u64] snapshotSeq  [8 u64] signingEpoch
     *   [8 u64] commitTimestampMillis  [64] Ed25519 signature            (100 bytes)
     * </pre>
     *
     * @param signingEpoch a floor: every genuine delta of {@code gid} with {@code toVersion > snapshotSeq} carries a
     *                     larger signing epoch (0 when the serving node could not determine it)
     */
    public record BaseAttestation(int gid, long topologyEpoch, long snapshotSeq, long signingEpoch,
                                  long commitTimestampMillis, byte[] signature) {

        public BaseAttestation {
            if (topologyEpoch <= WatchCursor.EPOCH_UNSET) {
                throw new IllegalArgumentException("topologyEpoch must be >= 1: " + topologyEpoch);
            }
            if (snapshotSeq < 0 || signingEpoch < 0 || commitTimestampMillis < 0) {
                throw new IllegalArgumentException("snapshotSeq/signingEpoch/commitTimestampMillis must be >= 0");
            }
            Objects.requireNonNull(signature, "signature");
            if (signature.length != SIGNATURE_LEN) {
                throw new IllegalArgumentException("signature must be " + SIGNATURE_LEN + " bytes: "
                        + signature.length);
            }
            signature = signature.clone();
        }

        @Override
        public byte[] signature() {
            return signature.clone();
        }

        /**
         * The signed message:
         * <pre>
         *   "configd/base-attest/v1\0" || BE32(gid) || BE64(topologyEpoch) || BE64(snapshotSeq)
         *     || BE64(signingEpoch) || BE64(commitTimestampMillis) || SHA-256(body[0, trailerStart))
         * </pre>
         */
        public static byte[] signingPayload(int gid, long topologyEpoch, long snapshotSeq, long signingEpoch,
                                            long commitTimestampMillis, byte[] bodyDigest) {
            Objects.requireNonNull(bodyDigest, "bodyDigest");
            if (bodyDigest.length != SHA256_LEN) {
                throw new IllegalArgumentException("bodyDigest must be a SHA-256 digest");
            }
            return ByteBuffer.allocate(BASE_DOMAIN_BYTES.length + 4 + 4 * Long.BYTES + SHA256_LEN)
                    .put(BASE_DOMAIN_BYTES)
                    .putInt(gid)
                    .putLong(topologyEpoch)
                    .putLong(snapshotSeq)
                    .putLong(signingEpoch)
                    .putLong(commitTimestampMillis)
                    .put(bodyDigest)
                    .array();
        }

        public byte[] signingPayload(byte[] bodyDigest) {
            return signingPayload(gid, topologyEpoch, snapshotSeq, signingEpoch, commitTimestampMillis, bodyDigest);
        }

        public byte[] encodeValue() {
            return ByteBuffer.allocate(BASE_ATTEST_VALUE_LEN)
                    .putInt(gid)
                    .putLong(topologyEpoch)
                    .putLong(snapshotSeq)
                    .putLong(signingEpoch)
                    .putLong(commitTimestampMillis)
                    .put(signature)
                    .array();
        }

        /** Decodes a TLV value; any length other than {@link #BASE_ATTEST_VALUE_LEN} or an out-of-range field throws. */
        public static BaseAttestation decodeValue(byte[] value) {
            Objects.requireNonNull(value, "value");
            if (value.length != BASE_ATTEST_VALUE_LEN) {
                throw new IllegalArgumentException("base attestation must be " + BASE_ATTEST_VALUE_LEN
                        + " bytes: " + value.length);
            }
            ByteBuffer buf = ByteBuffer.wrap(value);
            int gid = buf.getInt();
            long topologyEpoch = buf.getLong();
            long snapshotSeq = buf.getLong();
            long signingEpoch = buf.getLong();
            long commitTs = buf.getLong();
            byte[] sig = new byte[SIGNATURE_LEN];
            buf.get(sig);
            return new BaseAttestation(gid, topologyEpoch, snapshotSeq, signingEpoch, commitTs, sig);
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof BaseAttestation that && gid == that.gid && topologyEpoch == that.topologyEpoch
                    && snapshotSeq == that.snapshotSeq && signingEpoch == that.signingEpoch
                    && commitTimestampMillis == that.commitTimestampMillis
                    && Arrays.equals(signature, that.signature);
        }

        @Override
        public int hashCode() {
            return Objects.hash(gid, topologyEpoch, snapshotSeq, signingEpoch, commitTimestampMillis)
                    * 31 + Arrays.hashCode(signature);
        }

        @Override
        public String toString() {
            return "BaseAttestation[gid=" + Integer.toUnsignedString(gid) + ", topologyEpoch=" + topologyEpoch
                    + ", snapshotSeq=" + snapshotSeq + ", signingEpoch=" + signingEpoch
                    + ", commitTimestampMillis=" + commitTimestampMillis + "]";
        }
    }

    /**
     * A signed progress statement (W8-4c), the body of a {@code WATCH_SNAPSHOT_CHUNK} with index
     * {@link #PROGRESS_CHUNK_INDEX} on a {@code signed_progress} watch:
     * <pre>
     *   [8 u64] latestSeq  [8 u64] signingEpoch  [8 u64] serverNowMillis  [64] Ed25519 signature   (88 bytes)
     * </pre>
     * The {@code gid} and the {@code clientNonce} (the watch's {@code watch_id}) come from the frame header; the
     * topology epoch is the one the driver sent. The signature covers {@link #signingPayload}.
     *
     * @param latestSeq       every commit of the shard with {@code S <= latestSeq} was sent on this watch before it
     * @param signingEpoch    the signing epoch of the delta at {@code latestSeq}, or 0 when not retained
     * @param serverNowMillis the serving node's wall clock when it signed
     */
    public record SignedProgress(long latestSeq, long signingEpoch, long serverNowMillis, byte[] signature) {

        public SignedProgress {
            if (latestSeq < 0 || signingEpoch < 0 || serverNowMillis < 0) {
                throw new IllegalArgumentException("latestSeq/signingEpoch/serverNowMillis must be >= 0");
            }
            Objects.requireNonNull(signature, "signature");
            if (signature.length != SIGNATURE_LEN) {
                throw new IllegalArgumentException("signature must be " + SIGNATURE_LEN + " bytes");
            }
            signature = signature.clone();
        }

        @Override
        public byte[] signature() {
            return signature.clone();
        }

        /**
         * <pre>
         *   "configd/shard-progress/v1\0" || BE32(gid) || BE64(topologyEpoch) || BE64(latestSeq)
         *     || BE64(signingEpoch) || BE64(serverNowMillis) || BE64(clientNonce)
         * </pre>
         */
        public static byte[] signingPayload(int gid, long topologyEpoch, long latestSeq, long signingEpoch,
                                            long serverNowMillis, long clientNonce) {
            return ByteBuffer.allocate(PROGRESS_DOMAIN_BYTES.length + 4 + 5 * Long.BYTES)
                    .put(PROGRESS_DOMAIN_BYTES)
                    .putInt(gid)
                    .putLong(topologyEpoch)
                    .putLong(latestSeq)
                    .putLong(signingEpoch)
                    .putLong(serverNowMillis)
                    .putLong(clientNonce)
                    .array();
        }

        public byte[] encodeValue() {
            return ByteBuffer.allocate(PROGRESS_VALUE_LEN).putLong(latestSeq).putLong(signingEpoch)
                    .putLong(serverNowMillis).put(signature).array();
        }

        /** Decodes a progress body; any length other than {@link #PROGRESS_VALUE_LEN} or a negative field throws. */
        public static SignedProgress decodeValue(byte[] value) {
            Objects.requireNonNull(value, "value");
            if (value.length != PROGRESS_VALUE_LEN) {
                throw new IllegalArgumentException("signed progress must be " + PROGRESS_VALUE_LEN + " bytes: "
                        + value.length);
            }
            ByteBuffer buf = ByteBuffer.wrap(value);
            long latestSeq = buf.getLong();
            long signingEpoch = buf.getLong();
            long serverNow = buf.getLong();
            byte[] sig = new byte[SIGNATURE_LEN];
            buf.get(sig);
            return new SignedProgress(latestSeq, signingEpoch, serverNow, sig);
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof SignedProgress that && latestSeq == that.latestSeq
                    && signingEpoch == that.signingEpoch && serverNowMillis == that.serverNowMillis
                    && Arrays.equals(signature, that.signature);
        }

        @Override
        public int hashCode() {
            return Objects.hash(latestSeq, signingEpoch, serverNowMillis) * 31 + Arrays.hashCode(signature);
        }

        @Override
        public String toString() {
            return "SignedProgress[latestSeq=" + latestSeq + ", signingEpoch=" + signingEpoch
                    + ", serverNowMillis=" + serverNowMillis + "]";
        }
    }

    /**
     * A signed coverage statement (W8-4d): the serving node's claim of exactly which shards it streams to one watch.
     * It is the body of a {@code WATCH_SNAPSHOT_CHUNK} with index {@link #COVERAGE_CHUNK_INDEX} and gid
     * {@link #COVERAGE_CHUNK_GID}, sent once per connection right after {@code WATCH_CREATED}:
     * <pre>
     *   [4 u32] gidCount  ( [4 u32] gid )*gidCount  [64] Ed25519 signature        (4 + 4 * gidCount + 64 bytes)
     * </pre>
     * The gids are strictly ascending as unsigned values (so each set has exactly one encoding) and there is at
     * least one. The topology epoch and the {@code clientNonce} (the watch's {@code watch_id}) are not carried: the
     * driver verifies with the ones it sent. The signature covers {@link #signingPayload}.
     */
    public record SignedCoverage(int[] gids, byte[] signature) {

        public SignedCoverage {
            Objects.requireNonNull(gids, "gids");
            Objects.requireNonNull(signature, "signature");
            if (gids.length == 0) {
                throw new IllegalArgumentException("a coverage statement names at least one shard");
            }
            for (int i = 1; i < gids.length; i++) {
                if (Integer.compareUnsigned(gids[i - 1], gids[i]) >= 0) {
                    throw new IllegalArgumentException("coverage gids must be strictly ascending (unsigned)");
                }
            }
            if (signature.length != SIGNATURE_LEN) {
                throw new IllegalArgumentException("signature must be " + SIGNATURE_LEN + " bytes");
            }
            gids = gids.clone();
            signature = signature.clone();
        }

        @Override
        public int[] gids() {
            return gids.clone();
        }

        @Override
        public byte[] signature() {
            return signature.clone();
        }

        /**
         * <pre>
         *   "configd/watch-coverage/v1\0" || BE64(topologyEpoch) || BE32(gidCount) || BE32(gid)*gidCount
         *     || BE64(clientNonce)
         * </pre>
         *
         * @param gids strictly ascending (unsigned), as in the statement
         */
        public static byte[] signingPayload(long topologyEpoch, int[] gids, long clientNonce) {
            Objects.requireNonNull(gids, "gids");
            ByteBuffer buf = ByteBuffer.allocate(COVERAGE_DOMAIN_BYTES.length + Long.BYTES + 4 + 4 * gids.length
                            + Long.BYTES)
                    .put(COVERAGE_DOMAIN_BYTES)
                    .putLong(topologyEpoch)
                    .putInt(gids.length);
            for (int g : gids) {
                buf.putInt(g);
            }
            return buf.putLong(clientNonce).array();
        }

        public byte[] encodeValue() {
            ByteBuffer buf = ByteBuffer.allocate(4 + 4 * gids.length + SIGNATURE_LEN).putInt(gids.length);
            for (int g : gids) {
                buf.putInt(g);
            }
            return buf.put(signature).array();
        }

        /** Decodes a coverage body; a length that disagrees with its count, or an unordered set, throws. */
        public static SignedCoverage decodeValue(byte[] value) {
            Objects.requireNonNull(value, "value");
            if (value.length < 4 + SIGNATURE_LEN) {
                throw new IllegalArgumentException("signed coverage too short: " + value.length + " bytes");
            }
            ByteBuffer buf = ByteBuffer.wrap(value);
            long count = Integer.toUnsignedLong(buf.getInt());
            if (value.length != 4 + 4 * count + SIGNATURE_LEN) {
                throw new IllegalArgumentException("signed coverage of " + count + " shards must be "
                        + (4 + 4 * count + SIGNATURE_LEN) + " bytes: " + value.length);
            }
            int[] gids = new int[(int) count];
            for (int i = 0; i < gids.length; i++) {
                gids[i] = buf.getInt();
            }
            byte[] sig = new byte[SIGNATURE_LEN];
            buf.get(sig);
            return new SignedCoverage(gids, sig);
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof SignedCoverage that && Arrays.equals(gids, that.gids)
                    && Arrays.equals(signature, that.signature);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(gids) * 31 + Arrays.hashCode(signature);
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder("SignedCoverage[gids=");
            for (int i = 0; i < gids.length; i++) {
                sb.append(i == 0 ? "" : ",").append(Integer.toUnsignedString(gids[i]));
            }
            return sb.append(']').toString();
        }
    }
}
