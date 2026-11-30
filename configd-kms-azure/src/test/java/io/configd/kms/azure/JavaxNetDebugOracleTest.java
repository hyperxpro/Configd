package io.configd.kms.azure;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Differential check of the shared {@code javax.net.debug} guard against the JDK itself. The claim (Configuration.md
 * "JVM-wide TLS and logging switches"): every provider refuses to build when {@code javax.net.debug} makes JSSE
 * hex-dump TLS record plaintext, and accepts the values that dump none. The guard re-implements JSSE's option
 * grammar ({@code SSLLogger.hasOption}: case-insensitive substrings, {@code ssl} widening every option except
 * {@code data}, {@code packet} and {@code plaintext}), so its unit test can only compare it with the author's reading
 * of that grammar. Here each value runs in a real JVM that sends a bearer token over TLS: the oracle is whether the
 * token then appears in JSSE's plaintext dump, and the guard must say "dumps" for every value for which it does.
 *
 * <p>{@code -Djavax.net.debug=} (empty) is left out: JSSE then routes everything, plaintext included, to the
 * {@code javax.net.ssl} System.Logger at DEBUG, which the default logging configuration does not print, and the guard
 * refuses it regardless (JdkHttpClientSwitchesTest covers that).
 *
 * <p>Nightly only: twelve child JVMs, each dumping every TLS record, take minutes, and their connect deadlines are at
 * the mercy of a loaded runner. It runs in CI's container-integration job (nightly and on dispatch), which sets
 * {@code configd.it.containers} and names it in the single {@code ITS} list, so the job fails if it is skipped.
 */
@EnabledIfSystemProperty(named = "configd.it.containers", matches = "true")
class JavaxNetDebugOracleTest {

    private static final Pattern DUMP_LINE = Pattern.compile("^\\s*[0-9A-Fa-f]{4}: (.*)$");

    /** Each value is one JVM: the options that widen record tracing, the sslctx/ssl substring trap, and case. */
    private static final List<String> VALUES = List.of("all", "ssl", "ssl:record", "ssl:record:plaintext",
            "plaintext", "ssl:handshake:data:verbose", "ssl:record:packet", "data", "sslctx", "ssl:sslctx",
            "SSL:RECORD:PLAINTEXT", "allow");

    @Test
    void theGuardFlagsEveryValueForWhichTheJdkDumpsTheBearerToken() throws Exception {
        Map<String, String> outcomes = new LinkedHashMap<>();
        List<String> missed = new ArrayList<>();
        int dumping = 0;
        try (FakeKeyVault kv = new FakeKeyVault()) {
            for (String value : VALUES) {
                String bearer = "oracle-bearer-" + HexFormat.of().formatHex(SecureRandom.getSeed(8));
                String out = probe(value, kv.vaultUrl() + "/keys/oracle", bearer);
                boolean dumped = indexOf(dumpedBytes(out), ("Bearer " + bearer).getBytes(StandardCharsets.US_ASCII))
                        >= 0;
                boolean detected = out.contains("DETECTED=true");
                outcomes.put(value, "dumped=" + dumped + " detected=" + detected);
                if (dumped) {
                    dumping++;
                    if (!detected) {
                        missed.add(value);
                    }
                }
            }
        }
        System.out.println("javax.net.debug oracle: " + outcomes);
        assertTrue(dumping >= 2, "harness: the JDK dumped the bearer for fewer than two values (all and"
                + " ssl:record:plaintext at least), so the oracle saw nothing: " + outcomes);
        assertTrue(missed.isEmpty(), "javax.net.debug values for which the JDK printed the bearer token in its TLS"
                + " plaintext dump but the providers' guard reads no dump: " + missed + "; all outcomes " + outcomes);
    }

    private static String probe(String value, String url, String bearer) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-preview", "-Djavax.net.debug=" + value, "-cp", System.getProperty("java.class.path"),
                TlsDumpOracleProbe.class.getName(), url, TestTls.get().caPem.toString(), bearer));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        p.getOutputStream().close();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(300, TimeUnit.SECONDS), "probe hung for " + value);
        assertEquals(0, p.exitValue(), "probe failed for " + value + ":\n" + tail(out));
        assertTrue(out.contains("SENT"), tail(out));
        return out;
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
