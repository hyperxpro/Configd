package io.configd.server;

import io.configd.common.kms.KeyId;
import io.configd.common.kms.WrappedKey;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;


final class KmsSealedRootStore {

    
    static final String FILE_NAME = "raft-kms-root";

    
    private static final int MAGIC = 0x524B_4D53;
    private static final short FORMAT_VERSION = 1;

    private KmsSealedRootStore() {
    }

    
    static boolean exists(Path file) {
        return Files.isRegularFile(file);
    }

    
    static void write(Path file, WrappedKey wrapped) {
        write(file, wrapped, KmsSealedRootStore::fsyncDir);
    }

    /** The directory-fsync step, injectable so a test can make it fail. */
    @FunctionalInterface
    interface DirSync {
        void force(Path dir) throws IOException;
    }

    static void write(Path file, WrappedKey wrapped, DirSync dirSync) {
        byte[] body = encode(wrapped);
        Path dir = file.toAbsolutePath().getParent();
        Path tmp = file.resolveSibling(FILE_NAME + ".tmp");
        try {
            try (FileChannel ch = FileChannel.open(tmp,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(body);
                while (buf.hasRemaining()) {
                    ch.write(buf);
                }
                ch.force(true);
            }
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            // Without the directory fsync the rename may not survive a crash. The provider has already sealed a
            // fresh custody secret by now, so a boot that went on would mint the keyring under a secret whose
            // only carrier can vanish - every root then unrecoverable. Fail closed instead: this boot aborts
            // before any keyring exists, and the next one starts clean or re-reads the carrier.
            dirSync.force(dir);
        } catch (IOException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
            }
            throw new UncheckedIOException("failed to persist the KMS sealed-root carrier at " + file, e);
        }
    }

    
    static WrappedKey read(Path file) {
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to read the KMS sealed-root carrier at " + file, e);
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            int magic = in.readInt();
            if (magic != MAGIC) {
                throw new IllegalStateException("KMS sealed-root file " + file + " has bad magic 0x"
                        + Integer.toHexString(magic) + " (expected RKMS) - refusing to start");
            }
            short fmt = in.readShort();
            if (fmt != FORMAT_VERSION) {
                throw new IllegalStateException("KMS sealed-root file " + file + " has unsupported format "
                        + fmt + " (expected " + FORMAT_VERSION + ") - refusing to start");
            }
            String providerType = in.readUTF();
            String reference = in.readUTF();
            int keyVersion = in.readInt();
            int contextCount = in.readUnsignedShort();
            Map<String, String> context = new LinkedHashMap<>(Math.max(4, contextCount * 2));
            for (int i = 0; i < contextCount; i++) {
                String k = in.readUTF();
                String v = in.readUTF();
                context.put(k, v);
            }
            int cipherLen = in.readInt();
            if (cipherLen < 0 || cipherLen > (1 << 20)) {
                throw new IllegalStateException("KMS sealed-root file " + file + " has implausible ciphertext"
                        + " length " + cipherLen + " - refusing to start");
            }
            byte[] ciphertext = new byte[cipherLen];
            in.readFully(ciphertext);
            if (in.read() != -1) {
                throw new IllegalStateException("KMS sealed-root file " + file + " has trailing bytes"
                        + " - refusing to start");
            }
            return new WrappedKey(new KeyId(providerType, reference, keyVersion), ciphertext, context);
        } catch (EOFException e) {
            throw new IllegalStateException("KMS sealed-root file " + file + " is truncated - refusing to start", e);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to parse the KMS sealed-root carrier at " + file, e);
        }
    }

    private static byte[] encode(WrappedKey wrapped) {
        KeyId keyId = wrapped.keyId();
        byte[] ciphertext = wrapped.ciphertext();
        Map<String, String> context = wrapped.context();
        if (context.size() > 0xFFFF) {
            throw new IllegalArgumentException("too many context entries: " + context.size());
        }
        ByteArrayOutputStream buf = new ByteArrayOutputStream(64 + ciphertext.length);
        try (DataOutputStream out = new DataOutputStream(buf)) {
            out.writeInt(MAGIC);
            out.writeShort(FORMAT_VERSION);
            out.writeUTF(keyId.providerType());
            out.writeUTF(keyId.reference());
            out.writeInt(keyId.version());
            out.writeShort(context.size());
            // WrappedKey holds a Map.copyOf, whose iteration order is seeded per JVM; write sorted by key.
            for (Map.Entry<String, String> e : new java.util.TreeMap<>(context).entrySet()) {
                out.writeUTF(e.getKey());
                out.writeUTF(e.getValue());
            }
            out.writeInt(ciphertext.length);
            out.write(ciphertext);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to encode the KMS sealed-root carrier", e);
        }
        return buf.toByteArray();
    }

    private static void fsyncDir(Path dir) throws IOException {
        if (dir == null) {
            return;
        }
        // Propagates, like FileStorage.sync() and FileAnchorIO: a filesystem that rejects directory fsync
        // cannot host the WAL or the keyring either, so there is no benign-quirk case to tolerate here.
        try (FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) {
            ch.force(true);
        }
    }
}
