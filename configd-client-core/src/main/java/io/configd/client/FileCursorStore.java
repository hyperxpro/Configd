package io.configd.client;

import io.configd.common.DurableFiles;
import io.configd.distribution.wire.WatchCursor;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.zip.CRC32C;

/**
 * Durable, crash-atomic CursorStore: one file per key. Format: [8B epoch][4B count]([4B gid][8B S])*[4B CRC32C].
 * A missing file is {@link CursorStore.Status#ABSENT}; a file that exists but is short, torn, CRC-mismatched or
 * structurally invalid is {@link CursorStore.Status#UNREADABLE} (via {@link #loadChecked}) - never conflated with
 * absent. Writes go through {@link DurableFiles#writeAtomically} (fsynced temp, atomic rename, fsynced directory).
 */
public final class FileCursorStore implements CursorStore {

    private final Path dir;

    public FileCursorStore(Path dataDir) {
        this.dir = Objects.requireNonNull(dataDir, "dataDir");
    }

    @Override
    public void save(String key, WatchCursor cursor) {
        Objects.requireNonNull(cursor, "cursor");
        List<WatchCursor.Component> components = cursor.components();
        ByteBuffer body = ByteBuffer.allocate(8 + 4 + components.size() * 12);
        body.putLong(cursor.topologyEpoch());
        body.putInt(components.size());
        for (WatchCursor.Component c : components) {
            body.putInt(c.gid());
            body.putLong(c.s());
        }
        CRC32C crc = new CRC32C();
        crc.update(body.array(), 0, body.position());
        ByteBuffer out = ByteBuffer.allocate(body.position() + 4);
        out.put(body.array(), 0, body.position());
        out.putInt((int) crc.getValue());
        try {
            DurableFiles.writeAtomically(fileFor(key), out.array());
        } catch (IOException e) {
            throw new UncheckedIOException("failed to persist cursor for key " + key, e);
        }
    }

    @Override
    public Optional<WatchCursor> load(String key) {
        Loaded loaded = loadChecked(key);
        return Optional.ofNullable(loaded.cursor());
    }

    @Override
    public Loaded loadChecked(String key) {
        Path target = fileFor(key);
        if (!Files.exists(target)) {
            return Loaded.absent();
        }
        try {
            byte[] data = Files.readAllBytes(target);
            if (data.length < 16) {
                return Loaded.unreadable(target + ": " + data.length + " bytes (< 16)");
            }
            int crcOffset = data.length - 4;
            CRC32C crc = new CRC32C();
            crc.update(data, 0, crcOffset);
            int stored = ByteBuffer.wrap(data, crcOffset, 4).getInt();
            if (stored != (int) crc.getValue()) {
                return Loaded.unreadable(target + ": CRC32C mismatch");
            }
            ByteBuffer buf = ByteBuffer.wrap(data, 0, crcOffset);
            long epoch = buf.getLong();
            int count = buf.getInt();
            if (count < 0 || buf.remaining() != (long) count * 12) {
                return Loaded.unreadable(target + ": component count " + count + " does not match the length");
            }
            List<WatchCursor.Component> components = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                int gid = buf.getInt();
                long s = buf.getLong();
                components.add(new WatchCursor.Component(gid, s));
            }
            return Loaded.present(new WatchCursor(epoch, components));
        } catch (IOException | RuntimeException e) {
            return Loaded.unreadable(target + ": " + e.getMessage());
        }
    }

    /**
     * Safe per-key filename: base64url of UTF-8 key (no path separators, stable across runs).
     */
    private Path fileFor(String key) {
        String encoded = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(key.getBytes(StandardCharsets.UTF_8));
        return dir.resolve("cursor-" + encoded + ".dat");
    }
}
