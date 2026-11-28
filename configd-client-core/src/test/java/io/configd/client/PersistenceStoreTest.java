package io.configd.client;

import io.configd.distribution.wire.WatchCursor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The durable resume stores must survive a "restart" (a fresh instance over the same directory) and fail open
 * (demote to a fresh start) on a corrupt / torn record, never trusting garbage.
 */
class PersistenceStoreTest {

    @Test
    void fileEpochStoreRoundTripsAndSurvivesRestart(@TempDir Path dir) {
        new FileEpochStore(dir).save(42L);
        assertEquals(42L, new FileEpochStore(dir).load(), "a fresh instance reads the persisted high-water");
    }

    @Test
    void fileEpochStoreFailsClosedOnADamagedFileNeverReadingItAsZero(@TempDir Path dir) throws Exception {
        FileEpochStore store = new FileEpochStore(dir);
        store.save(10L);
        assertEquals(10L, store.load());
        // A lost replay floor read as 0 silently reopens the replay window; writes are durable now, so a damaged
        // file is tampering or media failure and is refused (shard 0, another shard, and a per-watch file alike).
        Files.write(dir.resolve(FileEpochStore.EPOCH_LOCK_FILENAME), new byte[]{1, 2, 3});
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> new FileEpochStore(dir).load());
        Files.write(dir.resolve(FileEpochStore.EPOCH_LOCK_FILENAME), new byte[0]);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> new FileEpochStore(dir).load());
        new FileEpochStore(dir).save(2, 4L);
        Files.write(dir.resolve(FileEpochStore.fileNameFor(2)), new byte[12]); // CRC mismatch
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> new FileEpochStore(dir).load(2));
        new FileEpochStore(dir).save("w", 0, 4L);
        Files.write(dir.resolve(FileEpochStore.fileNameFor("w", 0)), new byte[]{9});
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> new FileEpochStore(dir).load("w", 0));
    }

    @Test
    void aValidZeroHighWaterIsNotMistakenForDamage(@TempDir Path dir) throws Exception {
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(12).putLong(0L);
        java.util.zip.CRC32C crc = new java.util.zip.CRC32C();
        crc.update(b.array(), 0, 8);
        Files.write(dir.resolve(FileEpochStore.fileNameFor(3)), b.putInt((int) crc.getValue()).array());
        assertEquals(0L, new FileEpochStore(dir).load(3));
    }

    @Test
    void missingEpochSidecarReadsAsZero(@TempDir Path dir) {
        assertEquals(0L, new FileEpochStore(dir).load());
    }

    @Test
    void fileCursorStoreRoundTripsVectorCursor(@TempDir Path dir) {
        FileCursorStore store = new FileCursorStore(dir);
        WatchCursor cursor = WatchCursor.of(0, 7L);
        store.save("sub:full", cursor);

        Optional<WatchCursor> loaded = new FileCursorStore(dir).load("sub:full");
        assertTrue(loaded.isPresent());
        assertEquals(7L, loaded.get().components().get(0).s());
        assertEquals(WatchCursor.INITIAL_TOPOLOGY_EPOCH, loaded.get().topologyEpoch());
    }

    @Test
    void fileCursorStoreFailsOpenOnCorruption(@TempDir Path dir) throws Exception {
        FileCursorStore store = new FileCursorStore(dir);
        store.save("sub:full", WatchCursor.of(0, 3L));
        try (var files = Files.list(dir)) {
            for (Path p : files.toList()) {
                Files.write(p, new byte[]{9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9});
            }
        }
        assertTrue(new FileCursorStore(dir).load("sub:full").isEmpty(), "corrupt cursor reads as absent");
    }

    @Test
    void missingCursorReadsAsEmpty(@TempDir Path dir) {
        assertTrue(new FileCursorStore(dir).load("nope").isEmpty());
    }

    @Test
    void fileEpochStoreNeverLowersTheStoredHighWater(@TempDir Path dir) {
        FileEpochStore store = new FileEpochStore(dir);
        store.save(9L);
        store.save(4L);
        assertEquals(9L, new FileEpochStore(dir).load(), "a later, lower save must not roll the high-water back");
        new FileEpochStore(dir).save(3L); // a second instance (another verifier) persisting out of order
        assertEquals(9L, new FileEpochStore(dir).load());
        store.save(10L);
        assertEquals(10L, new FileEpochStore(dir).load());
    }

    @Test
    void fileEpochStoreKeepsTheHistoricalShardZeroLayoutAndOneFilePerShard(@TempDir Path dir) throws Exception {
        FileEpochStore store = new FileEpochStore(dir);
        store.save(0, 0x0102L);
        store.save(5, 77L);
        // shard 0: exactly the 12-byte [8B epoch][4B CRC32C(epoch)] the file always had
        byte[] gid0 = Files.readAllBytes(dir.resolve("epoch.lock"));
        java.util.zip.CRC32C crc = new java.util.zip.CRC32C();
        crc.update(gid0, 0, 8);
        assertEquals(12, gid0.length);
        assertEquals(0x0102L, java.nio.ByteBuffer.wrap(gid0).getLong());
        assertEquals((int) crc.getValue(), java.nio.ByteBuffer.wrap(gid0, 8, 4).getInt());
        assertEquals(12, Files.size(dir.resolve("epoch-5.lock")));
        assertEquals(77L, new FileEpochStore(dir).load(5));
        assertEquals(0x0102L, new FileEpochStore(dir).load(0));
        assertEquals(0L, new FileEpochStore(dir).load(6));
        assertEquals("epoch-4294967295.lock", FileEpochStore.fileNameFor(-1), "gid is unsigned in the file name");
    }

    @Test
    void durableWritesLeaveNoTempFilesBehind(@TempDir Path dir) throws Exception {
        new FileEpochStore(dir).save(1L);
        new FileEpochStore(dir).save(2L);
        new FileCursorStore(dir).save("k", WatchCursor.of(0, 3L));
        try (var files = Files.list(dir)) {
            assertTrue(files.noneMatch(p -> p.getFileName().toString().endsWith(".tmp")));
        }
    }

    @Test
    void anEpochLockClaimedByTheEdgeCacheIsRefusedNotShared(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("epoch.lock.owner"), "configd-edge-cache\n");
        IllegalStateException e = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> new FileEpochStore(dir).load());
        assertTrue(e.getMessage().contains("configd-edge-cache"));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> new FileEpochStore(dir).save(5L));
        assertTrue(Files.notExists(dir.resolve("epoch.lock")), "nothing was written into the foreign file");
    }

    @Test
    void theClientClaimsItsEpochLockAndALegacyUntaggedFileIsAdopted(@TempDir Path dir) throws Exception {
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(12).putLong(6L);
        java.util.zip.CRC32C crc = new java.util.zip.CRC32C();
        crc.update(b.array(), 0, 8);
        Files.write(dir.resolve("epoch.lock"), b.putInt((int) crc.getValue()).array());
        assertEquals(6L, new FileEpochStore(dir).load(), "a pre-existing, untagged file is read as before");
        assertEquals(FileEpochStore.OWNER, Files.readString(dir.resolve("epoch.lock.owner")).strip());
    }

    @Test
    void loadCheckedDistinguishesAbsentPresentAndUnreadable(@TempDir Path dir) throws Exception {
        FileCursorStore store = new FileCursorStore(dir);
        assertEquals(CursorStore.Status.ABSENT, store.loadChecked("w").status());

        store.save("w", WatchCursor.of(0, 4L));
        CursorStore.Loaded present = store.loadChecked("w");
        assertEquals(CursorStore.Status.PRESENT, present.status());
        assertEquals(4L, present.cursor().components().get(0).s());

        Path file;
        try (var files = Files.list(dir)) {
            file = files.filter(p -> p.getFileName().toString().startsWith("cursor-")).findFirst().orElseThrow();
        }
        byte[] intact = Files.readAllBytes(file);

        Files.write(file, new byte[0]); // the zero-length target an un-fsynced rename can leave
        assertEquals(CursorStore.Status.UNREADABLE, store.loadChecked("w").status());
        assertTrue(store.load("w").isEmpty(), "the Optional view still reads it as empty");

        byte[] flipped = intact.clone();
        flipped[9] ^= 1;
        Files.write(file, flipped);
        assertEquals(CursorStore.Status.UNREADABLE, store.loadChecked("w").status(), "CRC mismatch");

        Files.write(file, java.util.Arrays.copyOf(intact, 15));
        assertEquals(CursorStore.Status.UNREADABLE, store.loadChecked("w").status(), "short file");
    }

    @Test
    void theDefaultLoadCheckedNeverReportsUnreadable() {
        InMemoryCursorStore store = new InMemoryCursorStore();
        assertEquals(CursorStore.Status.ABSENT, store.loadChecked("x").status());
        store.save("x", WatchCursor.of(0, 1L));
        assertEquals(CursorStore.Status.PRESENT, store.loadChecked("x").status());
    }

    @Test
    void inMemoryEpochStoreIsPerShardAndMonotonic() {
        InMemoryEpochStore store = new InMemoryEpochStore();
        store.save(1, 5L);
        store.save(1, 2L);
        store.save(8L);
        assertEquals(5L, store.load(1));
        assertEquals(8L, store.load());
        assertEquals(8L, store.load(0));
    }

    @Test
    void aSingleValueEpochStoreRefusesAnotherShardInsteadOfConflatingCounters() {
        EpochStore legacy = new EpochStore() {
            long v;

            @Override
            public long load() {
                return v;
            }

            @Override
            public void save(long epoch) {
                v = epoch;
            }
        };
        legacy.save(0, 3L);
        assertEquals(3L, legacy.load(0));
        org.junit.jupiter.api.Assertions.assertThrows(UnsupportedOperationException.class, () -> legacy.load(1));
        org.junit.jupiter.api.Assertions.assertThrows(UnsupportedOperationException.class,
                () -> legacy.save(1, 1L));
    }
}
