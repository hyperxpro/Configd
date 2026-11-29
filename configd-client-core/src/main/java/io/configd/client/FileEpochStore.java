package io.configd.client;

import io.configd.common.DurableFiles;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.zip.CRC32C;

/**
 * Durable, crash-atomic EpochStore: one 12-byte file [8B epoch][4B CRC32C] per shard. Shard 0 is
 * {@value #EPOCH_LOCK_FILENAME} (the historical single-file layout, unchanged); shard {@code g > 0} is
 * {@code epoch-<g>.lock} with the identical layout, and a persisted watch's own per-shard high-water is
 * {@code epoch-w-<base64url(watchKey)>-<g>.lock}, again the identical layout. A missing file reads as 0. A file that
 * exists but is damaged (wrong size, CRC mismatch, negative value) fails closed ({@link IllegalStateException}) -
 * including {@value #EPOCH_LOCK_FILENAME}, which used to demote to 0: every one of these is a replay floor (for
 * full_chain_verify, the floor a base must clear, W8-4b), and reading a lost floor as 0 would silently reopen the
 * replay window. Since the writes became durable a damaged file means tampering or media failure, never a crash. Writes go through {@link DurableFiles#writeAtomically} (fsynced temp,
 * atomic rename, fsynced directory) and never lower the stored value.
 *
 * <p>The edge cache's {@code DeltaApplier} writes a file of the same name and layout. The client claims
 * {@value #EPOCH_LOCK_FILENAME} with an owner tag ({@link DurableFiles#claimOwner}) so a data directory shared with
 * an edge cache fails loudly instead of letting the two overwrite each other's replay high-water.
 */
public final class FileEpochStore implements EpochStore {

    public static final String EPOCH_LOCK_FILENAME = "epoch.lock";
    /** The owner tag written next to {@value #EPOCH_LOCK_FILENAME}. */
    public static final String OWNER = "configd-client";
    private static final int EPOCH_LOCK_BYTES = 12;

    private final Path dir;
    private boolean claimed; // guarded by this

    public FileEpochStore(Path dataDir) {
        this.dir = Objects.requireNonNull(dataDir, "dataDir");
    }

    /** The file holding shard {@code gid}'s high-water. */
    public static String fileNameFor(int gid) {
        return gid == 0 ? EPOCH_LOCK_FILENAME : "epoch-" + Integer.toUnsignedString(gid) + ".lock";
    }

    /** The file holding one persisted watch's high-water for shard {@code gid} (same 12-byte layout). */
    public static String fileNameFor(String watchKey, int gid) {
        String encoded = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(watchKey.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return "epoch-w-" + encoded + "-" + Integer.toUnsignedString(gid) + ".lock";
    }

    @Override
    public long load() {
        return load(0);
    }

    @Override
    public void save(long epoch) {
        save(0, epoch);
    }

    @Override
    public synchronized long load(int gid) {
        if (!Files.isDirectory(dir)) {
            return 0L;
        }
        claim();
        return readStrict(dir.resolve(fileNameFor(gid)));
    }

    @Override
    public synchronized void save(int gid, long epoch) {
        write(dir.resolve(fileNameFor(gid)), epoch);
    }

    @Override
    public synchronized long load(String watchKey, int gid) {
        if (!Files.isDirectory(dir)) {
            return 0L;
        }
        claim();
        return readStrict(dir.resolve(fileNameFor(watchKey, gid)));
    }

    @Override
    public synchronized void save(String watchKey, int gid, long epoch) {
        write(dir.resolve(fileNameFor(watchKey, gid)), epoch);
    }

    private void write(Path path, long epoch) {
        if (epoch < 0) {
            throw new IllegalArgumentException("epoch must be non-negative: " + epoch);
        }
        claim();
        if (epoch <= read(path)) {
            return; // a high-water never moves backwards, whatever order concurrent verifiers persist in
        }
        ByteBuffer buf = ByteBuffer.allocate(EPOCH_LOCK_BYTES);
        buf.putLong(epoch);
        CRC32C crc = new CRC32C();
        crc.update(buf.array(), 0, 8);
        buf.putInt((int) crc.getValue());
        try {
            DurableFiles.writeAtomically(path, buf.array());
        } catch (IOException e) {
            throw new UncheckedIOException("failed to persist epoch high-water to " + path, e);
        }
    }

    private void claim() {
        if (claimed) {
            return;
        }
        try {
            DurableFiles.claimOwner(dir.resolve(EPOCH_LOCK_FILENAME), OWNER);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to claim " + dir.resolve(EPOCH_LOCK_FILENAME), e);
        }
        claimed = true;
    }

    private static long readStrict(Path path) {
        if (!Files.exists(path)) {
            return 0L;
        }
        long v = read(path);
        if (v == 0L && !isValidZero(path)) {
            throw new IllegalStateException("epoch high-water file " + path + " exists but is unreadable (wrong"
                    + " size, CRC mismatch, or a negative value): refusing to read it as 0, which would silently"
                    + " reopen the replay window (RFC 02 W8-4b). Writes are crash-atomic, so this is tampering or"
                    + " media failure, not a crash. Recovery (and its security cost): see"
                    + " docs/operations/known-limitations.md#a-damaged-client-replay-floor-fails-closed.");
        }
        return v;
    }

    private static boolean isValidZero(Path path) {
        try {
            byte[] data = Files.readAllBytes(path);
            if (data.length != EPOCH_LOCK_BYTES || ByteBuffer.wrap(data).getLong() != 0L) {
                return false;
            }
            CRC32C crc = new CRC32C();
            crc.update(data, 0, 8);
            return ByteBuffer.wrap(data, 8, 4).getInt() == (int) crc.getValue();
        } catch (IOException e) {
            return false;
        }
    }

    private static long read(Path path) {
        if (!Files.exists(path)) {
            return 0L;
        }
        try {
            byte[] data = Files.readAllBytes(path);
            if (data.length != EPOCH_LOCK_BYTES) {
                return 0L;
            }
            ByteBuffer buf = ByteBuffer.wrap(data);
            long epoch = buf.getLong();
            int storedCrc = buf.getInt();
            CRC32C crc = new CRC32C();
            crc.update(data, 0, 8);
            if (storedCrc != (int) crc.getValue() || epoch < 0) {
                return 0L;
            }
            return epoch;
        } catch (IOException e) {
            return 0L;
        }
    }
}
