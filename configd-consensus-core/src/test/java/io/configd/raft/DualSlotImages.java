package io.configd.raft;

import java.nio.ByteBuffer;

/**
 * Hand-crafts and inspects the frozen dual-slot container shared by {@link AnchorFile},
 * {@link NodeAnchorFile} and {@link KeyringFile}: an 8-byte header {@code [magic:4][fileVersion:1]
 * [flags:1][reserved:2]} followed by two fixed-stride slots, each {@code [recordLen:4][envelope]}
 * zero-padded to the stride. Lets a test lay down exactly the hostile bytes a reader must refuse,
 * independent of the writer under test.
 */
final class DualSlotImages {

    private DualSlotImages() {
    }

    static byte[] header(int magic) {
        return header(magic, AnchorFile.FILE_VERSION, 0, 0);
    }

    static byte[] header(int magic, int fileVersion, int flags, int reserved) {
        return ByteBuffer.allocate(AnchorFile.CONTAINER_HEADER_SIZE)
                .putInt(magic)
                .put((byte) fileVersion)
                .put((byte) flags)
                .putShort((short) reserved)
                .array();
    }

    /** A full image; a {@code null} envelope leaves that slot zero-filled (recordLen 0). */
    static byte[] image(int magic, int slotStride, byte[] slot0Env, byte[] slot1Env) {
        byte[] image = new byte[AnchorFile.CONTAINER_HEADER_SIZE + 2 * slotStride];
        System.arraycopy(header(magic), 0, image, 0, AnchorFile.CONTAINER_HEADER_SIZE);
        if (slot0Env != null) {
            putSlot(image, AnchorFile.CONTAINER_HEADER_SIZE, slotStride, slot0Env);
        }
        if (slot1Env != null) {
            putSlot(image, AnchorFile.CONTAINER_HEADER_SIZE + slotStride, slotStride, slot1Env);
        }
        return image;
    }

    static void putSlot(byte[] image, int slotOffset, int slotStride, byte[] env) {
        ByteBuffer.wrap(image, slotOffset, slotStride).putInt(env.length).put(env);
    }

    static void putRecordLen(byte[] image, int slotOffset, int recordLen) {
        ByteBuffer.wrap(image, slotOffset, 4).putInt(recordLen);
    }

    /** The length-prefixed envelope stored in the slot at {@code slotOffset}. */
    static byte[] slotEnvelope(byte[] image, int slotOffset) {
        ByteBuffer buf = ByteBuffer.wrap(image, slotOffset, image.length - slotOffset);
        byte[] env = new byte[buf.getInt()];
        buf.get(env);
        return env;
    }

    static CrashModelAnchorIO.Disk diskOf(byte[] image) {
        CrashModelAnchorIO.Disk disk = new CrashModelAnchorIO.Disk();
        disk.image = image;
        return disk;
    }
}
