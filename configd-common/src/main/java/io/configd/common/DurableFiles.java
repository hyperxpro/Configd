package io.configd.common;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Objects;

/**
 * Crash-durable whole-file replacement for small sidecar files (epoch high-water, resume cursors).
 *
 * <p>A temp-file + rename is atomic but not durable: after power loss the rename may be lost (the old content
 * reappears) or may survive while the data blocks were never written (a zero-length or torn target). This helper
 * closes both: the bytes are written to a uniquely named sibling temp file and {@code force(true)}d, the temp is
 * renamed over the target with {@code ATOMIC_MOVE}, and the parent directory is fsynced so the rename itself is
 * durable. A unique temp name keeps two concurrent writers in one directory from interleaving into one temp file.
 */
public final class DurableFiles {

    private DurableFiles() {
    }

    /**
     * Replaces {@code target} with {@code data} durably. Creates the parent directory if absent. On any failure
     * the temp file is removed and the previous {@code target} content (if any) is left in place.
     *
     * @throws IOException if the write, the fsync, the rename, or the directory fsync fails, or if the file
     *                     system cannot rename atomically
     */
    public static void writeAtomically(Path target, byte[] data) throws IOException {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(data, "data");
        Path dir = target.toAbsolutePath().getParent();
        Files.createDirectories(dir);
        Path tmp = Files.createTempFile(dir, "." + target.getFileName() + ".", ".tmp");
        boolean moved = false;
        try {
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buf = ByteBuffer.wrap(data);
                while (buf.hasRemaining()) {
                    ch.write(buf);
                }
                ch.force(true);
            }
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                // A non-atomic replace can leave a truncated target on crash: refuse rather than silently weaken.
                throw new IOException("file system cannot rename atomically in " + dir, e);
            }
            moved = true;
            fsyncDirectory(dir);
        } finally {
            if (!moved) {
                Files.deleteIfExists(tmp);
            }
        }
    }

    /** Upper bound on an owner-tag file; anything larger is not one this class wrote. */
    private static final int MAX_OWNER_TAG_BYTES = 256;

    /**
     * Claims {@code target} for {@code owner} via a sibling {@code <target>.owner} tag file, so two components
     * that happen to use the same file name in a shared directory refuse to read or overwrite each other's file
     * instead of silently mixing two unrelated values. The first claimant writes the tag (exclusively: a hard
     * link of a complete temp file, so a concurrent reader never sees a half-written tag); later claims must
     * match it. A legacy {@code target} with no tag is adopted by its first claimant.
     *
     * @throws IllegalStateException if the tag names a different owner
     * @throws IOException           if the tag cannot be read or created
     */
    public static void claimOwner(Path target, String owner) throws IOException {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(owner, "owner");
        Path tag = target.resolveSibling(target.getFileName() + ".owner");
        byte[] mine = (owner + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (!Files.exists(tag)) {
            Path dir = target.toAbsolutePath().getParent();
            Files.createDirectories(dir);
            Path tmp = Files.createTempFile(dir, "." + tag.getFileName() + ".", ".tmp");
            try {
                try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
                    ch.write(ByteBuffer.wrap(mine));
                    ch.force(true);
                }
                try {
                    Files.createLink(tag, tmp);
                    fsyncDirectory(dir);
                } catch (java.nio.file.FileAlreadyExistsException raced) {
                    // another claimant won; fall through and compare against its tag
                } catch (UnsupportedOperationException | IOException noLinks) {
                    if (!Files.exists(tag)) {
                        Files.write(tag, mine, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                        fsyncDirectory(dir);
                    }
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
        }
        if (Files.size(tag) > MAX_OWNER_TAG_BYTES) {
            throw new IllegalStateException(target + " has an unrecognized owner tag " + tag);
        }
        String existing = new String(Files.readAllBytes(tag), java.nio.charset.StandardCharsets.UTF_8).strip();
        if (!existing.equals(owner)) {
            throw new IllegalStateException(target + " belongs to '" + existing + "' (per " + tag
                    + "); refusing to share it with '" + owner + "' - give each component its own data directory");
        }
    }

    /** Fsyncs a directory so a rename or create inside it survives power loss. */
    public static void fsyncDirectory(Path dir) throws IOException {
        try (FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) {
            ch.force(true);
        }
    }
}
