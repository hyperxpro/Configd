package io.configd.raft;

import io.configd.common.IntegrityEnvelope;
import io.configd.common.IntegrityException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.configd.common.Storage;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import static io.configd.raft.RaftArtifactMagic.ANCHOR_MAGIC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the dual-slot {@link AnchorFile} writer + codec (the frozen anchor mechanism): the
 * one-time preallocation, the write-the-stale-slot protocol, highest-valid-{@code anchorSeq} read,
 * torn/tampered-slot fallback, both-slots-invalid vs FRESH, and the unauthenticated container-header
 * guard. The recovery gates that sit ON TOP of this (W&lt;A / W&gt;A / Step-2.5 / snapshot-join) are in
 * {@link RaftAnchorRecoveryTest}.
 */
class AnchorFileTest {

    private static final int GID = 0;

    private static IntegrityEnvelope keyed() {
        return SnapshotIntegrityTest.keyedEnvelope();
    }

    @Test
    void freshBootstrapLaysDownPreallocatedFile(@TempDir Path dir) throws Exception {
        AnchorFile anchor = AnchorFile.openInDirectory(dir, GID, keyed());
        assertFalse(anchor.existedAtOpen(), "no anchor file yet");
        anchor.bootstrapFresh();

        AnchorRecord r = anchor.current();
        assertEquals(1L, r.anchorSeq(), "fresh anchor bootstraps at seq 1");
        assertEquals(0L, r.currentTerm());
        assertEquals(AnchorRecord.VOTED_FOR_NULL, r.votedFor());
        assertEquals(0L, r.lastDurableIndex());
        assertEquals(0L, r.snapshotIndex());
        anchor.close();

        assertEquals(AnchorFile.FILE_SIZE,
                Files.size(dir.resolve(FileAnchorIO.ANCHOR_FILE_NAME)),
                "the anchor file must be preallocated to 1032 bytes");
    }

    @Test
    void termVoteAndDurableHeadRoundTripAcrossReopen(@TempDir Path dir) {
        AnchorFile a = AnchorFile.openInDirectory(dir, GID, keyed());
        a.bootstrapFresh();
        a.writeTermVote(5, 3);
        a.writeDurableHead(10, 5);
        long seqAfterWrites = a.current().anchorSeq();
        a.close();

        AnchorFile reopened = AnchorFile.openInDirectory(dir, GID, keyed());
        assertTrue(reopened.existedAtOpen());
        assertTrue(reopened.hasValidRecord());
        AnchorRecord r = reopened.current();
        assertEquals(5L, r.currentTerm());
        assertEquals(3, r.votedFor());
        assertEquals(10L, r.lastDurableIndex());
        assertEquals(5L, r.lastDurableTerm());
        assertEquals(seqAfterWrites, r.anchorSeq(), "reopen recovers the highest-seq slot");
        reopened.close();
    }

    @Test
    void durableHeadWriteIsNoOpWhenUnchanged(@TempDir Path dir) {
        AnchorFile a = AnchorFile.openInDirectory(dir, GID, keyed());
        a.bootstrapFresh();
        a.writeDurableHead(4, 2);
        long seq = a.current().anchorSeq();
        a.writeDurableHead(4, 2);
        assertEquals(seq, a.current().anchorSeq(), "an unchanged head must not advance the anchorSeq");
        a.close();
    }

    @Test
    void reopenPicksTheHighestValidAnchorSeq(@TempDir Path dir) {
        AnchorFile a = AnchorFile.openInDirectory(dir, GID, keyed());
        a.bootstrapFresh();
        a.writeDurableHead(1, 1);
        a.writeDurableHead(2, 1);
        a.writeDurableHead(3, 1);
        assertEquals(4L, a.current().anchorSeq());
        a.close();

        AnchorFile reopened = AnchorFile.openInDirectory(dir, GID, keyed());
        assertEquals(4L, reopened.current().anchorSeq());
        assertEquals(3L, reopened.current().lastDurableIndex());
        reopened.close();
    }

    @Test
    void tornLiveSlotFallsBackToTheStaleSlot(@TempDir Path dir) throws Exception {
        AnchorFile a = AnchorFile.openInDirectory(dir, GID, keyed());
        a.bootstrapFresh();
        a.writeDurableHead(1, 1);
        a.close();

        // Corrupt slot 1 (the live, higher-seq slot). Its CRC/MAC now fails, so recovery must fall back
        // to slot 0 (seq 1, still valid) - the whole point of the dual-slot write-one-slot protocol.
        corruptByte(dir, AnchorFile.SLOT1_OFFSET + AnchorFile.RECORD_LEN_PREFIX + 20);

        AnchorFile reopened = AnchorFile.openInDirectory(dir, GID, keyed());
        assertTrue(reopened.hasValidRecord(), "the untouched stale slot must survive a torn live slot");
        assertEquals(1L, reopened.current().anchorSeq(), "recovery falls back to the valid stale slot");
        reopened.close();
    }

    @Test
    void bothSlotsInvalidYieldsNoValidRecord(@TempDir Path dir) throws Exception {
        AnchorFile a = AnchorFile.openInDirectory(dir, GID, keyed());
        a.bootstrapFresh();
        a.writeDurableHead(1, 1);
        a.close();

        corruptByte(dir, AnchorFile.SLOT0_OFFSET + AnchorFile.RECORD_LEN_PREFIX + 20);
        corruptByte(dir, AnchorFile.SLOT1_OFFSET + AnchorFile.RECORD_LEN_PREFIX + 20);

        AnchorFile reopened = AnchorFile.openInDirectory(dir, GID, keyed());
        assertTrue(reopened.existedAtOpen(), "the file is present");
        assertFalse(reopened.hasValidRecord(), "both slots invalid -> no valid record (tamper, REFUSE)");
        reopened.close();
    }

    @Test
    void badContainerMagicIsRefusedLoud(@TempDir Path dir) throws Exception {
        AnchorFile a = AnchorFile.openInDirectory(dir, GID, keyed());
        a.bootstrapFresh();
        a.close();

        corruptByte(dir, 0);
        IntegrityException ex = assertThrows(IntegrityException.class,
                () -> AnchorFile.openInDirectory(dir, GID, keyed()));
        assertTrue(ex.getMessage().contains("container magic"),
                "a garbled container magic must be a loud refuse, got: " + ex.getMessage());
    }

    @Test
    void unknownContainerVersionIsRefused(@TempDir Path dir) throws Exception {
        AnchorFile a = AnchorFile.openInDirectory(dir, GID, keyed());
        a.bootstrapFresh();
        a.close();

        // fileVersion byte is at offset 4 (after the 4-byte magic); set it to an unknown 2.
        Path file = dir.resolve(FileAnchorIO.ANCHOR_FILE_NAME);
        byte[] bytes = Files.readAllBytes(file);
        bytes[4] = 2;
        Files.write(file, bytes, StandardOpenOption.TRUNCATE_EXISTING);

        IntegrityException ex = assertThrows(IntegrityException.class,
                () -> AnchorFile.openInDirectory(dir, GID, keyed()));
        assertTrue(ex.getMessage().contains("fileVersion"),
                "an unknown container fileVersion must be refused, got: " + ex.getMessage());
    }

    @Test
    void crossShardAnchorSlotDoesNotAuthenticateForAnotherGid(@TempDir Path dir) {
        // A gid=1 anchor's slots carry scopeId=1; a gid=0 reader over the same file finds no valid slot.
        AnchorFile foreign = AnchorFile.openInDirectory(dir, 1, keyed());
        foreign.bootstrapFresh();
        foreign.writeDurableHead(3, 1);
        foreign.close();

        AnchorFile victim = AnchorFile.openInDirectory(dir, 0, keyed());
        assertTrue(victim.existedAtOpen());
        assertFalse(victim.hasValidRecord(),
                "a foreign-scope anchor must not authenticate for a different gid (cross-shard splice)");
        victim.close();
    }

    @Test
    void gidCollidingWithTheNodeScopeSentinelIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> AnchorFile.openOverIO(
                new CrashModelAnchorIO(new CrashModelAnchorIO.Disk()), IntegrityEnvelope.NODE_SCOPE, keyed()));
    }

    @Test
    void storageBackedAnchorRoundTripsAcrossReopen() {
        Storage storage = Storage.inMemory();
        AnchorFile a = AnchorFile.openOverStorage(storage, GID, keyed());
        a.bootstrapFresh();
        a.writeTermVote(4, 2);
        a.close();

        AnchorFile reopened = AnchorFile.openOverStorage(storage, GID, keyed());
        assertTrue(reopened.existedAtOpen());
        assertEquals(4L, reopened.current().currentTerm());
        assertEquals(2, reopened.current().votedFor());
        reopened.close();
    }

    @Test
    void bootstrapOverAnExistingAnchorIsRefused() {
        CrashModelAnchorIO.Disk disk = new CrashModelAnchorIO.Disk();
        AnchorFile.openOverIO(new CrashModelAnchorIO(disk), GID, keyed()).bootstrapFresh();

        AnchorFile reopened = AnchorFile.openOverIO(new CrashModelAnchorIO(disk), GID, keyed());
        assertThrows(IllegalStateException.class, reopened::bootstrapFresh);
        assertEquals(1L, reopened.current().anchorSeq(), "the refused bootstrap left the durable record intact");
    }

    /** A throwing sync advances nothing, fires exactly once per armed failure, and the next write succeeds. */
    @Test
    void armedSyncFailureAbortsOnceThenTheRetryIsDurable() {
        CrashModelAnchorIO.Disk disk = new CrashModelAnchorIO.Disk();
        AnchorFile a = AnchorFile.openOverIO(new CrashModelAnchorIO(disk), GID, keyed());
        a.bootstrapFresh();

        a.armSyncFailure(1);
        assertThrows(UncheckedIOException.class, () -> a.writeTermVote(3, 1));
        assertEquals(1L, a.syncFaultsFired());
        assertEquals(1L, a.current().anchorSeq(), "a failed sync must not advance the in-memory record");
        assertEquals(0L, a.current().currentTerm());

        a.writeTermVote(3, 1);
        assertEquals(1L, a.syncFaultsFired(), "only the armed sync faults");
        assertEquals(2L, a.current().anchorSeq());

        AnchorFile rebooted = AnchorFile.openOverIO(new CrashModelAnchorIO(disk), GID, keyed());
        assertEquals(2L, rebooted.current().anchorSeq());
        assertEquals(3L, rebooted.current().currentTerm());
    }

    @Test
    void headerOnlyImageIsPresentWithNoValidRecord() {
        AnchorFile a = openImage(DualSlotImages.header(ANCHOR_MAGIC));
        assertTrue(a.existedAtOpen());
        assertFalse(a.hasValidRecord(), "a bare header carries no slot - present but untrustworthy");
    }

    @Test
    void imageOneByteShorterThanTheHeaderIsRefused() {
        byte[] sevenBytes = java.util.Arrays.copyOf(DualSlotImages.header(ANCHOR_MAGIC),
                AnchorFile.CONTAINER_HEADER_SIZE - 1);
        IntegrityException ex = assertThrows(IntegrityException.class, () -> openImage(sevenBytes));
        assertTrue(ex.getMessage().contains("shorter than the container header"), ex.getMessage());
    }

    @Test
    void imageTruncatedInsideSlot1FallsBackToSlot0() {
        byte[] full = image(record(1, 10), record(2, 20));
        byte[] truncated = java.util.Arrays.copyOf(full, AnchorFile.FILE_SIZE - 1);

        AnchorFile a = openImage(truncated);
        assertTrue(a.hasValidRecord());
        assertEquals(1L, a.current().anchorSeq(), "a slot cut short by one byte is invalid, not parsed");
        assertEquals(10L, a.current().currentTerm());
    }

    @Test
    void hostileRecordLengthInSlot1FallsBackToSlot0() {
        for (int len : new int[] {-1, Integer.MIN_VALUE, AnchorFile.MAX_RECORD_LEN + 1, Integer.MAX_VALUE}) {
            byte[] image = image(record(1, 10), record(2, 20));
            DualSlotImages.putRecordLen(image, AnchorFile.SLOT1_OFFSET, len);

            AnchorFile a = openImage(image);
            assertTrue(a.hasValidRecord(), "recordLen " + len);
            assertEquals(1L, a.current().anchorSeq(), "recordLen " + len + " must invalidate slot 1");
        }
    }

    @Test
    void authenticEnvelopeWithWrongPayloadLengthIsAnInvalidSlot() {
        for (int len : new int[] {AnchorRecord.PAYLOAD_LEN - 1, AnchorRecord.PAYLOAD_LEN + 1}) {
            byte[] wrongShape = keyed().wrap(ANCHOR_MAGIC, GID, new byte[len]);
            byte[] image = DualSlotImages.image(ANCHOR_MAGIC, AnchorFile.SLOT_STRIDE,
                    envelope(record(1, 10)), wrongShape);

            AnchorFile a = openImage(image);
            assertEquals(1L, a.current().anchorSeq(), "a " + len + "-byte payload must not decode");
        }
    }

    @Test
    void shortGarbageSlotIsInvalidNotFatal() {
        byte[] image = DualSlotImages.image(ANCHOR_MAGIC, AnchorFile.SLOT_STRIDE,
                envelope(record(1, 10)), new byte[] {1, 2, 3});
        assertEquals(1L, openImage(image).current().anchorSeq());
    }

    /** On an anchorSeq tie slot 0 wins, so the next write lands in slot 1 and slot 0 is preserved. */
    @Test
    void equalAnchorSeqTieResolvesToSlot0() {
        CrashModelAnchorIO.Disk disk = DualSlotImages.diskOf(image(record(5, 7), record(5, 9)));
        AnchorFile a = AnchorFile.openOverIO(new CrashModelAnchorIO(disk), GID, keyed());
        assertEquals(7L, a.current().currentTerm(), "a seq tie must resolve to slot 0");

        a.writeDurableHead(1, 7);
        assertEquals(6L, slotRecord(disk.image, AnchorFile.SLOT1_OFFSET).anchorSeq(),
                "the write targets the slot that did not win");
        assertEquals(record(5, 7), slotRecord(disk.image, AnchorFile.SLOT0_OFFSET));
    }

    @Test
    void higherSeqInEitherSlotWins() {
        assertEquals(20L, openImage(image(record(2, 10), record(3, 20))).current().currentTerm());
        assertEquals(10L, openImage(image(record(4, 10), record(3, 20))).current().currentTerm());
        assertEquals(10L, openImage(image(record(4, 10), null)).current().currentTerm());
        assertEquals(20L, openImage(image(null, record(3, 20))).current().currentTerm());
    }

    @Test
    void nonZeroMustBeZeroHeaderBytesAreRefused() {
        int[][] headers = {{1, 0}, {0, 1}, {0, 0x8000}};
        for (int[] h : headers) {
            byte[] image = image(record(1, 1), null);
            System.arraycopy(DualSlotImages.header(ANCHOR_MAGIC, AnchorFile.FILE_VERSION, h[0], h[1]), 0,
                    image, 0, AnchorFile.CONTAINER_HEADER_SIZE);
            IntegrityException ex = assertThrows(IntegrityException.class, () -> openImage(image));
            assertTrue(ex.getMessage().contains("MBZ"), ex.getMessage());
        }
    }

    @Test
    void payloadDecodeRejectsAnyLengthButTheFrozenOne() {
        assertThrows(IllegalArgumentException.class,
                () -> AnchorRecord.decode(new byte[AnchorRecord.PAYLOAD_LEN - 1]));
        assertThrows(IllegalArgumentException.class,
                () -> AnchorRecord.decode(new byte[AnchorRecord.PAYLOAD_LEN + 1]));
        AnchorRecord r = new AnchorRecord(9, 8, 7, 6, 5, 4, 3);
        assertEquals(r, AnchorRecord.decode(r.encodePayload()));
    }

    @Test
    void absentImageReportsNoAnchor() {
        AnchorFile a = AnchorFile.openOverIO(new CrashModelAnchorIO(new CrashModelAnchorIO.Disk()), GID, keyed());
        assertFalse(a.existedAtOpen());
        assertNull(a.current());
    }

    private static AnchorRecord record(long seq, long term) {
        return new AnchorRecord(seq, term, AnchorRecord.VOTED_FOR_NULL, 0, 0, 0, 0);
    }

    private static byte[] envelope(AnchorRecord r) {
        return keyed().wrap(ANCHOR_MAGIC, GID, r.encodePayload());
    }

    private static byte[] image(AnchorRecord slot0, AnchorRecord slot1) {
        return DualSlotImages.image(ANCHOR_MAGIC, AnchorFile.SLOT_STRIDE,
                slot0 == null ? null : envelope(slot0), slot1 == null ? null : envelope(slot1));
    }

    private static AnchorFile openImage(byte[] image) {
        return AnchorFile.openOverIO(new CrashModelAnchorIO(DualSlotImages.diskOf(image)), GID, keyed());
    }

    private static AnchorRecord slotRecord(byte[] image, int slotOffset) {
        return AnchorRecord.decode(keyed().unwrap(ANCHOR_MAGIC, GID, DualSlotImages.slotEnvelope(image, slotOffset)));
    }

    private static void corruptByte(Path dir, int offset) throws Exception {
        Path file = dir.resolve(FileAnchorIO.ANCHOR_FILE_NAME);
        byte[] bytes = Files.readAllBytes(file);
        bytes[offset] ^= 0x5A;
        Files.write(file, bytes, StandardOpenOption.TRUNCATE_EXISTING);
    }
}
