package io.configd.raft;

import io.configd.common.Storage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for the two {@link AnchorIO} backends below the dual-slot writers: {@link FileAnchorIO}
 * (the production {@code pwrite}/{@code fdatasync} file) and {@link StorageAnchorIO} (the self-durable
 * {@code Storage} value whose durability point is {@code sync()}). Covers absence, the one-time
 * preallocated create, in-place slot overwrite through a fresh or recovered handle, and close safety.
 */
class AnchorIOBackendTest {

    private static byte[] image(int fill) {
        byte[] image = new byte[AnchorFile.FILE_SIZE];
        Arrays.fill(image, (byte) fill);
        return image;
    }

    private static byte[] slot(int fill) {
        byte[] slot = new byte[AnchorFile.SLOT_STRIDE];
        Arrays.fill(slot, (byte) fill);
        return slot;
    }

    private static byte[] expectedAfterSlot1Write(byte[] base, byte[] slot) {
        byte[] expected = base.clone();
        System.arraycopy(slot, 0, expected, AnchorFile.SLOT1_OFFSET, slot.length);
        return expected;
    }

    @Test
    void fileBackend_absentFileReadsAsNull(@TempDir Path dir) {
        FileAnchorIO io = new FileAnchorIO(dir);
        assertFalse(io.exists());
        assertNull(io.readImage(), "an absent anchor must read as null (the FRESH signal), never throw");
    }

    @Test
    void fileBackend_closeWithoutAnOpenChannelIsANoOp(@TempDir Path dir) {
        FileAnchorIO io = new FileAnchorIO(dir);
        io.close();
        io.close();
        assertFalse(io.exists());
    }

    @Test
    void fileBackend_aFreshHandleOverAnExistingFileOverwritesInPlace(@TempDir Path dir) {
        byte[] base = image(0x11);
        FileAnchorIO creator = new FileAnchorIO(dir);
        creator.createPreallocated(base);
        creator.close();

        FileAnchorIO reopened = new FileAnchorIO(dir);
        reopened.writeAt(AnchorFile.SLOT1_OFFSET, slot(0x22));
        reopened.sync();
        reopened.close();

        assertArrayEquals(expectedAfterSlot1Write(base, slot(0x22)), new FileAnchorIO(dir).readImage());
    }

    @Test
    void fileBackend_customNameIsTheFileWritten(@TempDir Path dir) throws Exception {
        FileAnchorIO io = new FileAnchorIO(dir, "node-anchor");
        io.createPreallocated(image(0x01));
        io.close();
        assertTrue(Files.exists(dir.resolve("node-anchor")));
        assertFalse(Files.exists(dir.resolve(FileAnchorIO.ANCHOR_FILE_NAME)));
    }

    @Test
    void fileBackend_createRefusesAPreExistingFile(@TempDir Path dir) {
        FileAnchorIO io = new FileAnchorIO(dir);
        io.createPreallocated(image(0x01));
        io.close();
        assertThrows(UncheckedIOException.class, () -> new FileAnchorIO(dir).createPreallocated(image(0x02)));
    }

    /**
     * An interrupt closes the cached channel ({@code ClosedByInterruptException}); the next write must
     * reopen it rather than keep failing on a dead handle, or one interrupt bricks the anchor.
     */
    @Test
    void fileBackend_channelClosedByAnInterruptIsReopened(@TempDir Path dir) {
        byte[] base = image(0x33);
        FileAnchorIO io = new FileAnchorIO(dir);
        io.createPreallocated(base);
        try {
            Thread.currentThread().interrupt();
            assertThrows(UncheckedIOException.class, () -> io.writeAt(AnchorFile.SLOT1_OFFSET, slot(0x44)));
        } finally {
            Thread.interrupted();
        }

        io.writeAt(AnchorFile.SLOT1_OFFSET, slot(0x55));
        io.sync();
        io.close();
        assertArrayEquals(expectedAfterSlot1Write(base, slot(0x55)), new FileAnchorIO(dir).readImage());
    }

    @Test
    void storageBackend_createIsDurableBeforeAnySync() {
        Storage storage = Storage.inMemory();
        byte[] base = image(0x66);
        new StorageAnchorIO(storage).createPreallocated(base);

        StorageAnchorIO rebooted = new StorageAnchorIO(storage);
        assertTrue(rebooted.exists());
        assertArrayEquals(base, rebooted.readImage());
    }

    @Test
    void storageBackend_writeIsNotDurableUntilSync() {
        Storage storage = Storage.inMemory();
        byte[] base = image(0x10);
        StorageAnchorIO io = new StorageAnchorIO(storage);
        io.createPreallocated(base);

        io.writeAt(AnchorFile.SLOT1_OFFSET, slot(0x20));
        assertArrayEquals(base, io.readImage(), "an un-synced slot write is not visible to a restart");
        io.sync();
        assertArrayEquals(expectedAfterSlot1Write(base, slot(0x20)), io.readImage());
    }

    @Test
    void storageBackend_writeWithNoImageAtAllGrowsAWorkingImage() {
        Storage storage = Storage.inMemory();
        StorageAnchorIO io = new StorageAnchorIO(storage);
        assertFalse(io.exists());

        io.writeAt(8, new byte[] {1, 2, 3, 4});
        io.sync();
        assertArrayEquals(new byte[] {0, 0, 0, 0, 0, 0, 0, 0, 1, 2, 3, 4}, storage.get(StorageAnchorIO.ANCHOR_KEY));
    }

    /** A handle opened before the image existed must overlay its write on the durable image, not replace it. */
    @Test
    void storageBackend_writeOverlaysAnImageCreatedAfterTheHandleOpened() {
        Storage storage = Storage.inMemory();
        StorageAnchorIO early = new StorageAnchorIO(storage);
        byte[] base = image(0x77);
        new StorageAnchorIO(storage).createPreallocated(base);

        early.writeAt(AnchorFile.SLOT1_OFFSET, slot(0x01));
        early.sync();
        byte[] durable = storage.get(StorageAnchorIO.ANCHOR_KEY);
        assertEquals(AnchorFile.FILE_SIZE, durable.length);
        assertArrayEquals(expectedAfterSlot1Write(base, slot(0x01)), durable);
    }

    @Test
    void storageBackend_syncWithNothingWrittenPublishesNothing() {
        Storage storage = Storage.inMemory();
        StorageAnchorIO io = new StorageAnchorIO(storage);
        io.sync();
        io.close();
        assertNull(storage.get(StorageAnchorIO.ANCHOR_KEY));
    }
}
