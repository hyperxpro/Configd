package io.configd.raft;

import io.configd.common.IntegrityException;
import io.configd.common.Storage;
import io.configd.common.WalContainer;
import io.configd.raft.FrozenAtRestFixtures.Posture;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static io.configd.raft.FrozenAtRestFixtures.GID;
import static io.configd.raft.FrozenAtRestFixtures.SNAPSHOT;
import static io.configd.raft.FrozenAtRestFixtures.SNAPSHOT_FILES;
import static io.configd.raft.FrozenAtRestFixtures.SNAPSHOT_INDEX;
import static io.configd.raft.FrozenAtRestFixtures.SNAPSHOT_POST_ENTRIES;
import static io.configd.raft.FrozenAtRestFixtures.SNAPSHOT_PRE_ENTRIES;
import static io.configd.raft.FrozenAtRestFixtures.SNAPSHOT_RESOURCE_ROOT;
import static io.configd.raft.FrozenAtRestFixtures.SNAPSHOT_TERM;
import static io.configd.raft.FrozenAtRestFixtures.assertContainerHeader;
import static io.configd.raft.FrozenAtRestFixtures.assertEnvelopeHeader;
import static io.configd.raft.FrozenAtRestFixtures.assertMatchesFixture;
import static io.configd.raft.FrozenAtRestFixtures.copyResource;
import static io.configd.raft.FrozenAtRestFixtures.reader;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cross-release compatibility of a compacted shard: the snapshot blob ({@code raft-log.snapshot.dat}),
 * the WAL suffix after it and the anchor that binds the two, frozen at 1.0 (frozen-format-v1 §2.4, §2.8,
 * §2.9; upgrade-capability C0). The checked-in {@code snapshot-fixtures/v1/<posture>/} bytes are what
 * 1.0 writes, produced once by {@link FrozenAtRestFixtures#main}; they are never regenerated or edited.
 *
 * <p>As in {@link WalWireCompatTest}: current code must restore the exact recorded snapshot and suffix
 * (snapshot-join against the anchor, the compacted first record's chain boundary, the blob envelope), and
 * must still write the same bytes from the same inputs. Once a new format version exists the second
 * property applies to the version current code writes; older version directories keep only the first.
 *
 * <p>The blob's {@code data} and {@code clusterConfigData} are opaque at this layer; their own formats
 * are pinned by {@code StateMachineSnapshotWireCompatTest} (config-store) and
 * {@link ConfigChangeWireCompatTest}.
 */
class SnapshotWireCompatTest {

    @ParameterizedTest
    @EnumSource(Posture.class)
    void v1SnapshotRestoresTheExactRecordedState(Posture posture, @TempDir Path dir) {
        copyResource(SNAPSHOT_RESOURCE_ROOT, posture, SNAPSHOT_FILES, dir);

        RaftLog log = new RaftLog(Storage.file(dir), reader(posture), GID);

        assertEquals(SNAPSHOT, log.recoveredSnapshot(), "the snapshot blob, data and cluster config byte-for-byte");
        assertEquals(SNAPSHOT_INDEX, log.snapshotIndex(), "the boundary the anchor and the blob agree on");
        assertEquals(SNAPSHOT_TERM, log.snapshotTerm());
        List<LogEntry> suffix = new java.util.ArrayList<>(SNAPSHOT_PRE_ENTRIES.subList(4, 5));
        suffix.addAll(SNAPSHOT_POST_ENTRIES);
        assertEquals(suffix, log.entriesFrom(SNAPSHOT_INDEX + 1), "the WAL suffix after the snapshot");
        assertEquals(7, log.lastIndex());
        assertEquals(2, log.lastTerm());
        assertTrue(log.anchorExistedAtOpen());
        assertEquals(2, log.recoveredCurrentTerm());
        assertEquals(2, log.recoveredVotedForId());
        assertEquals(7, log.lastDurableIndex());
        // bootstrap, vote@1, head@3, vote@2, head@5, snapshot@4, head@7.
        assertEquals(7, log.anchorSeq());
        log.closeAnchor();

        assertMatchesFixture(dir, SNAPSHOT_RESOURCE_ROOT, posture, SNAPSHOT_FILES, "after restore");
    }

    @ParameterizedTest
    @EnumSource(Posture.class)
    void v1SnapshotArtifactsCarryTheFrozenLayout(Posture posture, @TempDir Path dir) throws Exception {
        copyResource(SNAPSHOT_RESOURCE_ROOT, posture, SNAPSHOT_FILES, dir);

        // Written after the rotation, so every keyed record and the blob carry term 2.
        byte[] blob = Files.readAllBytes(dir.resolve("raft-log.snapshot.dat"));
        assertEnvelopeHeader(blob, RaftArtifactMagic.SNAP_MAGIC, posture, GID, 2, "snapshot blob");
        assertContainerHeader(Files.readAllBytes(dir.resolve("raft-log.wal")), WalContainer.WAL_FILE_MAGIC,
                "raft-log.wal");
        List<byte[]> records = Storage.file(dir).readLog("raft-log");
        assertEquals(3, records.size(), "compaction rewrote the WAL to the suffix after index " + SNAPSHOT_INDEX);
        for (int k = 0; k < records.size(); k++) {
            assertEnvelopeHeader(records.get(k), RaftArtifactMagic.WALE_MAGIC, posture, GID, 2,
                    "WAL record " + (SNAPSHOT_INDEX + 1 + k));
        }
        byte[] anchor = Files.readAllBytes(dir.resolve("raft-anchor"));
        assertEquals(AnchorFile.FILE_SIZE, anchor.length);
        assertContainerHeader(anchor, RaftArtifactMagic.ANCHOR_MAGIC, "raft-anchor");
    }

    @ParameterizedTest
    @EnumSource(Posture.class)
    void currentCodeStillWritesTheV1SnapshotBytes(Posture posture, @TempDir Path dir) {
        Path regenerated = dir.resolve(posture.dir);
        FrozenAtRestFixtures.writeSnapshot(regenerated, posture);

        assertMatchesFixture(regenerated, SNAPSHOT_RESOURCE_ROOT, posture, SNAPSHOT_FILES,
                "snapshot format drift: current code no longer writes the frozen v1 bytes. Revert the change,"
                        + " or introduce a new format version (never edit v1)");
    }

    @ParameterizedTest
    @EnumSource(Posture.class)
    void theSnapshotIsBoundToItsShard(Posture posture, @TempDir Path dir) {
        copyResource(SNAPSHOT_RESOURCE_ROOT, posture, SNAPSHOT_FILES, dir);

        assertThrows(IntegrityException.class, () -> new RaftLog(Storage.file(dir), reader(posture), GID + 1),
                "gid " + GID + "'s snapshot and WAL must not open as another shard");
    }

    @ParameterizedTest
    @EnumSource(Posture.class)
    void theAnchorStillGatesTheFixture(Posture posture, @TempDir Path dir) throws Exception {
        copyResource(SNAPSHOT_RESOURCE_ROOT, posture, SNAPSHOT_FILES, dir);
        Files.delete(dir.resolve("raft-anchor"));

        assertThrows(IntegrityException.class, () -> new RaftLog(Storage.file(dir), reader(posture), GID),
                "a compacted shard whose anchor vanished must refuse to boot, not start fresh");
    }
}
