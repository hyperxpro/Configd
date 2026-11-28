package io.configd.raft;

import io.configd.common.IntegrityEnvelope;
import io.configd.common.IntegrityException;
import io.configd.common.SegmentKeyManager;
import io.configd.common.Storage;
import io.configd.common.WalContainer;
import io.configd.raft.FrozenAtRestFixtures.Posture;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static io.configd.raft.FrozenAtRestFixtures.GID;
import static io.configd.raft.FrozenAtRestFixtures.ROTATE_AFTER_INDEX;
import static io.configd.raft.FrozenAtRestFixtures.WAL_ENTRIES;
import static io.configd.raft.FrozenAtRestFixtures.WAL_FILES;
import static io.configd.raft.FrozenAtRestFixtures.WAL_RESOURCE_ROOT;
import static io.configd.raft.FrozenAtRestFixtures.assertContainerHeader;
import static io.configd.raft.FrozenAtRestFixtures.assertEnvelopeHeader;
import static io.configd.raft.FrozenAtRestFixtures.assertMatchesFixture;
import static io.configd.raft.FrozenAtRestFixtures.copyResource;
import static io.configd.raft.FrozenAtRestFixtures.reader;
import static io.configd.raft.FrozenAtRestFixtures.root;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cross-release compatibility of the WAL ({@code raft-log.wal} + {@code raft-anchor}), frozen at 1.0
 * (frozen-format-v1 §2.3, §2.4, §2.8; upgrade-capability C0). The checked-in
 * {@code wal-fixtures/v1/<posture>/} bytes are what 1.0 writes, produced once by
 * {@link FrozenAtRestFixtures#main}; every later release must replay them, so they are never regenerated
 * or edited (see the README beside them).
 *
 * <p>Two properties, per posture:
 * <ul>
 *   <li><b>replay</b>: current code recovers the fixture to the exact recorded state, which means every
 *       recovery check passed on these bytes: container header, per-record CRC32C and envelope
 *       (MAC / GCM tag, scopeId), contiguity, term monotonicity, the per-record hash chain, and the anchor's
 *       presence, term-witness and head gates;</li>
 *   <li><b>no drift</b>: current code, given the same inputs, writes the same bytes. Once a new format
 *       version exists this applies to the version current code writes; older version directories keep
 *       only the replay property.</li>
 * </ul>
 */
class WalWireCompatTest {

    @ParameterizedTest
    @EnumSource(Posture.class)
    void v1WalReplaysToTheExactRecordedState(Posture posture, @TempDir Path dir) {
        copyResource(WAL_RESOURCE_ROOT, posture, WAL_FILES, dir);

        RaftLog log = new RaftLog(Storage.file(dir), reader(posture), GID);

        assertEquals(WAL_ENTRIES, log.entriesFrom(1), "the replayed entries, in order, byte-for-byte");
        assertEquals(6, log.lastIndex());
        assertEquals(2, log.lastTerm());
        assertEquals(0, log.snapshotIndex(), "this fixture was never compacted");
        assertNull(log.recoveredSnapshot());
        assertTrue(log.anchorExistedAtOpen(), "the anchor must be read from the fixture, not bootstrapped");
        assertEquals(2, log.recoveredCurrentTerm(), "currentTerm from the anchor");
        assertEquals(2, log.recoveredVotedForId(), "votedFor from the anchor");
        assertEquals(6, log.lastDurableIndex(), "the anchor's durable head");
        // bootstrap, vote@1, head@3, vote@2, head@6: one strictly increasing seq per anchor write.
        assertEquals(5, log.anchorSeq());
        log.closeAnchor();

        // W == A recovery is read-only: replay must not rewrite a byte of a frozen artifact.
        assertMatchesFixture(dir, WAL_RESOURCE_ROOT, posture, WAL_FILES, "after replay");
    }

    @ParameterizedTest
    @EnumSource(Posture.class)
    void v1WalRecordsCarryTheFrozenLayout(Posture posture, @TempDir Path dir) throws Exception {
        copyResource(WAL_RESOURCE_ROOT, posture, WAL_FILES, dir);

        byte[] wal = Files.readAllBytes(dir.resolve("raft-log.wal"));
        assertContainerHeader(wal, WalContainer.WAL_FILE_MAGIC, "raft-log.wal");
        List<byte[]> records = Storage.file(dir).readLog("raft-log");
        assertEquals(WAL_ENTRIES.size(), records.size(), "one frame per entry");
        for (int k = 0; k < records.size(); k++) {
            int keyTerm = (k < ROTATE_AFTER_INDEX) ? 1 : 2;
            assertEnvelopeHeader(records.get(k), RaftArtifactMagic.WALE_MAGIC, posture, GID, keyTerm,
                    "WAL record " + (k + 1));
        }

        byte[] anchor = Files.readAllBytes(dir.resolve("raft-anchor"));
        assertEquals(AnchorFile.FILE_SIZE, anchor.length, "the anchor is fully preallocated at 1032 bytes");
        assertContainerHeader(anchor, RaftArtifactMagic.ANCHOR_MAGIC, "raft-anchor");
    }

    @ParameterizedTest
    @EnumSource(Posture.class)
    void currentCodeStillWritesTheV1WalBytes(Posture posture, @TempDir Path dir) {
        Path regenerated = dir.resolve(posture.dir);
        FrozenAtRestFixtures.writeWal(regenerated, posture);

        assertMatchesFixture(regenerated, WAL_RESOURCE_ROOT, posture, WAL_FILES,
                "WAL format drift: current code no longer writes the frozen v1 bytes. Revert the change, or"
                        + " introduce a new format version (never edit v1)");
    }

    @ParameterizedTest
    @EnumSource(Posture.class)
    void theFixtureIsBoundToItsShard(Posture posture, @TempDir Path dir) {
        copyResource(WAL_RESOURCE_ROOT, posture, WAL_FILES, dir);

        assertThrows(IntegrityException.class, () -> new RaftLog(Storage.file(dir), reader(posture), GID + 1),
                "the recorded scopeId must be asserted: gid " + GID + "'s WAL cannot open as another shard");
    }

    @Test
    void keyedFixturesNeedEveryRetainedTerm(@TempDir Path dir) {
        // The records before the rotation are sealed under term 1; a keyring that dropped it must fail
        // closed rather than skip them, which is what makes the rotation non-destructive.
        for (Posture posture : List.of(Posture.HMAC, Posture.GCM)) {
            Path copy = dir.resolve(posture.dir);
            copyResource(WAL_RESOURCE_ROOT, posture, WAL_FILES, copy);
            SegmentKeyManager term2Only = SegmentKeyManager.overTerms(
                    List.of(root(2)), 2, FrozenAtRestFixtures.NODE_KEY_ID);
            IntegrityEnvelope env = posture == Posture.HMAC
                    ? IntegrityEnvelope.hmac(term2Only)
                    : IntegrityEnvelope.encrypting(term2Only, true);
            assertThrows(IntegrityException.class, () -> new RaftLog(Storage.file(copy), env, GID),
                    posture + ": a term-1 record must not replay without the term-1 root");
        }
    }

    @Test
    void theEncryptedFixtureCarriesNoPlaintext(@TempDir Path dir) throws Exception {
        copyResource(WAL_RESOURCE_ROOT, Posture.GCM, WAL_FILES, dir);
        String wal = new String(Files.readAllBytes(dir.resolve("raft-log.wal")),
                java.nio.charset.StandardCharsets.ISO_8859_1);
        assertTrue(!wal.contains("cfg/alpha") && !wal.contains("v-alpha"),
                "the GCM fixture must hold ciphertext only");
    }
}
