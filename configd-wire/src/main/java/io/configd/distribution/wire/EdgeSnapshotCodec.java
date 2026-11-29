package io.configd.distribution.wire;

import io.configd.store.ConfigSnapshot;
import io.configd.store.SnapshotEntries;
import io.configd.store.VersionedValue;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Serializes ConfigSnapshot to durable snapshot byte format and splits into wire chunks
 * (SNAPSHOT_BEGIN/CHUNK/END flow).
 * <p>
 * Emits snapshot body only ([seq u64][entryCount u32][(keyLen u32, key, valLen u32, val)*]
 * in {@link SnapshotEntries} canonical key order), interchangeable with durable form, round-trip-verified vs.
 * ConfigStateMachine.restoreSnapshot.
 * <p>
 * Key/value each capped at MAX_ENTRY_FIELD_BYTES (1 MiB, matching CommandCodec.MAX_VALUE_SIZE
 * and state machine snapshot caps). Body carries no format version; versioned by enclosing
 * edge frame version. Leading u64 is DATA sequence (which snapshot), not format version.
 * Trailer-less by default. Two exceptions append the F7-2 magic-TLV trailer: a {@code signed_base} watch (W8-4b)
 * carries a {@link ChainAttestation.BaseAttestation} ({@link #appendBaseAttestation}), and a subscription served at
 * a topology epoch other than the one its {@code SUBSCRIBE} named carries that epoch ({@link #appendTopologyEpoch},
 * RFC 06 F5-3). The driver parses either with {@link #deserializeWithTrailer}. The legacy {@link #deserialize}
 * ignores anything after the entries, so a reader that predates a tag decodes the body exactly as before.
 */
public final class EdgeSnapshotCodec {

    public static final int MAX_ENTRY_FIELD_BYTES = 1_048_576;

    /** The F7-2 / ADR-0028 snapshot-trailer magic (the same value the durable state-machine snapshot uses). */
    public static final int SNAPSHOT_TRAILER_MAGIC = 0xC0FD7A11;

    /** F7-2 TLV tag 0x0001: the signing epoch (8-byte BE long). */
    public static final int SIGNING_EPOCH_TLV_TAG = 0x0001;

    /** F7-2 TLV tag 0x0003: the topology epoch the subscription is served at (8-byte BE u64, in [1, 2^63)). */
    public static final int TOPOLOGY_EPOCH_TLV_TAG = 0x0003;

    /** Which of the three F7-2 trailer forms a body carried. */
    public enum TrailerForm {
        NONE,
        LEGACY_EPOCH,
        TLV
    }

    /**
     * A body decoded together with its trailer.
     *
     * @param trailerStart    offset of the first byte after the entries (the attested prefix is {@code [0, it)})
     * @param form            the trailer form found
     * @param baseAttestation the TLV {@link ChainAttestation#BASE_ATTEST_TLV_TAG} attestation, or {@code null}
     * @param topologyEpoch   the TLV {@link #TOPOLOGY_EPOCH_TLV_TAG} epoch, or {@code 0} when the body names none
     */
    public record Parsed(ConfigSnapshot snapshot, int trailerStart, TrailerForm form,
                         ChainAttestation.BaseAttestation baseAttestation, long topologyEpoch) {
    }

    private EdgeSnapshotCodec() {
    }

    /** Serializes snapshot to body bytes (no trailer), entries in {@link SnapshotEntries} canonical order. */
    public static byte[] serialize(ConfigSnapshot snapshot) {
        if (snapshot == null) {
            throw new IllegalArgumentException("snapshot must not be null");
        }
        SnapshotEntries entries = SnapshotEntries.canonical(snapshot.data());
        List<byte[]> keys = entries.keys();
        List<byte[]> values = entries.values();

        long size = 8L + 4L; // seq + entryCount
        for (int i = 0; i < keys.size(); i++) {
            byte[] k = keys.get(i);
            byte[] v = values.get(i);
            if (k.length > MAX_ENTRY_FIELD_BYTES) {
                throw new IllegalArgumentException(
                        "snapshot key exceeds " + MAX_ENTRY_FIELD_BYTES + " bytes: " + k.length);
            }
            if (v.length > MAX_ENTRY_FIELD_BYTES) {
                throw new IllegalArgumentException(
                        "snapshot value exceeds " + MAX_ENTRY_FIELD_BYTES + " bytes: " + v.length);
            }
            size += 4L + k.length + 4L + v.length;
        }
        if (size > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("snapshot too large to serialize: " + size + " bytes");
        }

        ByteBuffer buf = ByteBuffer.allocate((int) size);
        buf.putLong(snapshot.version()); // lead u64 = DATA sequence (which snapshot), not a format version
        buf.putInt(keys.size());
        for (int i = 0; i < keys.size(); i++) {
            byte[] k = keys.get(i);
            byte[] v = values.get(i);
            buf.putInt(k.length);
            buf.put(k);
            buf.putInt(v.length);
            buf.put(v);
        }
        return buf.array();
    }

    /**
     * Splits snapshot body bytes into {@link EdgeFrame.SnapshotChunk} payloads of at most
     * {@code chunkBytes} each, producing the chunk sequence the
     * {@code SNAPSHOT_BEGIN / chunks / SNAPSHOT_END} flow carries. An empty snapshot body
     * still yields chunks (the 8+4-byte header is one small chunk); zero-length input is
     * never produced by {@link #serialize}.
     *
     * @param body       the serialized snapshot bytes
     * @param chunkBytes the maximum chunk payload size (must be >= 1 and
     *                   <= {@link EdgeFrameCodec#MAX_SNAPSHOT_CHUNK_BYTES})
     * @return the ordered list of snapshot chunks
     */
    public static List<EdgeFrame.SnapshotChunk> chunk(byte[] body, int chunkBytes) {
        if (body == null) {
            throw new IllegalArgumentException("body must not be null");
        }
        if (chunkBytes < 1 || chunkBytes > EdgeFrameCodec.MAX_SNAPSHOT_CHUNK_BYTES) {
            throw new IllegalArgumentException(
                    "chunkBytes out of range [1, " + EdgeFrameCodec.MAX_SNAPSHOT_CHUNK_BYTES
                            + "]: " + chunkBytes);
        }
        List<EdgeFrame.SnapshotChunk> chunks = new ArrayList<>();
        int index = 0;
        for (int off = 0; off < body.length; off += chunkBytes) {
            int len = Math.min(chunkBytes, body.length - off);
            byte[] slice = new byte[len];
            System.arraycopy(body, off, slice, 0, len);
            chunks.add(new EdgeFrame.SnapshotChunk(index++, slice));
        }
        if (chunks.isEmpty()) {
            // Defensive: a zero-length body (never produced by serialize) still yields
            // one empty chunk so chunkCount/totalBytes accounting stays consistent.
            chunks.add(new EdgeFrame.SnapshotChunk(0, new byte[0]));
        }
        return chunks;
    }

    /**
     * Reassembles snapshot body bytes from an ordered chunk list (the driver-side /
     * edge-side counterpart to {@link #chunk}). Chunk indices must be the contiguous run
     * {@code 0..n-1} in order.
     *
     * @param chunks the ordered snapshot chunks
     * @return the reassembled snapshot body bytes
     * @throws IllegalArgumentException if the chunk indices are not the contiguous run 0..n-1
     */
    public static byte[] reassemble(List<EdgeFrame.SnapshotChunk> chunks) {
        if (chunks == null) {
            throw new IllegalArgumentException("chunks must not be null");
        }
        long total = 0;
        for (int i = 0; i < chunks.size(); i++) {
            EdgeFrame.SnapshotChunk c = chunks.get(i);
            if (c.index() != i) {
                throw new IllegalArgumentException(
                        "snapshot chunk out of order: expected index " + i + " got " + c.index());
            }
            total += c.bytesUnsafe().length;
        }
        if (total > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("reassembled snapshot too large: " + total);
        }
        byte[] out = new byte[(int) total];
        int off = 0;
        for (EdgeFrame.SnapshotChunk c : chunks) {
            byte[] b = c.bytesUnsafe();
            System.arraycopy(b, 0, out, off, b.length);
            off += b.length;
        }
        return out;
    }

    /**
     * Decodes snapshot body bytes back into a {@link ConfigSnapshot} - the inverse of
     * {@link #serialize} (used by the simulator's driver-side sink after reassembly, and
     * available to the edge). Each value is stamped with the snapshot's version (consistent
     * with {@code ConfigStateMachine.restoreSnapshot}, which stamps all restored values with
     * the restored sequence).
     *
     * @param body the snapshot body bytes
     * @return the decoded snapshot
     * @throws IllegalArgumentException on a truncated or out-of-bounds body
     */
    public static ConfigSnapshot deserialize(byte[] body) {
        if (body == null) {
            throw new IllegalArgumentException("body must not be null");
        }
        return decodeEntries(ByteBuffer.wrap(body));
    }

    /**
     * Appends the F7-2 trailer {@code [magic u32][payloadLen u32][tag u16 = 0x0002][valueLen u32 = 100][value]} to
     * a trailer-less {@link #serialize} body. The attestation's signature must already cover
     * {@code SHA-256(body)}.
     */
    public static byte[] appendBaseAttestation(byte[] body, ChainAttestation.BaseAttestation attestation) {
        if (body == null || attestation == null) {
            throw new IllegalArgumentException("body and attestation must not be null");
        }
        byte[] value = attestation.encodeValue();
        int tlvLen = 2 + 4 + value.length;
        long total = (long) body.length + 4 + 4 + tlvLen;
        if (total > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("snapshot too large to attest: " + total + " bytes");
        }
        return ByteBuffer.allocate((int) total)
                .put(body)
                .putInt(SNAPSHOT_TRAILER_MAGIC)
                .putInt(tlvLen)
                .putShort((short) ChainAttestation.BASE_ATTEST_TLV_TAG)
                .putInt(value.length)
                .put(value)
                .array();
    }

    /**
     * Appends the F7-2 trailer {@code [magic u32][payloadLen u32 = 14][tag u16 = 0x0003][valueLen u32 = 8]
     * [topologyEpoch u64]} to a trailer-less {@link #serialize} body.
     */
    public static byte[] appendTopologyEpoch(byte[] body, long topologyEpoch) {
        if (body == null) {
            throw new IllegalArgumentException("body must not be null");
        }
        if (topologyEpoch <= 0) {
            throw new IllegalArgumentException("topologyEpoch must be in [1, 2^63): " + topologyEpoch);
        }
        int tlvLen = 2 + 4 + 8;
        long total = (long) body.length + 4 + 4 + tlvLen;
        if (total > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("snapshot too large to carry a topology epoch: " + total + " bytes");
        }
        return ByteBuffer.allocate((int) total)
                .put(body)
                .putInt(SNAPSHOT_TRAILER_MAGIC)
                .putInt(tlvLen)
                .putShort((short) TOPOLOGY_EPOCH_TLV_TAG)
                .putInt(8)
                .putLong(topologyEpoch)
                .array();
    }

    /**
     * Decodes a body and its F7-2 trailer, using the three-way detection {@code magic => TLV} /
     * {@code exactly 8 bytes => legacy raw signing epoch} / {@code nothing => no trailer}. Unknown TLV tags are
     * skipped (F11-2). Any other trailing shape, a TLV that overruns its payload, a payload that does not end the
     * body, or a duplicated or malformed tag 0x0002 or 0x0003 throws {@link IllegalArgumentException}.
     */
    public static Parsed deserializeWithTrailer(byte[] body) {
        if (body == null) {
            throw new IllegalArgumentException("body must not be null");
        }
        ByteBuffer buf = ByteBuffer.wrap(body);
        ConfigSnapshot snapshot = decodeEntries(buf);
        int trailerStart = buf.position();
        int remaining = buf.remaining();
        if (remaining == 0) {
            return new Parsed(snapshot, trailerStart, TrailerForm.NONE, null, 0L);
        }
        if (remaining >= 8 && buf.getInt(trailerStart) == SNAPSHOT_TRAILER_MAGIC) {
            buf.getInt(); // magic
            long payloadLen = Integer.toUnsignedLong(buf.getInt());
            if (payloadLen != buf.remaining()) {
                throw new IllegalArgumentException("snapshot trailer payloadLen " + payloadLen
                        + " does not match the " + buf.remaining() + " trailing bytes");
            }
            return decodeTlvs(buf, snapshot, trailerStart);
        }
        if (remaining == 8) {
            return new Parsed(snapshot, trailerStart, TrailerForm.LEGACY_EPOCH, null, 0L); // ADR-0028 iter-1
        }
        throw new IllegalArgumentException("unrecognized snapshot trailer: " + remaining + " trailing bytes");
    }

    private static Parsed decodeTlvs(ByteBuffer buf, ConfigSnapshot snapshot, int trailerStart) {
        ChainAttestation.BaseAttestation attestation = null;
        long topologyEpoch = 0L;
        while (buf.hasRemaining()) {
            if (buf.remaining() < 6) {
                throw new IllegalArgumentException("truncated snapshot trailer TLV header");
            }
            int tag = Short.toUnsignedInt(buf.getShort());
            long len = Integer.toUnsignedLong(buf.getInt());
            if (len > buf.remaining()) {
                throw new IllegalArgumentException("snapshot trailer TLV 0x" + Integer.toHexString(tag)
                        + " length " + len + " overruns the " + buf.remaining() + " remaining bytes");
            }
            if (tag == ChainAttestation.BASE_ATTEST_TLV_TAG) {
                if (attestation != null) {
                    throw new IllegalArgumentException("duplicate base attestation TLV");
                }
                byte[] value = new byte[(int) len];
                buf.get(value);
                attestation = ChainAttestation.BaseAttestation.decodeValue(value);
            } else if (tag == TOPOLOGY_EPOCH_TLV_TAG) {
                if (topologyEpoch != 0L) {
                    throw new IllegalArgumentException("duplicate topology epoch TLV");
                }
                if (len != 8) {
                    throw new IllegalArgumentException("topology epoch TLV length " + len + " (expected 8)");
                }
                topologyEpoch = buf.getLong();
                if (topologyEpoch <= 0) {
                    throw new IllegalArgumentException("topology epoch TLV value out of [1, 2^63): " + topologyEpoch);
                }
            } else {
                buf.position(buf.position() + (int) len); // 0x0001 signing_epoch and unknown tags: skip
            }
        }
        return new Parsed(snapshot, trailerStart, TrailerForm.TLV, attestation, topologyEpoch);
    }

    private static ConfigSnapshot decodeEntries(ByteBuffer buf) {
        if (buf.remaining() < 12) {
            throw new IllegalArgumentException(
                    "snapshot body too short: " + buf.remaining() + " bytes (need >= 12)");
        }
        long version = buf.getLong();
        int entryCount = buf.getInt();
        if (entryCount < 0) {
            throw new IllegalArgumentException("snapshot entryCount negative: " + entryCount);
        }
        io.configd.store.HamtMap<String, VersionedValue> data = io.configd.store.HamtMap.empty();
        for (int i = 0; i < entryCount; i++) {
            int keyLen = readBoundedLen(buf, "key", i);
            byte[] keyBytes = new byte[keyLen];
            buf.get(keyBytes);
            String key = new String(keyBytes, StandardCharsets.UTF_8);
            int valLen = readBoundedLen(buf, "value", i);
            byte[] value = new byte[valLen];
            buf.get(value);
            // Stamp with the snapshot version (mirrors restoreSnapshot's restoredSequence).
            data = data.put(key, new VersionedValue(value, version, 0L));
        }
        return new ConfigSnapshot(data, version, 0L);
    }

    private static int readBoundedLen(ByteBuffer buf, String field, int entry) {
        if (buf.remaining() < 4) {
            throw new IllegalArgumentException(
                    "snapshot truncated reading " + field + " length at entry " + entry);
        }
        int len = buf.getInt();
        if (len < 0 || len > MAX_ENTRY_FIELD_BYTES) {
            throw new IllegalArgumentException(
                    "snapshot " + field + " length out of range at entry " + entry + ": " + len
                            + " (max " + MAX_ENTRY_FIELD_BYTES + ")");
        }
        if (buf.remaining() < len) {
            throw new IllegalArgumentException(
                    "snapshot truncated: expected " + len + " " + field + " bytes at entry "
                            + entry + ", only " + buf.remaining() + " remaining");
        }
        return len;
    }
}
