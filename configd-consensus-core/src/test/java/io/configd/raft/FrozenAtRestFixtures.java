package io.configd.raft;

import io.configd.common.FixtureKeyManagers;
import io.configd.common.IntegrityEnvelope;
import io.configd.common.SegmentKeyManager;
import io.configd.common.Storage;
import io.configd.common.kms.KeyId;
import io.configd.common.kms.RootKey;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Deterministic generator for the frozen v1 at-rest fixtures replayed by {@link WalWireCompatTest} and
 * {@link SnapshotWireCompatTest}: a real WAL segment ({@code raft-log.wal} + its {@code raft-anchor}) and
 * a real compacted snapshot ({@code raft-log.snapshot.dat} + the WAL suffix + the anchor), written by the
 * production {@link RaftLog} over a real {@code FileStorage}, once per posture.
 *
 * <p>Every input is fixed: the entries, the term/vote history, the gid, the keyring roots (term 1 and a
 * mid-stream rotation to term 2 in the keyed postures), the node key id, and the GCM segmentIds (drawn
 * through {@link FixtureKeyManagers}). Nothing reads a clock. The checked-in bytes under
 * {@code src/test/resources/{wal,snapshot}-fixtures/v1/} were produced by {@link #main} and are frozen:
 * the tests regenerate into a scratch directory and require byte equality, they never rewrite the
 * resources.
 */
final class FrozenAtRestFixtures {

    /** The at-rest postures a node can run in, by the {@link IntegrityEnvelope} algId it stamps. */
    enum Posture {
        KEYLESS("keyless", IntegrityEnvelope.ALG_NONE),
        HMAC("hmac", IntegrityEnvelope.ALG_HMAC_SHA256),
        GCM("gcm", IntegrityEnvelope.ALG_AES256_GCM);

        final String dir;
        final byte algId;

        Posture(String dir, byte algId) {
            this.dir = dir;
            this.algId = algId;
        }

        boolean keyed() {
            return this != KEYLESS;
        }
    }

    static final String FORMAT_VERSION_DIR = "v1";
    static final String WAL_RESOURCE_ROOT = "wal-fixtures/" + FORMAT_VERSION_DIR;
    static final String SNAPSHOT_RESOURCE_ROOT = "snapshot-fixtures/" + FORMAT_VERSION_DIR;

    static final List<String> WAL_FILES = List.of("raft-log.wal", "raft-anchor");
    static final List<String> SNAPSHOT_FILES = List.of("raft-log.wal", "raft-anchor", "raft-log.snapshot.dat");

    /** Non-zero so a scopeId byte-order or width error cannot hide behind an all-zero field. */
    static final int GID = 1;

    /** Production derives the node key id from the signing key's UUID string; this is a fixed one. */
    static final byte[] NODE_KEY_ID =
            "3f6c2a1e-7b4d-4e8a-9c05-1d2e3f405162".getBytes(StandardCharsets.UTF_8);

    static final int VOTE_TERM_1 = 1;
    static final int VOTE_TERM_2 = 2;

    /** Entries 1-3 are written under keyring term 1, entries 4 onward under term 2 (keyed postures). */
    static final List<LogEntry> WAL_ENTRIES = List.of(
            LogEntry.noop(1, 1),
            new LogEntry(2, 1, utf8("PUT cfg/alpha v-alpha-1")),
            new LogEntry(3, 1, utf8("PUT cfg/beta v-beta-1")),
            LogEntry.noop(4, 2),
            new LogEntry(5, 2, utf8("PUT cfg/alpha v-alpha-2")),
            new LogEntry(6, 2, utf8("DEL cfg/beta")));

    static final int ROTATE_AFTER_INDEX = 3;

    /** Snapshot fixture: entries 1-5, a snapshot at 4, then entries 6-7 appended after compaction. */
    static final long SNAPSHOT_INDEX = 4;
    static final long SNAPSHOT_TERM = 2;
    static final SnapshotState SNAPSHOT = new SnapshotState(
            utf8("state-machine@4 {cfg/alpha=v-alpha-1}"), SNAPSHOT_INDEX, SNAPSHOT_TERM,
            utf8("cluster-config@4 voters=[1,2,3]"));
    static final List<LogEntry> SNAPSHOT_PRE_ENTRIES = WAL_ENTRIES.subList(0, 5);
    static final List<LogEntry> SNAPSHOT_POST_ENTRIES = List.of(
            new LogEntry(6, 2, utf8("PUT cfg/gamma v-gamma-1")),
            new LogEntry(7, 2, utf8("PUT cfg/alpha v-alpha-3")));

    private FrozenAtRestFixtures() {}

    static RootKey root(int term) {
        return new RootKey(sha256(utf8("configd/fixture/v1/root/" + term)), new KeyId("local", "fixture", term));
    }

    /** The envelope a restarted node of this posture reads with: the public boot path over both terms. */
    static IntegrityEnvelope reader(Posture posture) {
        return switch (posture) {
            case KEYLESS -> IntegrityEnvelope.keyless();
            case HMAC -> IntegrityEnvelope.hmac(
                    SegmentKeyManager.overTerms(List.of(root(1), root(2)), 2, NODE_KEY_ID));
            case GCM -> IntegrityEnvelope.encrypting(
                    SegmentKeyManager.overTerms(List.of(root(1), root(2)), 2, NODE_KEY_ID), true);
        };
    }

    /** Writes the WAL fixture for {@code posture} into the empty directory {@code dir}. */
    static void writeWal(Path dir, Posture posture) {
        Writer w = new Writer(dir, posture);
        w.log.persistTermVote(1, VOTE_TERM_1);
        w.log.appendAll(WAL_ENTRIES.subList(0, ROTATE_AFTER_INDEX));
        w.rotateToTerm2();
        w.log.persistTermVote(2, VOTE_TERM_2);
        w.log.appendAll(WAL_ENTRIES.subList(ROTATE_AFTER_INDEX, WAL_ENTRIES.size()));
        w.log.closeAnchor();
    }

    /** Writes the snapshot fixture for {@code posture} into the empty directory {@code dir}. */
    static void writeSnapshot(Path dir, Posture posture) {
        Writer w = new Writer(dir, posture);
        w.log.persistTermVote(1, VOTE_TERM_1);
        w.log.appendAll(SNAPSHOT_PRE_ENTRIES.subList(0, ROTATE_AFTER_INDEX));
        w.rotateToTerm2();
        w.log.persistTermVote(2, VOTE_TERM_2);
        w.log.appendAll(SNAPSHOT_PRE_ENTRIES.subList(ROTATE_AFTER_INDEX, SNAPSHOT_PRE_ENTRIES.size()));
        // RaftNode's order: the blob is durable before compaction drops the WAL prefix it replaces.
        w.log.persistSnapshot(SNAPSHOT);
        w.log.compact(SNAPSHOT_INDEX, SNAPSHOT_TERM);
        w.log.appendAll(SNAPSHOT_POST_ENTRIES);
        w.log.closeAnchor();
    }

    /** Copies a checked-in fixture from the test classpath into {@code dir}. */
    static void copyResource(String resourceRoot, Posture posture, List<String> files, Path dir) {
        try {
            Files.createDirectories(dir);
            for (String name : files) {
                String resource = resourceRoot + "/" + posture.dir + "/" + name;
                try (InputStream in = FrozenAtRestFixtures.class.getClassLoader().getResourceAsStream(resource)) {
                    if (in == null) {
                        throw new IllegalStateException("frozen fixture missing from the test classpath: " + resource);
                    }
                    Files.write(dir.resolve(name), in.readAllBytes());
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Seeds a NEW format-version directory, e.g. {@code src/test/resources/wal-fixtures/v1}. Refuses to
     * touch a directory that already exists: a released version's fixtures are never regenerated.
     *
     * <p>Usage: {@code FrozenAtRestFixtures <walVersionDir> <snapshotVersionDir>}
     */
    public static void main(String[] args) throws IOException {
        if (args.length != 2) {
            throw new IllegalArgumentException("usage: FrozenAtRestFixtures <walVersionDir> <snapshotVersionDir>");
        }
        Path walRoot = Path.of(args[0]);
        Path snapRoot = Path.of(args[1]);
        for (Path root : List.of(walRoot, snapRoot)) {
            if (Files.exists(root)) {
                throw new IllegalStateException(root + " already exists; frozen fixtures are never regenerated");
            }
        }
        for (Posture p : Posture.values()) {
            writeWal(walRoot.resolve(p.dir), p);
            writeSnapshot(snapRoot.resolve(p.dir), p);
        }
        System.out.println("wrote " + walRoot + " and " + snapRoot);
    }

    /**
     * Pins the frozen IntegrityEnvelope v3 header of one at-rest record without going through the reader:
     * {@code [magic:4][formatVersion:2 = 3][algId:1][reserved:1 = 0][scopeId:4]}, then {@code [keyTerm:4]}
     * in the keyed postures.
     */
    static void assertEnvelopeHeader(byte[] record, int magic, Posture posture, int scopeId, int keyTerm,
                                     String what) {
        ByteBuffer buf = ByteBuffer.wrap(record);
        assertEquals(magic, buf.getInt(), what + ": magic");
        assertEquals(IntegrityEnvelope.FORMAT_VERSION, buf.getShort(),
                what + ": envelope formatVersion");
        assertEquals(posture.algId, buf.get(), what + ": algId");
        assertEquals(0, buf.get(), what + ": reserved byte");
        assertEquals(scopeId, buf.getInt(), what + ": scopeId");
        if (posture.keyed()) {
            assertEquals(keyTerm, buf.getInt(), what + ": keyTerm");
        }
    }

    /** The frozen 8-byte container header: {@code [magic:4][fileVersion:1 = 1][flags:1 = 0][reserved:2 = 0]}. */
    static void assertContainerHeader(byte[] file, int magic, String what) {
        ByteBuffer buf = ByteBuffer.wrap(file);
        assertEquals(magic, buf.getInt(), what + ": container magic");
        assertEquals(1, buf.get(), what + ": container fileVersion");
        assertEquals(0, buf.get(), what + ": container flags");
        assertEquals(0, buf.getShort(), what + ": container reserved");
    }

    /** Asserts every file in {@code dir} equals the checked-in fixture byte-for-byte, and nothing else exists. */
    static void assertMatchesFixture(Path dir, String resourceRoot, Posture posture, List<String> files,
                                     String why) {
        try (var listing = Files.list(dir)) {
            List<String> present = listing.map(p -> p.getFileName().toString()).sorted().toList();
            assertEquals(files.stream().sorted().toList(), present,
                    why + ": the " + posture.dir + " fixture directory's file set");
            Path fixture = dir.resolveSibling(dir.getFileName() + "-checked-in");
            copyResource(resourceRoot, posture, files, fixture);
            for (String name : files) {
                byte[] expected = Files.readAllBytes(fixture.resolve(name));
                byte[] actual = Files.readAllBytes(dir.resolve(name));
                assertArrayEquals(expected, actual,
                        why + ": " + resourceRoot + "/" + posture.dir + "/" + name + " (first difference at byte "
                                + Arrays.mismatch(expected, actual) + ")");
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static final class Writer {
        final RaftLog log;
        private final SegmentKeyManager keys;

        Writer(Path dir, Posture posture) {
            try (var existing = Files.exists(dir) ? Files.list(dir) : java.util.stream.Stream.<Path>empty()) {
                if (existing.findAny().isPresent()) {
                    throw new IllegalStateException("fixture directory must be empty: " + dir);
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            this.keys = posture.keyed()
                    ? FixtureKeyManagers.deterministic(List.of(root(1)), 1, NODE_KEY_ID)
                    : null;
            IntegrityEnvelope env = switch (posture) {
                case KEYLESS -> IntegrityEnvelope.keyless();
                case HMAC -> IntegrityEnvelope.hmac(keys);
                case GCM -> IntegrityEnvelope.encrypting(keys);
            };
            this.log = new RaftLog(Storage.file(dir), env, GID);
        }

        void rotateToTerm2() {
            if (keys != null) {
                keys.rotateTo(root(2));
            }
        }
    }

    static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static byte[] sha256(byte[] in) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(in);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
