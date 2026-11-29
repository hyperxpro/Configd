package io.configd.server;

import io.configd.common.kms.KeyId;
import io.configd.common.kms.WrappedKey;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link KmsSealedRootStore} writes the {@code raft-kms-root} carrier's context entries sorted by key. A
 * {@link WrappedKey} holds its context as {@code Map.copyOf}, whose iteration order is seeded per JVM, so
 * the decisive check runs the encoder in fresh JVMs and requires identical output.
 *
 * <p>{@link RaftMessageCodec#encodeCoalescedHeartbeat} is deliberately not canonicalised: it is a transient
 * wire frame whose group order is the sender's (a {@code LinkedHashMap} from the coalescer, not a seeded
 * set), and receivers replay groups in that order ({@code CoalescedHeartbeatCodecTest#groupOrderIsPreserved}).
 */
class CanonicalServerEncodingTest {

    private static final KeyId KEY_ID = new KeyId("vault", "transit/configd", 3);
    private static final byte[] CIPHERTEXT = "sealed-root-ciphertext".getBytes(StandardCharsets.UTF_8);

    @Test
    void sealedRootCarrierWritesContextKeysSorted(@TempDir Path dir) throws Exception {
        Map<String, String> forward = new LinkedHashMap<>();
        forward.put("aad", "node-7");
        forward.put("vaultKey", "configd-root");
        forward.put("vaultMount", "transit");
        Map<String, String> backward = new LinkedHashMap<>();
        backward.put("vaultMount", "transit");
        backward.put("vaultKey", "configd-root");
        backward.put("aad", "node-7");

        byte[] a = sealedRootBytes(dir.resolve("a"), new WrappedKey(KEY_ID, CIPHERTEXT, forward));
        byte[] b = sealedRootBytes(dir.resolve("b"), new WrappedKey(KEY_ID, CIPHERTEXT, backward));

        assertArrayEquals(a, b);
        String text = new String(a, StandardCharsets.ISO_8859_1);
        assertTrue(text.indexOf("aad") < text.indexOf("vaultKey") && text.indexOf("vaultKey") < text.indexOf("vaultMount"),
                "context entries must be written in ascending key order");
        assertEquals(new WrappedKey(KEY_ID, CIPHERTEXT, forward),
                KmsSealedRootStore.read(dir.resolve("a").resolve(KmsSealedRootStore.FILE_NAME)));
    }

    @Test
    void freshJvmsWithDifferentIterationSeedsWriteIdenticalBytes(@TempDir Path dir) throws Exception {
        String here = encodeFromSeededMaps(dir.resolve("here"));
        for (int i = 0; i < 3; i++) {
            String forked = forkMain(ForkedEncoder.class, dir.resolve("fork-" + i));
            assertEquals(here, forked, "a JVM with its own Map.of seed wrote different bytes");
        }
    }

    static final class ForkedEncoder {
        public static void main(String[] args) throws IOException {
            System.out.print(encodeFromSeededMaps(Path.of(args[0])));
        }
    }

    /** The context passes through Map.of iteration order, which is seeded per JVM. */
    static String encodeFromSeededMaps(Path dir) throws IOException {
        WrappedKey wrapped = new WrappedKey(KEY_ID, CIPHERTEXT, Map.of(
                "vaultMount", "transit", "vaultKey", "configd-root", "aad", "node-7", "region", "eu-1"));
        return "sealedRoot=" + HexFormat.of().formatHex(sealedRootBytes(dir, wrapped)) + "\n";
    }

    private static byte[] sealedRootBytes(Path dir, WrappedKey wrapped) throws IOException {
        Files.createDirectories(dir);
        Path file = dir.resolve(KmsSealedRootStore.FILE_NAME);
        KmsSealedRootStore.write(file, wrapped);
        return Files.readAllBytes(file);
    }

    private static String forkMain(Class<?> main, Path arg) throws IOException, InterruptedException {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process p = new ProcessBuilder(java, "--enable-preview", "-cp", System.getProperty("java.class.path"),
                main.getName(), arg.toString()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "forked JVM did not exit");
        assertEquals(0, p.exitValue(), "forked JVM failed; stdout: " + out);
        return out;
    }
}
