package io.configd.kms.azure;

import io.configd.common.kms.KmsBootContext;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Independent review PoC (round 2). The JVM-wide logging refusal covers {@code jdk.httpclient.HttpClient.log} only.
 * {@code -Djavax.net.debug} with {@code all} or {@code plaintext} (and an empty value, which routes to the
 * {@code javax.net.ssl} System.Logger with every option on) makes JSSE hex-dump each TLS record's PLAINTEXT
 * ({@code sun.security.ssl.SSLCipher}, "Plaintext before ENCRYPTION"/"after DECRYPTION"). That is every request
 * header (the bearer token), and the wrap/unwrap bodies (K in base64url). The switch is read once at
 * {@code SSLLogger} class init. Both tests assert the secure behaviour, so they FAIL on 69ee9f2.
 */
class AzureKeyVaultJvmTlsDebugTest {

    private static final Pattern DUMP_LINE = Pattern.compile("^\\s*[0-9A-Fa-f]{4}: (.*)$");

    /** A non-loopback vault, with a key version so that only the switch can refuse it. */
    private static final Map<String, String> VAULT = Map.of(AzureKeyVaultConfig.PREFIX + "key.id",
            "https://configd-review.vault.azure.net/keys/custody/" + Providers.SOME_VERSION);

    @Test
    void javaxNetDebugPlaintextIsRefusedLikeHeaderLogging() {
        for (String arg : List.of("-Djavax.net.debug=all", "-Djavax.net.debug=ssl:record:plaintext",
                "-Djavax.net.debug=")) {
            assertThrows(io.configd.common.config.ConfigException.class,
                    () -> AzureKeyVaultConfig.parse(new MapConfig(VAULT), new KmsBootContext("n"),
                            FixedSwitches.launchedWith(arg)),
                    arg + " dumps decrypted TLS records (bearer token, K) yet the provider builds for a"
                            + " non-loopback vault");
        }
        // Control: the same config builds without the switch, and with a TLS debug setting that dumps no plaintext.
        AzureKeyVaultConfig.parse(new MapConfig(VAULT), new KmsBootContext("n"), FixedSwitches.none());
        AzureKeyVaultConfig.parse(new MapConfig(VAULT), new KmsBootContext("n"),
                FixedSwitches.launchedWith("-Djavax.net.debug=ssl:handshake"));
    }

    @Test
    void underJavaxNetDebugTheBearerTokenReachesTheLog() throws Exception {
        try (FakeKeyVault kv = new FakeKeyVault()) {
            String kid = kv.createKey("custody");
            String bearer = "tlsdebug-bearer-" + HexFormat.of().formatHex(SecureRandom.getSeed(8));
            kv.accept(bearer);
            List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java")
                    .toString(), "--enable-preview", "-Djavax.net.debug=ssl:record:plaintext",
                    "-cp", System.getProperty("java.class.path"), TlsDebugProbe.class.getName(),
                    kid, TestTls.get().caPem.toString(), bearer));
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
            pb.environment().keySet().removeIf(k -> k.startsWith("AZURE_") || k.startsWith("IDENTITY_")
                    || k.startsWith("MSI_") || k.startsWith("IMDS_"));
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(p.waitFor(900, TimeUnit.SECONDS), "probe hung");
            assertEquals(0, p.exitValue(), "probe failed:\n" + tail(out));
            assertTrue(out.contains("WRAP-DONE"), tail(out));

            byte[] dumped = dumpedBytes(out);
            boolean leaked = indexOf(dumped, ("Bearer " + bearer).getBytes(StandardCharsets.US_ASCII)) >= 0;
            assertTrue(leaked, "harness: expected the plaintext dump to contain the bearer ("
                    + dumped.length + " dumped bytes)");
            assertTrue(out.contains("GUARD-REFUSED"), "under -Djavax.net.debug=ssl:record:plaintext the bearer"
                    + " token was printed in the TLS plaintext dump, and the provider still builds for a non-loopback"
                    + " vault (GUARD-ACCEPTED)");
        }
    }

    /** Concatenates the hex bytes of every JSSE dump line (up to 16 two-digit tokens after the offset). */
    private static byte[] dumpedBytes(String out) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (String line : out.split("\n")) {
            Matcher m = DUMP_LINE.matcher(line);
            if (!m.matches()) {
                continue;
            }
            int n = 0;
            for (String tok : m.group(1).trim().split("\\s+")) {
                if (n == 16 || !tok.matches("[0-9A-Fa-f]{2}")) {
                    break;
                }
                b.write(Integer.parseInt(tok, 16));
                n++;
            }
        }
        return b.toByteArray();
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

    private static String tail(String s) {
        return s.length() > 3000 ? s.substring(s.length() - 3000) : s;
    }
}
