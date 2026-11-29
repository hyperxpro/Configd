package io.configd.distribution.wire;

import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import io.configd.store.VersionedValue;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** RFC 06 F7-2 TLV 0x0003 (the topology epoch a subscription is served at) and the skip-unknown rule around it. */
class EdgeSnapshotTopologyEpochTlvTest {

    private static byte[] body() {
        HamtMap<String, VersionedValue> data = HamtMap.<String, VersionedValue>empty()
                .put("/a", new VersionedValue("1".getBytes(StandardCharsets.UTF_8), 3, 0L));
        return EdgeSnapshotCodec.serialize(new ConfigSnapshot(data, 3, 0L));
    }

    @Test
    void theTrailerLayoutIsMagicLengthTagLengthEpoch() {
        byte[] plain = body();
        byte[] named = EdgeSnapshotCodec.appendTopologyEpoch(plain, 2L);
        byte[] trailer = java.util.Arrays.copyOfRange(named, plain.length, named.length);
        assertEquals("c0fd7a11" + "0000000e" + "0003" + "00000008" + "0000000000000002",
                HexFormat.of().formatHex(trailer));

        EdgeSnapshotCodec.Parsed parsed = EdgeSnapshotCodec.deserializeWithTrailer(named);
        assertEquals(2L, parsed.topologyEpoch());
        assertEquals(EdgeSnapshotCodec.TrailerForm.TLV, parsed.form());
        assertEquals(plain.length, parsed.trailerStart());
        assertNull(parsed.baseAttestation());
        assertArrayEquals(EdgeSnapshotCodec.serialize(EdgeSnapshotCodec.deserialize(named)), plain,
                "the legacy decoder ignores the trailer");
    }

    @Test
    void aBodyWithoutTheTagNamesNoEpoch() {
        assertEquals(0L, EdgeSnapshotCodec.deserializeWithTrailer(body()).topologyEpoch());
    }

    @Test
    void malformedEpochTlvsAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> EdgeSnapshotCodec.appendTopologyEpoch(body(), 0L));
        assertThrows(IllegalArgumentException.class, () -> EdgeSnapshotCodec.deserializeWithTrailer(
                withTrailer(tlv(0x0003, ByteBuffer.allocate(4).putInt(2).array()))), "wrong length");
        assertThrows(IllegalArgumentException.class, () -> EdgeSnapshotCodec.deserializeWithTrailer(
                withTrailer(tlv(0x0003, ByteBuffer.allocate(8).putLong(0L).array()))), "epoch 0 is illegal");
        assertThrows(IllegalArgumentException.class, () -> EdgeSnapshotCodec.deserializeWithTrailer(
                withTrailer(tlv(0x0003, ByteBuffer.allocate(8).putLong(-1L).array()))), "high bit is illegal");
        byte[] one = tlv(0x0003, ByteBuffer.allocate(8).putLong(2L).array());
        assertThrows(IllegalArgumentException.class, () -> EdgeSnapshotCodec.deserializeWithTrailer(
                withTrailer(concat(one, one))), "duplicate");
    }

    @Test
    void unknownTagsAroundTheEpochAreSkipped() {
        byte[] records = concat(tlv(0x0007, new byte[]{1, 2, 3}),
                tlv(0x0003, ByteBuffer.allocate(8).putLong(5L).array()), tlv(0x0001, new byte[8]));
        assertEquals(5L, EdgeSnapshotCodec.deserializeWithTrailer(withTrailer(records)).topologyEpoch());
    }

    private static byte[] tlv(int tag, byte[] value) {
        return ByteBuffer.allocate(6 + value.length).putShort((short) tag).putInt(value.length).put(value).array();
    }

    private static byte[] withTrailer(byte[] records) {
        byte[] b = body();
        return ByteBuffer.allocate(b.length + 8 + records.length).put(b)
                .putInt(EdgeSnapshotCodec.SNAPSHOT_TRAILER_MAGIC).putInt(records.length).put(records).array();
    }

    private static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) {
            n += p.length;
        }
        ByteBuffer b = ByteBuffer.allocate(n);
        for (byte[] p : parts) {
            b.put(p);
        }
        return b.array();
    }
}
