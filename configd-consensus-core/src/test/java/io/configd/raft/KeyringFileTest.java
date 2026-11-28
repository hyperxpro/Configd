package io.configd.raft;

import io.configd.common.IntegrityEnvelope;
import io.configd.common.IntegrityException;
import io.configd.raft.KeyringCodec.Keyring;
import io.configd.raft.KeyringCodec.KeyringEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Dual-slot mechanics for the real on-disk {@code raft-keyring} ({@link KeyringFile}): highest-seq
 * wins, a torn stale slot (a real on-disk byte corruption) leaves the intact slot winning, both-slots-
 * invalid is REFUSED, and a foreign/corrupt container header is REFUSED. The crash-atomic byte
 * geometry the whole non-destructive-rotation guarantee rests on.
 */
class KeyringFileTest {

    private static final SecureRandom RNG = new SecureRandom();

    private static SecretKey macKey(byte fill) {
        byte[] k = new byte[32];
        java.util.Arrays.fill(k, fill);
        return new SecretKeySpec(k, "HmacSHA256");
    }

    private static SecretKey kek(byte fill) {
        byte[] k = new byte[32];
        java.util.Arrays.fill(k, fill);
        return new SecretKeySpec(k, "AES");
    }

    private static byte[] root(byte fill) {
        byte[] r = new byte[KeyringCodec.KEYRING_ROOT_LEN];
        java.util.Arrays.fill(r, fill);
        return r;
    }

    private static final byte[] NODE = "nodeA".getBytes(java.nio.charset.StandardCharsets.UTF_8);

    private static Keyring mint(SecretKey kek) {
        return KeyringCodec.bootstrap(kek, NODE, root((byte) 0x01), RNG);
    }

    @Test
    void fileGeometry_isFrozen() {
        assertEquals(65536, KeyringFile.SLOT_STRIDE);
        assertEquals(8, KeyringFile.SLOT0_OFFSET);
        assertEquals(8 + 65536, KeyringFile.SLOT1_OFFSET);
        assertEquals(8 + 2 * 65536, KeyringFile.FILE_SIZE);
        assertEquals(65536 - 4, KeyringFile.MAX_RECORD_LEN);
    }

    @Test
    void dualSlot_highestSeqWinsAcrossReopens(@TempDir Path dir) {
        IntegrityEnvelope env = IntegrityEnvelope.keyringMac(macKey((byte) 0x11));
        SecretKey kek = kek((byte) 0x12);
        try (KeyringFile f = KeyringFile.openInDirectory(dir, env)) {
            f.bootstrap(mint(kek));                    // slot0 = seq1
            f.write(bump(kek, f.current()));           // slot1 = seq2 (live)
            f.write(bump(kek, f.current()));           // slot0 = seq3 (live)
            assertEquals(3L, f.current().keyringSeq());
        }
        try (KeyringFile f2 = KeyringFile.openInDirectory(dir, env)) {
            assertEquals(3L, f2.current().keyringSeq(), "reopen takes the highest valid keyringSeq");
        }
        assertEquals(KeyringFile.FILE_SIZE, dir.resolve("raft-keyring").toFile().length(),
                "the keyring file is fully preallocated at the frozen size");
    }

    @Test
    void tornStaleSlot_intactSlotWins(@TempDir Path dir) throws Exception {
        IntegrityEnvelope env = IntegrityEnvelope.keyringMac(macKey((byte) 0x21));
        SecretKey kek = kek((byte) 0x22);
        try (KeyringFile f = KeyringFile.openInDirectory(dir, env)) {
            f.bootstrap(mint(kek));            // slot0 = seq1 (stays valid)
            f.write(bump(kek, f.current()));   // slot1 = seq2 (live)
        }
        Path file = dir.resolve("raft-keyring");
        byte[] image = Files.readAllBytes(file);
        image[KeyringFile.SLOT1_OFFSET + 20] ^= 0x40; // flip a byte inside slot1's sealed envelope
        Files.write(file, image);
        try (KeyringFile f2 = KeyringFile.openInDirectory(dir, env)) {
            assertTrue(f2.hasValidRecord(), "the intact prior slot survives a torn write");
            assertEquals(1L, f2.current().keyringSeq(), "recovers to the intact seq1 slot - no key lost");
            assertEquals(1, f2.current().entries().size());
        }
    }

    @Test
    void bothSlotsTampered_hasNoValidRecord(@TempDir Path dir) throws Exception {
        IntegrityEnvelope env = IntegrityEnvelope.keyringMac(macKey((byte) 0x31));
        SecretKey kek = kek((byte) 0x32);
        try (KeyringFile f = KeyringFile.openInDirectory(dir, env)) {
            f.bootstrap(mint(kek));
            f.write(bump(kek, f.current())); // both slots now hold a valid record (seq1 + seq2)
        }
        Path file = dir.resolve("raft-keyring");
        byte[] image = Files.readAllBytes(file);
        image[KeyringFile.SLOT0_OFFSET + 20] ^= 0x40;
        image[KeyringFile.SLOT1_OFFSET + 20] ^= 0x40;
        Files.write(file, image);
        try (KeyringFile f2 = KeyringFile.openInDirectory(dir, env)) {
            assertTrue(f2.existedAtOpen());
            assertFalse(f2.hasValidRecord(), "both slots invalid ⇒ present-but-untrustworthy ⇒ caller REFUSEs");
        }
    }

    @Test
    void foreignContainerHeader_refuses(@TempDir Path dir) throws Exception {
        IntegrityEnvelope env = IntegrityEnvelope.keyringMac(macKey((byte) 0x41));
        SecretKey kek = kek((byte) 0x42);
        try (KeyringFile f = KeyringFile.openInDirectory(dir, env)) {
            f.bootstrap(mint(kek));
        }
        Path file = dir.resolve("raft-keyring");
        byte[] image = Files.readAllBytes(file);
        image[0] ^= 0x7F; // corrupt the container magic
        Files.write(file, image);
        // parseExisting throws during construction (before a handle is returned to close).
        assertThrows(IntegrityException.class, () -> KeyringFile.openInDirectory(dir, env));
    }

    @Test
    void write_mustBumpSeqByOne(@TempDir Path dir) {
        IntegrityEnvelope env = IntegrityEnvelope.keyringMac(macKey((byte) 0x51));
        SecretKey kek = kek((byte) 0x52);
        try (KeyringFile f = KeyringFile.openInDirectory(dir, env)) {
            f.bootstrap(mint(kek));
            Keyring notBumped = f.current();
            assertThrows(IllegalStateException.class, () -> f.write(notBumped),
                    "the dual-slot invariant requires a strictly monotonic keyringSeq");
        }
    }

    @Test
    void bootstrapOverAnExistingKeyringIsRefused() {
        IntegrityEnvelope env = IntegrityEnvelope.keyringMac(macKey((byte) 0x61));
        CrashModelAnchorIO.Disk disk = new CrashModelAnchorIO.Disk();
        KeyringFile.openOverIO(new CrashModelAnchorIO(disk), env).bootstrap(mint(kek((byte) 0x62)));

        KeyringFile reopened = KeyringFile.openOverIO(new CrashModelAnchorIO(disk), env);
        assertThrows(IllegalStateException.class, () -> reopened.bootstrap(mint(kek((byte) 0x62))));
    }

    @Test
    void bootstrapRequiresKeyringSeqOne() {
        IntegrityEnvelope env = IntegrityEnvelope.keyringMac(macKey((byte) 0x63));
        CrashModelAnchorIO.Disk disk = new CrashModelAnchorIO.Disk();
        KeyringFile f = KeyringFile.openOverIO(new CrashModelAnchorIO(disk), env);
        Keyring seq2 = bump(kek((byte) 0x64), mint(kek((byte) 0x64)));
        assertThrows(IllegalStateException.class, () -> f.bootstrap(seq2));
        assertNull(disk.image, "a refused bootstrap must lay down nothing");
    }

    @Test
    void writeBeforeBootstrapIsRefused() {
        IntegrityEnvelope env = IntegrityEnvelope.keyringMac(macKey((byte) 0x65));
        KeyringFile f = KeyringFile.openOverIO(new CrashModelAnchorIO(new CrashModelAnchorIO.Disk()), env);
        assertThrows(IllegalStateException.class, () -> f.write(mint(kek((byte) 0x66))));
    }

    /** Successive writes alternate slots, so the durable image always holds the two newest records. */
    @Test
    void writesPingPongBetweenTheTwoSlots() {
        IntegrityEnvelope env = IntegrityEnvelope.keyringMac(macKey((byte) 0x67));
        SecretKey kek = kek((byte) 0x68);
        CrashModelAnchorIO.Disk disk = new CrashModelAnchorIO.Disk();
        KeyringFile f = KeyringFile.openOverIO(new CrashModelAnchorIO(disk), env);
        f.bootstrap(mint(kek));
        f.write(bump(kek, f.current()));
        assertEquals(1L, slotSeq(env, disk.image, KeyringFile.SLOT0_OFFSET));
        assertEquals(2L, slotSeq(env, disk.image, KeyringFile.SLOT1_OFFSET));

        f.write(bump(kek, f.current()));
        assertEquals(3L, slotSeq(env, disk.image, KeyringFile.SLOT0_OFFSET));
        assertEquals(2L, slotSeq(env, disk.image, KeyringFile.SLOT1_OFFSET));

        f.write(bump(kek, f.current()));
        assertEquals(3L, slotSeq(env, disk.image, KeyringFile.SLOT0_OFFSET));
        assertEquals(4L, slotSeq(env, disk.image, KeyringFile.SLOT1_OFFSET));
    }

    @Test
    void armedSyncFailureAbortsOnceThenTheRetryIsDurable() {
        IntegrityEnvelope env = IntegrityEnvelope.keyringMac(macKey((byte) 0x69));
        SecretKey kek = kek((byte) 0x6A);
        CrashModelAnchorIO.Disk disk = new CrashModelAnchorIO.Disk();
        KeyringFile f = KeyringFile.openOverIO(new CrashModelAnchorIO(disk), env);
        f.bootstrap(mint(kek));
        Keyring next = bump(kek, f.current());

        f.armSyncFailure(1);
        assertThrows(java.io.UncheckedIOException.class, () -> f.write(next));
        assertEquals(1L, f.syncFaultsFired());
        assertEquals(1L, f.current().keyringSeq(), "a failed sync must not advance the in-memory keyring");

        f.write(next);
        assertEquals(1L, f.syncFaultsFired());
        assertEquals(2L, KeyringFile.openOverIO(new CrashModelAnchorIO(disk), env).current().keyringSeq());
    }

    @Test
    void headerOnlyImageIsPresentWithNoValidRecord() {
        IntegrityEnvelope env = IntegrityEnvelope.keyringMac(macKey((byte) 0x6B));
        KeyringFile f = openImage(env, DualSlotImages.header(RaftArtifactMagic.KEYRING_MAGIC));
        assertTrue(f.existedAtOpen());
        assertFalse(f.hasValidRecord());
    }

    @Test
    void imageOneByteShorterThanTheHeaderIsRefused() {
        IntegrityEnvelope env = IntegrityEnvelope.keyringMac(macKey((byte) 0x6C));
        byte[] sevenBytes = java.util.Arrays.copyOf(DualSlotImages.header(RaftArtifactMagic.KEYRING_MAGIC), 7);
        IntegrityException ex = assertThrows(IntegrityException.class, () -> openImage(env, sevenBytes));
        assertTrue(ex.getMessage().contains("shorter than the container header"), ex.getMessage());
    }

    @Test
    void equalKeyringSeqTieResolvesToSlot0() {
        IntegrityEnvelope env = IntegrityEnvelope.keyringMac(macKey((byte) 0x6D));
        SecretKey kek = kek((byte) 0x6E);
        Keyring a = mint(kek);
        Keyring b = new Keyring(1, 1L, 2, List.of(
                KeyringCodec.wrapRoot(kek, NODE, 2, root((byte) 0x02), RNG)));
        assertEquals(1, openImage(env, image(env, a, b)).current().activeTerm(), "a seq tie resolves to slot 0");
        assertEquals(2, openImage(env, image(env, b, a)).current().activeTerm(), "a seq tie resolves to slot 0");
    }

    @Test
    void imageTruncatedInsideSlot1FallsBackToSlot0() {
        IntegrityEnvelope env = IntegrityEnvelope.keyringMac(macKey((byte) 0x6F));
        SecretKey kek = kek((byte) 0x70);
        Keyring k1 = mint(kek);
        byte[] full = image(env, k1, bump(kek, k1));
        KeyringFile f = openImage(env, java.util.Arrays.copyOf(full, KeyringFile.FILE_SIZE - 1));
        assertEquals(1L, f.current().keyringSeq(), "a slot cut short by one byte is invalid, not parsed");
    }

    @Test
    void hostileRecordLengthInSlot1FallsBackToSlot0() {
        IntegrityEnvelope env = IntegrityEnvelope.keyringMac(macKey((byte) 0x71));
        SecretKey kek = kek((byte) 0x72);
        Keyring k1 = mint(kek);
        for (int len : new int[] {-1, Integer.MIN_VALUE, KeyringFile.MAX_RECORD_LEN + 1, Integer.MAX_VALUE}) {
            byte[] image = image(env, k1, bump(kek, k1));
            DualSlotImages.putRecordLen(image, KeyringFile.SLOT1_OFFSET, len);
            KeyringFile f = openImage(env, image);
            assertTrue(f.hasValidRecord(), "recordLen " + len);
            assertEquals(1L, f.current().keyringSeq(), "recordLen " + len + " must invalidate slot 1");
        }
    }

    /** A sealed keyring of exactly the slot capacity is writable and readable; one byte more is refused. */
    @Test
    void sealedKeyringAtExactlyTheSlotCapacityRoundTrips() {
        IntegrityEnvelope env = IntegrityEnvelope.keyringMac(macKey((byte) 0x73));
        int overhead = KeyringCodec.seal(env, keyringWithBlob(0)).length;
        Keyring atCapacity = keyringWithBlob(KeyringFile.MAX_RECORD_LEN - overhead);
        assertEquals(KeyringFile.MAX_RECORD_LEN, KeyringCodec.seal(env, atCapacity).length);

        CrashModelAnchorIO.Disk disk = new CrashModelAnchorIO.Disk();
        KeyringFile.openOverIO(new CrashModelAnchorIO(disk), env).bootstrap(atCapacity);
        KeyringFile reopened = KeyringFile.openOverIO(new CrashModelAnchorIO(disk), env);
        assertTrue(reopened.hasValidRecord(), "a recordLen of exactly MAX_RECORD_LEN is a valid slot");
        assertEquals(KeyringFile.MAX_RECORD_LEN - overhead,
                reopened.current().entries().get(0).wrappedRoot().length);

        Keyring overCapacity = keyringWithBlob(KeyringFile.MAX_RECORD_LEN - overhead + 1);
        KeyringFile fresh = KeyringFile.openOverIO(new CrashModelAnchorIO(new CrashModelAnchorIO.Disk()), env);
        assertThrows(IllegalStateException.class, () -> fresh.bootstrap(overCapacity));
    }

    @Test
    void unknownContainerVersionIsRefused() {
        IntegrityEnvelope env = IntegrityEnvelope.keyringMac(macKey((byte) 0x74));
        byte[] image = image(env, mint(kek((byte) 0x75)), null);
        image[4] = 2;
        IntegrityException ex = assertThrows(IntegrityException.class, () -> openImage(env, image));
        assertTrue(ex.getMessage().contains("fileVersion"), ex.getMessage());
    }

    @Test
    void nonZeroMustBeZeroHeaderBytesAreRefused() {
        IntegrityEnvelope env = IntegrityEnvelope.keyringMac(macKey((byte) 0x76));
        for (int offset : new int[] {5, 6, 7}) {
            byte[] image = image(env, mint(kek((byte) 0x77)), null);
            image[offset] = 1;
            IntegrityException ex = assertThrows(IntegrityException.class, () -> openImage(env, image));
            assertTrue(ex.getMessage().contains("MBZ"), ex.getMessage());
        }
    }

    private static Keyring keyringWithBlob(int wrappedLen) {
        KeyringEntry e = new KeyringEntry(1, KeyringCodec.WRAP_ALG_LOCAL_GCM, new byte[12], new byte[wrappedLen]);
        return new Keyring(1, 1L, 1, List.of(e));
    }

    private static byte[] image(IntegrityEnvelope env, Keyring slot0, Keyring slot1) {
        return DualSlotImages.image(RaftArtifactMagic.KEYRING_MAGIC, KeyringFile.SLOT_STRIDE,
                slot0 == null ? null : KeyringCodec.seal(env, slot0),
                slot1 == null ? null : KeyringCodec.seal(env, slot1));
    }

    private static KeyringFile openImage(IntegrityEnvelope env, byte[] image) {
        return KeyringFile.openOverIO(new CrashModelAnchorIO(DualSlotImages.diskOf(image)), env);
    }

    private static long slotSeq(IntegrityEnvelope env, byte[] image, int slotOffset) {
        return KeyringCodec.openSealed(env, DualSlotImages.slotEnvelope(image, slotOffset)).keyringSeq();
    }

    /** Append a fresh term to bump keyringSeq (the normal rotation shape). */
    private static Keyring bump(SecretKey kek, Keyring current) {
        return KeyringCodec.appendTerm(kek, NODE,
                current, root((byte) (0x40 + current.activeTerm())), RNG);
    }
}
