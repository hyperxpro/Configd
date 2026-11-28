package io.configd.server;

import com.sun.net.httpserver.HttpServer;

import io.configd.common.IntegrityEnvelope;
import io.configd.common.kms.KeyId;
import io.configd.common.kms.WrappedKey;
import io.configd.store.SigningKeyStore;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.MessageFormat;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The at-rest boot sequence keeps custody intact against a misconfigured flag, a switched provider, a rogue
 * KMS, and a hostile carrier on disk. The KMS cases drive the REAL {@code vault-transit} provider (discovered
 * through ServiceLoader, exactly as production) against an in-process Vault double that can turn rogue.
 */
class KmsBootCustodyIntegrityTest {

    private static final String ENABLE = "configd.raft.encryption.enabled";
    private static final String PROVIDER = "configd.raft.encryption.kms.provider";
    private static final String[] VAULT_PROPS = {"configd.kms.vault.address", "configd.kms.vault.transit.key.name",
            "configd.kms.vault.auth.method", "configd.kms.vault.auth.token", "configd.kms.vault.timeout.ms"};
    private static final int WAL_MAGIC = 0x5257_414C;
    private static final byte[] SECRET = "customer-db-password=hunter2-SENTINEL".getBytes(StandardCharsets.UTF_8);

    private ScriptedVault vault;

    @BeforeEach
    void startVault() throws IOException {
        vault = new ScriptedVault();
    }

    @AfterEach
    void cleanUp() {
        vault.close();
        System.clearProperty(ENABLE);
        System.clearProperty(PROVIDER);
        for (String p : VAULT_PROPS) {
            System.clearProperty(p);
        }
    }

    private void useVault() {
        System.setProperty(ENABLE, "true");
        System.setProperty(PROVIDER, "vault-transit");
        System.setProperty("configd.kms.vault.address", vault.url());
        System.setProperty("configd.kms.vault.transit.key.name", "configd-root-kek");
        System.setProperty("configd.kms.vault.auth.method", "token");
        System.setProperty("configd.kms.vault.auth.token", "hvs.boot-test-token");
        // Generous: these are not latency tests, and a starved test JVM can take seconds per loopback call.
        System.setProperty("configd.kms.vault.timeout.ms", "60000");
    }

    private static IntegrityEnvelope boot(Path keyFile, Path dataDir) throws Exception {
        return ConfigdServer.deriveRaftIntegrityEnvelope(SigningKeyStore.loadOrCreate(keyFile), keyFile, dataDir);
    }

    // ------------------------------------------------------------------ flags and provider switches

    /** A trailing newline on the encryption flag (a YAML block scalar, echo into an env file) keeps it ON. */
    @Test
    void anEncryptedNodeIsNotSilentlyDowngradedToPlaintextByAWhitespaceFlag(@TempDir Path root) throws Exception {
        Path keyFile = root.resolve("secrets").resolve("signing-key.bin");
        Path dataDir = root.resolve("data");
        System.setProperty(ENABLE, "true");
        assertTrue(boot(keyFile, dataDir).isEncrypting());

        System.setProperty(ENABLE, "true\n");
        IntegrityEnvelope second = boot(keyFile, dataDir);
        assertTrue(second.isEncrypting(), "'true\\n' must read as true, not as plaintext at rest");
        assertEquals(-1, indexOf(second.wrap(WAL_MAGIC, 0, SECRET), SECRET), "the record is not plaintext");

        System.setProperty(ENABLE, "yes");
        assertThrows(RuntimeException.class, () -> boot(keyFile, dataDir),
                "an unparseable flag refuses the boot instead of reading as off");
    }

    /** A node whose custody an external provider sealed is never re-booted under 'local' custody. */
    @Test
    void aVaultSealedNodeIsNotSilentlySwitchedToLocalCustody(@TempDir Path root) throws Exception {
        Path keyFile = root.resolve("secrets").resolve("signing-key.bin");
        Path dataDir = root.resolve("data");
        Files.createDirectories(dataDir);
        KmsSealedRootStore.write(dataDir.resolve(KmsSealedRootStore.FILE_NAME),
                new WrappedKey(new KeyId("vault-transit", "transit/configd-root-kek", 1),
                        "vault:v1:abc123DEF".getBytes(StandardCharsets.UTF_8), Map.of("aad", "node-9")));
        System.setProperty(ENABLE, "true"); // provider unset -> 'local'
        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> boot(keyFile, dataDir));
        assertTrue(refused.getMessage().contains("vault-transit"), refused.getMessage());
        assertFalse(Files.exists(dataDir.resolve("raft-keyring")), "no local keyring may be minted over it");
    }

    // ------------------------------------------------------------------ a rogue KMS

    /**
     * The claim threat-model 7.1 rests on: a KMS that answers unseal with a secret of its choosing cannot take
     * over an existing node, because K_keyringMac is HKDF-derived from the custody secret, so the persisted
     * keyring's MAC fails under the chosen one. Boot is refused and the data directory is left byte-for-byte
     * as it was. (AAD does not provide this: the rogue server simply ignores it.)
     */
    @Test
    void aRogueKmsAnsweringUnsealOnAnExistingKeyringIsRefusedAndWritesNothing(@TempDir Path root) throws Exception {
        Path keyFile = root.resolve("secrets").resolve("signing-key.bin");
        Path dataDir = root.resolve("data");
        useVault();
        IntegrityEnvelope honest = boot(keyFile, dataDir);
        byte[] record = honest.wrap(WAL_MAGIC, 0, SECRET);
        assertTrue(Files.exists(dataDir.resolve("raft-keyring")) && Files.exists(dataDir.resolve("raft-kms-root")));
        assertArrayEquals(SECRET, boot(keyFile, dataDir).unwrap(WAL_MAGIC, 0, record), "control: honest restart");

        Map<String, byte[]> before = snapshot(dataDir);
        vault.turnRogue(filled(32, (byte) 0x41));
        RuntimeException refused = assertThrows(RuntimeException.class, () -> boot(keyFile, dataDir),
                "a rogue-chosen custody secret must not unlock the node");
        assertTrue(vault.rogueAnswers() > 0, "the rogue really answered the unseal");
        assertTrue(String.valueOf(refused.getMessage()).contains("keyring"), refused.getMessage());
        assertDirUnchanged(before, snapshot(dataDir));
    }

    /**
     * The window threat-model 7.1 describes: until the first keyring exists - a crash between persisting the
     * sealed-root carrier and minting the keyring - nothing authenticates the unsealed secret, so a rogue KMS
     * answering THAT unseal chooses the keys the new keyring is minted under. Pinned so the model and the code
     * cannot drift apart silently; closing the window means changing this test and the model together.
     */
    @Test
    void beforeAnyKeyringExistsNothingAuthenticatesTheUnsealedSecret(@TempDir Path root) throws Exception {
        Path keyFile = root.resolve("secrets").resolve("signing-key.bin");
        Path dataDir = root.resolve("data");
        useVault();
        boot(keyFile, dataDir);
        Files.delete(dataDir.resolve("raft-keyring")); // = the crash between carrier write and keyring mint
        vault.turnRogue(filled(32, (byte) 0x41));
        IntegrityEnvelope env = boot(keyFile, dataDir);
        assertTrue(env.isEncrypting() && vault.rogueAnswers() > 0 && Files.exists(dataDir.resolve("raft-keyring")),
                "the documented first-boot window: a keyring is minted under the rogue-chosen secret");
    }

    // ------------------------------------------------------------------ hostile carrier contents

    @Test
    void aCarrierKeyReferenceCannotForgeALogLine(@TempDir Path root) throws Exception {
        Path keyFile = root.resolve("secrets").resolve("signing-key.bin");
        Path dataDir = root.resolve("data");
        Files.createDirectories(dataDir);
        String forged = "transit/k\r\nSEVERE: forged record second‮line";
        KmsSealedRootStore.write(dataDir.resolve(KmsSealedRootStore.FILE_NAME),
                new WrappedKey(new KeyId("vault-transit", forged, 1),
                        ("vault:v1:" + Base64.getEncoder().encodeToString(filled(32, (byte) 7)))
                                .getBytes(StandardCharsets.UTF_8), Map.of()));
        useVault();
        Logger log = Logger.getLogger(ConfigdServer.class.getName());
        List<String> lines = new CopyOnWriteArrayList<>();
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord r) {
                lines.add(r.getParameters() == null ? r.getMessage()
                        : MessageFormat.format(r.getMessage(), r.getParameters()));
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        log.addHandler(capture);
        try {
            boot(keyFile, dataDir);
        } finally {
            log.removeHandler(capture);
        }
        String unsealed = lines.stream().filter(l -> l.contains("custody unsealed")).findFirst()
                .orElseThrow(() -> new AssertionError("no unseal log line in " + lines));
        assertFalse(unsealed.chars().anyMatch(c -> c == '\r' || c == '\n' || c == 0x2028 || c == 0x202E), unsealed);
        assertTrue(unsealed.contains("transit/k\\u000d\\u000aSEVERE: forged record\\u2028second\\u202eline"),
                "the reference is kept, escaped: " + unsealed);
    }

    @Test
    void loggableEscapesControlsSeparatorsAndBidiAndCapsTheLength() {
        assertEquals("plain-ref#1", ConfigdServer.loggable("plain-ref#1"));
        assertEquals("a\\u000d\\u000ab\\u0000c\\u007fd\\u0085e\\u2029f\\u2066g",
                ConfigdServer.loggable("a\r\nb\u0000c\u007fd\u0085e f⁦g"));
        String capped = ConfigdServer.loggable("x".repeat(10_000));
        assertTrue(capped.length() < 300 && capped.endsWith("(10000 chars)"), capped);
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> ConfigdServer.requireCarrierSealedBy(
                "local", new WrappedKey(new KeyId("vault\r\nINFO: ok", "r", 1), new byte[0], Map.of()), Path.of("x")));
        assertFalse(e.getMessage().contains("\r") || e.getMessage().contains("\n"), e.getMessage());
    }

    // ------------------------------------------------------------------ helpers

    private static byte[] filled(int n, byte b) {
        byte[] out = new byte[n];
        Arrays.fill(out, b);
        return out;
    }

    private static Map<String, byte[]> snapshot(Path dir) throws IOException {
        Map<String, byte[]> out = new TreeMap<>();
        try (Stream<Path> files = Files.walk(dir)) {
            for (Path p : (Iterable<Path>) files::iterator) {
                if (Files.isRegularFile(p)) {
                    out.put(dir.relativize(p).toString(), Files.readAllBytes(p));
                }
            }
        }
        return out;
    }

    private static void assertDirUnchanged(Map<String, byte[]> before, Map<String, byte[]> after) {
        assertEquals(before.keySet(), after.keySet(), "no file may be created or removed");
        for (String f : before.keySet()) {
            assertArrayEquals(before.get(f), after.get(f), f + " was modified");
        }
    }

    private static int indexOf(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    /**
     * A Vault Transit double for boot tests. Honest mode seals by base64 pass-through (the boot path only
     * needs a faithful round-trip, not cryptography); rogue mode answers every decrypt with a chosen secret.
     */
    private static final class ScriptedVault implements AutoCloseable {
        private static final Pattern PLAINTEXT = Pattern.compile("\"plaintext\":\"([^\"]*)\"");
        private static final Pattern CIPHERTEXT = Pattern.compile("\"ciphertext\":\"vault:v1:([^\"]*)\"");

        private final HttpServer server;
        private volatile byte[] rogue;
        private volatile int rogueAnswers;

        ScriptedVault() throws IOException {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/", ex -> {
                String path = ex.getRequestURI().getPath();
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String reply;
                if (path.endsWith("/sys/health")) {
                    reply = "{}";
                } else if (path.contains("/encrypt/")) {
                    Matcher m = PLAINTEXT.matcher(body);
                    reply = m.find() ? "{\"data\":{\"ciphertext\":\"vault:v1:" + m.group(1) + "\"}}" : "{}";
                } else if (path.contains("/decrypt/")) {
                    Matcher m = CIPHERTEXT.matcher(body);
                    String pt = m.find() ? m.group(1) : "";
                    if (rogue != null) {
                        rogueAnswers++;
                        pt = Base64.getEncoder().encodeToString(rogue);
                    }
                    reply = "{\"data\":{\"plaintext\":\"" + pt + "\"}}";
                } else {
                    reply = "{}";
                }
                byte[] b = reply.getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, b.length);
                ex.getResponseBody().write(b);
                ex.close();
            });
            server.start();
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        void turnRogue(byte[] chosen) {
            rogue = chosen.clone();
        }

        int rogueAnswers() {
            return rogueAnswers;
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
