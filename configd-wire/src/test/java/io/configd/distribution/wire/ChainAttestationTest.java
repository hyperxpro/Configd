package io.configd.distribution.wire;

import io.configd.store.CommandCodec;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigMutation;
import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import io.configd.store.VersionedValue;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.Size;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Byte-exact contract of the RFC 02 W8-4a / W8-4b statements ({@link ChainAttestation}) and the F7-2 snapshot
 * trailer that carries the base attestation ({@link EdgeSnapshotCodec#appendBaseAttestation},
 * {@link EdgeSnapshotCodec#deserializeWithTrailer}). The layouts are frozen once shipped, so every field offset is
 * pinned here, and the legacy decode path is shown to be unaffected.
 */
class ChainAttestationTest {

    private static final byte[] SIG = filled(64, (byte) 0x5A);

    @Test
    void shardHintNonceIsMagicThenGidAndExactlyTheDeltaNonceLength() {
        byte[] nonce = ChainAttestation.shardHintNonce(0xFFFF_FFFE);
        assertEquals(ConfigDelta.NONCE_LEN, nonce.length);
        assertEquals("47494431fffffffe", HexFormat.of().formatHex(nonce));
        assertTrue(ChainAttestation.isShardHintNonce(nonce));
        assertEquals(0xFFFF_FFFE, ChainAttestation.shardHintGid(nonce));
    }

    @Test
    void aRandomOrEmptyNonceIsNotAShardHint() {
        assertFalse(ChainAttestation.isShardHintNonce(new byte[0]));
        assertFalse(ChainAttestation.isShardHintNonce(null));
        assertFalse(ChainAttestation.isShardHintNonce(HexFormat.of().parseHex("4749443200000000")));
        assertThrows(IllegalArgumentException.class,
                () -> ChainAttestation.shardHintGid(HexFormat.of().parseHex("0102030405060708")));
    }

    @Test
    void shardBoundPayloadLayoutIsPinned() {
        List<ConfigMutation> muts = List.of(new ConfigMutation.Put("/k", "v".getBytes(StandardCharsets.UTF_8)));
        ConfigDelta d = new ConfigDelta(6, 7, muts, null, 9, new byte[0]);
        byte[] p = ChainAttestation.shardBoundPayload(3, 1, 1234, d);
        byte[] domain = "configd/shard-delta/v1\0".getBytes(StandardCharsets.US_ASCII);
        byte[] batch = CommandCodec.encodeBatch(muts);
        ByteBuffer expect = ByteBuffer.allocate(domain.length + 4 + 40 + batch.length)
                .put(domain).putInt(3).putLong(1).putLong(1234).putLong(6).putLong(7).putLong(9).put(batch);
        assertArrayEquals(expect.array(), p);
        assertEquals('c', p[0], "domain-separated from a leader delta payload, whose first byte is BATCH 0x03");
        assertEquals(0x03, d.signingPayload()[0]);
    }

    @Test
    void shardBoundPayloadBindsEveryField() {
        List<ConfigMutation> muts = List.of(new ConfigMutation.Put("/k", "v".getBytes(StandardCharsets.UTF_8)));
        ConfigDelta d = new ConfigDelta(6, 7, muts, null, 9, new byte[0]);
        byte[] base = ChainAttestation.shardBoundPayload(3, 1, 1234, d);
        assertNotEquals(Arrays.toString(base), Arrays.toString(ChainAttestation.shardBoundPayload(4, 1, 1234, d)));
        assertNotEquals(Arrays.toString(base), Arrays.toString(ChainAttestation.shardBoundPayload(3, 2, 1234, d)));
        assertNotEquals(Arrays.toString(base), Arrays.toString(ChainAttestation.shardBoundPayload(3, 1, 1235, d)));
        assertNotEquals(Arrays.toString(base), Arrays.toString(ChainAttestation.shardBoundPayload(3, 1, 1234,
                new ConfigDelta(6, 7, muts, null, 10, new byte[0]))));
        assertNotEquals(Arrays.toString(base), Arrays.toString(ChainAttestation.shardBoundPayload(3, 1, 1234,
                new ConfigDelta(5, 7, muts, null, 9, new byte[0]))));
    }

    @Test
    void shardBoundDeltaKeepsPositionEpochAndMutationsAndReplacesSignatureAndNonce() {
        List<ConfigMutation> muts = List.of(new ConfigMutation.Delete("/k"));
        ConfigDelta leader = new ConfigDelta(1, 2, muts, filled(64, (byte) 1), 5, filled(8, (byte) 7));
        ConfigDelta bound = ChainAttestation.shardBound(2, leader, SIG);
        assertEquals(1, bound.fromVersion());
        assertEquals(2, bound.toVersion());
        assertEquals(5, bound.epoch());
        assertEquals(muts, bound.mutations());
        assertArrayEquals(SIG, bound.signature());
        assertArrayEquals(ChainAttestation.shardHintNonce(2), bound.nonce());
    }

    @Test
    void baseAttestationValueLayoutIsPinnedAndRoundTrips() {
        ChainAttestation.BaseAttestation a = new ChainAttestation.BaseAttestation(7, 1, 42, 41, 99, SIG);
        byte[] v = a.encodeValue();
        assertEquals(ChainAttestation.BASE_ATTEST_VALUE_LEN, v.length);
        assertEquals(100, v.length);
        assertEquals("00000007" + "0000000000000001" + "000000000000002a" + "0000000000000029"
                + "0000000000000063" + "5a".repeat(64), HexFormat.of().formatHex(v));
        assertEquals(a, ChainAttestation.BaseAttestation.decodeValue(v));
    }

    @Test
    void baseAttestationSigningPayloadLayoutIsPinned() {
        byte[] digest = filled(32, (byte) 0xD1);
        byte[] p = ChainAttestation.BaseAttestation.signingPayload(7, 1, 42, 41, 99, digest);
        byte[] domain = "configd/base-attest/v1\0".getBytes(StandardCharsets.US_ASCII);
        ByteBuffer expect = ByteBuffer.allocate(domain.length + 4 + 32 + 32)
                .put(domain).putInt(7).putLong(1).putLong(42).putLong(41).putLong(99).put(digest);
        assertArrayEquals(expect.array(), p);
        assertThrows(IllegalArgumentException.class,
                () -> ChainAttestation.BaseAttestation.signingPayload(7, 1, 42, 41, 99, new byte[31]));
    }

    @Test
    void baseAttestationRejectsOutOfRangeFields() {
        assertThrows(IllegalArgumentException.class, () -> new ChainAttestation.BaseAttestation(0, 0, 1, 1, 1, SIG));
        assertThrows(IllegalArgumentException.class, () -> new ChainAttestation.BaseAttestation(0, 1, -1, 1, 1, SIG));
        assertThrows(IllegalArgumentException.class, () -> new ChainAttestation.BaseAttestation(0, 1, 1, -1, 1, SIG));
        assertThrows(IllegalArgumentException.class, () -> new ChainAttestation.BaseAttestation(0, 1, 1, 1, -1, SIG));
        assertThrows(IllegalArgumentException.class,
                () -> new ChainAttestation.BaseAttestation(0, 1, 1, 1, 1, new byte[63]));
        assertThrows(IllegalArgumentException.class,
                () -> ChainAttestation.BaseAttestation.decodeValue(new byte[99]));
    }

    @Test
    void everyDomainIsNulTerminatedAndNoneIsAPrefixOfAnother() {
        List<String> domains = List.of(ChainAttestation.BASE_ATTEST_DOMAIN, ChainAttestation.SHARD_DELTA_DOMAIN,
                ChainAttestation.SHARD_PROGRESS_DOMAIN, ChainAttestation.WATCH_COVERAGE_DOMAIN);
        for (String d : domains) {
            assertEquals('\0', d.charAt(d.length() - 1), d);
            for (String other : domains) {
                if (!d.equals(other)) {
                    assertFalse(other.startsWith(d), d + " is a prefix of " + other);
                }
            }
        }
    }

    @Test
    void signedProgressLayoutIsPinnedAndRoundTrips() {
        ChainAttestation.SignedProgress p = new ChainAttestation.SignedProgress(42, 41, 99, SIG);
        byte[] v = p.encodeValue();
        assertEquals(ChainAttestation.PROGRESS_VALUE_LEN, v.length);
        assertEquals(88, v.length);
        assertEquals("000000000000002a" + "0000000000000029" + "0000000000000063" + "5a".repeat(64),
                HexFormat.of().formatHex(v));
        assertEquals(p, ChainAttestation.SignedProgress.decodeValue(v));
        assertThrows(IllegalArgumentException.class, () -> ChainAttestation.SignedProgress.decodeValue(new byte[87]));
        assertThrows(IllegalArgumentException.class, () -> new ChainAttestation.SignedProgress(-1, 0, 0, SIG));
        assertEquals(Integer.MAX_VALUE, ChainAttestation.PROGRESS_CHUNK_INDEX);
    }

    @Test
    void signedProgressPayloadLayoutIsPinnedAndBindsTheClientNonce() {
        byte[] p = ChainAttestation.SignedProgress.signingPayload(7, 1, 42, 41, 99, 0x0123456789ABCDEFL);
        byte[] domain = "configd/shard-progress/v1\0".getBytes(StandardCharsets.US_ASCII);
        ByteBuffer expect = ByteBuffer.allocate(domain.length + 4 + 40)
                .put(domain).putInt(7).putLong(1).putLong(42).putLong(41).putLong(99).putLong(0x0123456789ABCDEFL);
        assertArrayEquals(expect.array(), p);
        assertNotEquals(Arrays.toString(p), Arrays.toString(
                ChainAttestation.SignedProgress.signingPayload(7, 1, 42, 41, 99, 0x0123456789ABCDEEL)));
    }

    @Test
    void signedCoverageLayoutIsPinnedAndRoundTrips() {
        ChainAttestation.SignedCoverage c = new ChainAttestation.SignedCoverage(new int[]{0, 2, 0x80000000}, SIG);
        byte[] v = c.encodeValue();
        assertEquals(4 + 12 + 64, v.length);
        assertEquals("00000003" + "00000000" + "00000002" + "80000000" + "5a".repeat(64), HexFormat.of().formatHex(v));
        assertEquals(c, ChainAttestation.SignedCoverage.decodeValue(v));
        assertEquals(Integer.MAX_VALUE - 1, ChainAttestation.COVERAGE_CHUNK_INDEX);
        assertEquals(0, ChainAttestation.COVERAGE_CHUNK_GID);
    }

    @Test
    void signedCoverageRejectsAnythingButOneCanonicalSet() {
        // unordered, duplicate, empty, and a count that disagrees with the length (either way)
        assertThrows(IllegalArgumentException.class, () -> new ChainAttestation.SignedCoverage(new int[]{2, 1}, SIG));
        assertThrows(IllegalArgumentException.class, () -> new ChainAttestation.SignedCoverage(new int[]{1, 1}, SIG));
        assertThrows(IllegalArgumentException.class, () -> new ChainAttestation.SignedCoverage(new int[0], SIG));
        assertThrows(IllegalArgumentException.class,
                () -> new ChainAttestation.SignedCoverage(new int[]{0x80000000, 1}, SIG), "unsigned order");
        byte[] v = new ChainAttestation.SignedCoverage(new int[]{0, 1}, SIG).encodeValue();
        byte[] more = v.clone();
        more[3] = 3;
        assertThrows(IllegalArgumentException.class, () -> ChainAttestation.SignedCoverage.decodeValue(more));
        byte[] fewer = v.clone();
        fewer[3] = 1;
        assertThrows(IllegalArgumentException.class, () -> ChainAttestation.SignedCoverage.decodeValue(fewer));
        byte[] huge = v.clone();
        huge[0] = (byte) 0xFF;
        assertThrows(IllegalArgumentException.class, () -> ChainAttestation.SignedCoverage.decodeValue(huge));
        assertThrows(IllegalArgumentException.class, () -> ChainAttestation.SignedCoverage.decodeValue(new byte[67]));
    }

    @Test
    void signedCoveragePayloadLayoutIsPinnedAndBindsEpochSetAndNonce() {
        byte[] p = ChainAttestation.SignedCoverage.signingPayload(1, new int[]{0, 1}, 0x0123456789ABCDEFL);
        byte[] domain = "configd/watch-coverage/v1\0".getBytes(StandardCharsets.US_ASCII);
        ByteBuffer expect = ByteBuffer.allocate(domain.length + 8 + 4 + 8 + 8)
                .put(domain).putLong(1).putInt(2).putInt(0).putInt(1).putLong(0x0123456789ABCDEFL);
        assertArrayEquals(expect.array(), p);
        String base = Arrays.toString(p);
        assertNotEquals(base, Arrays.toString(
                ChainAttestation.SignedCoverage.signingPayload(2, new int[]{0, 1}, 0x0123456789ABCDEFL)));
        assertNotEquals(base, Arrays.toString(
                ChainAttestation.SignedCoverage.signingPayload(1, new int[]{1}, 0x0123456789ABCDEFL)));
        assertNotEquals(base, Arrays.toString(
                ChainAttestation.SignedCoverage.signingPayload(1, new int[]{0, 1}, 0x0123456789ABCDEEL)));
    }

    @Test
    void trailerFormIsReported() {
        byte[] body = EdgeSnapshotCodec.serialize(snapshot(9, "/a", "1"));
        assertEquals(EdgeSnapshotCodec.TrailerForm.NONE, EdgeSnapshotCodec.deserializeWithTrailer(body).form());
        assertEquals(EdgeSnapshotCodec.TrailerForm.LEGACY_EPOCH, EdgeSnapshotCodec.deserializeWithTrailer(
                ByteBuffer.allocate(body.length + 8).put(body).putLong(5).array()).form());
        assertEquals(EdgeSnapshotCodec.TrailerForm.TLV, EdgeSnapshotCodec.deserializeWithTrailer(
                EdgeSnapshotCodec.appendBaseAttestation(body,
                        new ChainAttestation.BaseAttestation(0, 1, 9, 0, 0, SIG))).form());
    }

    @Test
    void appendedTrailerIsTheF72FormAndParsesBack() {
        byte[] body = EdgeSnapshotCodec.serialize(snapshot(42, "/a", "1", "/b", "2"));
        ChainAttestation.BaseAttestation a = new ChainAttestation.BaseAttestation(0, 1, 42, 3, 5, SIG);
        byte[] full = EdgeSnapshotCodec.appendBaseAttestation(body, a);
        assertEquals(body.length + 4 + 4 + 2 + 4 + 100, full.length);
        assertArrayEquals(body, Arrays.copyOf(full, body.length), "the attested prefix is the untouched body");
        ByteBuffer t = ByteBuffer.wrap(full, body.length, full.length - body.length);
        assertEquals(EdgeSnapshotCodec.SNAPSHOT_TRAILER_MAGIC, t.getInt());
        assertEquals(106, t.getInt());
        assertEquals(0x0002, t.getShort());
        assertEquals(100, t.getInt());

        EdgeSnapshotCodec.Parsed parsed = EdgeSnapshotCodec.deserializeWithTrailer(full);
        assertEquals(body.length, parsed.trailerStart());
        assertEquals(a, parsed.baseAttestation());
        assertEquals(42, parsed.snapshot().version());
        assertEquals(2, parsed.snapshot().size());
    }

    @Test
    void legacyDeserializeIgnoresTheTrailerExactlyAsBefore() {
        byte[] body = EdgeSnapshotCodec.serialize(snapshot(9, "/a", "1"));
        byte[] full = EdgeSnapshotCodec.appendBaseAttestation(body,
                new ChainAttestation.BaseAttestation(0, 1, 9, 0, 0, SIG));
        ConfigSnapshot legacy = EdgeSnapshotCodec.deserialize(full);
        ConfigSnapshot plain = EdgeSnapshotCodec.deserialize(body);
        assertEquals(plain.version(), legacy.version());
        assertArrayEquals(plain.get("/a"), legacy.get("/a"));
    }

    @Test
    void threeWayTrailerDetection() {
        byte[] body = EdgeSnapshotCodec.serialize(snapshot(9, "/a", "1"));
        assertNull(EdgeSnapshotCodec.deserializeWithTrailer(body).baseAttestation(), "no trailer");

        byte[] legacyEpoch = ByteBuffer.allocate(body.length + 8).put(body).putLong(77).array();
        EdgeSnapshotCodec.Parsed p = EdgeSnapshotCodec.deserializeWithTrailer(legacyEpoch);
        assertNull(p.baseAttestation(), "the ADR-0028 iter-1 raw epoch long carries no attestation");
        assertEquals(body.length, p.trailerStart());

        byte[] seven = Arrays.copyOf(legacyEpoch, legacyEpoch.length - 1);
        assertThrows(IllegalArgumentException.class, () -> EdgeSnapshotCodec.deserializeWithTrailer(seven));
    }

    @Test
    void unknownAndSigningEpochTagsAreSkipped() {
        byte[] body = EdgeSnapshotCodec.serialize(snapshot(9, "/a", "1"));
        byte[] value = new ChainAttestation.BaseAttestation(0, 1, 9, 0, 0, SIG).encodeValue();
        ByteBuffer t = ByteBuffer.allocate(body.length + 8 + (6 + 8) + (6 + 3) + (6 + 100)).put(body)
                .putInt(EdgeSnapshotCodec.SNAPSHOT_TRAILER_MAGIC).putInt((6 + 8) + (6 + 3) + (6 + 100))
                .putShort((short) 0x0001).putInt(8).putLong(5)
                .putShort((short) 0x7777).putInt(3).put(new byte[]{1, 2, 3})
                .putShort((short) 0x0002).putInt(100).put(value);
        EdgeSnapshotCodec.Parsed p = EdgeSnapshotCodec.deserializeWithTrailer(t.array());
        assertEquals(9, p.baseAttestation().snapshotSeq());
    }

    @Test
    void malformedTrailersAreRejected() {
        byte[] body = EdgeSnapshotCodec.serialize(snapshot(9, "/a", "1"));
        byte[] value = new ChainAttestation.BaseAttestation(0, 1, 9, 0, 0, SIG).encodeValue();
        // payloadLen disagrees with the trailing bytes
        assertThrows(IllegalArgumentException.class, () -> EdgeSnapshotCodec.deserializeWithTrailer(
                ByteBuffer.allocate(body.length + 8 + 106).put(body).putInt(EdgeSnapshotCodec.SNAPSHOT_TRAILER_MAGIC)
                        .putInt(105).putShort((short) 2).putInt(100).put(value).array()));
        // a TLV whose length overruns the payload
        assertThrows(IllegalArgumentException.class, () -> EdgeSnapshotCodec.deserializeWithTrailer(
                ByteBuffer.allocate(body.length + 8 + 6).put(body).putInt(EdgeSnapshotCodec.SNAPSHOT_TRAILER_MAGIC)
                        .putInt(6).putShort((short) 9).putInt(1).array()));
        // a truncated TLV header
        assertThrows(IllegalArgumentException.class, () -> EdgeSnapshotCodec.deserializeWithTrailer(
                ByteBuffer.allocate(body.length + 8 + 5).put(body).putInt(EdgeSnapshotCodec.SNAPSHOT_TRAILER_MAGIC)
                        .putInt(5).put(new byte[5]).array()));
        // a duplicated attestation
        assertThrows(IllegalArgumentException.class, () -> EdgeSnapshotCodec.deserializeWithTrailer(
                ByteBuffer.allocate(body.length + 8 + 212).put(body).putInt(EdgeSnapshotCodec.SNAPSHOT_TRAILER_MAGIC)
                        .putInt(212).putShort((short) 2).putInt(100).put(value)
                        .putShort((short) 2).putInt(100).put(value).array()));
        // an attestation of the wrong length
        assertThrows(IllegalArgumentException.class, () -> EdgeSnapshotCodec.deserializeWithTrailer(
                ByteBuffer.allocate(body.length + 8 + 105).put(body).putInt(EdgeSnapshotCodec.SNAPSHOT_TRAILER_MAGIC)
                        .putInt(105).putShort((short) 2).putInt(99).put(value, 0, 99).array()));
    }

    /** Arbitrary trailing bytes after a valid body: either parsed or an IllegalArgumentException, nothing else. */
    @Property(tries = 400)
    void arbitraryTrailersFailOnlyWithIllegalArgument(@ForAll @Size(max = 160) byte[] trailer,
                                                      @ForAll boolean withMagic) {
        byte[] body = EdgeSnapshotCodec.serialize(snapshot(3, "/x", "y"));
        ByteBuffer b = ByteBuffer.allocate(body.length + trailer.length + (withMagic ? 8 : 0)).put(body);
        if (withMagic) {
            b.putInt(EdgeSnapshotCodec.SNAPSHOT_TRAILER_MAGIC).putInt(trailer.length);
        }
        b.put(trailer);
        try {
            EdgeSnapshotCodec.deserializeWithTrailer(b.array());
        } catch (IllegalArgumentException expected) {
            // fine: rejected with the codec's one failure type
        }
    }

    private static ConfigSnapshot snapshot(long seq, String... kv) {
        HamtMap<String, VersionedValue> data = HamtMap.empty();
        for (int i = 0; i < kv.length; i += 2) {
            data = data.put(kv[i], new VersionedValue(kv[i + 1].getBytes(StandardCharsets.UTF_8), seq, 0L));
        }
        return new ConfigSnapshot(data, seq, 0L);
    }

    private static byte[] filled(int n, byte b) {
        byte[] a = new byte[n];
        Arrays.fill(a, b);
        return a;
    }
}
