package io.configd.kms.aws;

import io.configd.common.kms.KmsBootContext;
import io.configd.common.kms.KmsProvider;
import io.configd.common.kms.WrappedKey;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The documented promise (Configuration.md, "Logger levels"; {@code AwsSdkLogging}): the provider switches the SDK's
 * {@code software.amazon.awssdk} tree OFF on every operation, "including children given a level of their own", so the
 * SigV4 signer's DEBUG canonical request never writes the STS session token.
 *
 * <p>{@link AwsKmsSdkLoggingTest} checks that in the test JVM, where every SDK logger already exists by the time it
 * runs. A server's first boot is different: the SDK's loggers are created lazily, during the provider's warm-up and
 * its first call, i.e. AFTER {@code AwsSdkLogging.silence()} has run, and java.util.logging gives a logger created
 * then the level its configuration file names (and instantiates any configured parent). So a logging configuration
 * that names a logger under the SDK root, the ordinary way to debug signing, is the case to test, in a fresh JVM:
 * <ul>
 *   <li>control: under that configuration a bare SDK client writes the token to the console handler (proves the
 *       configuration and the capture work);</li>
 *   <li>the provider's first provision and unseal under the same configuration must not.</li>
 * </ul>
 */
class AwsKmsSdkLoggingFreshJvmTest {

    private static final String SESSION_TOKEN = "FRESH-JVM-FAKE-STS-SESSION-TOKEN-0123456789abcdefghij";
    private static final String ACCESS_KEY_ID = "TESTFAKECONFIGD00002";
    private static final String SECRET_KEY = "fake/Secret+Access+Key/for+the+fresh+jvm001";

    /** An intermediate logger of the SDK's signer package, as an operator debugging SigV4 would configure it. */
    private static final String CONFIGURED_LOGGER = "software.amazon.awssdk.http.auth";

    @TempDir
    Path dir;

    private FakeAwsKms kms;
    private String keyArn;

    @BeforeEach
    void start() throws IOException {
        kms = new FakeAwsKms(AwsKmsProviderContractTest.REGION);
        keyArn = kms.createKey();
        kms.credentials(ACCESS_KEY_ID, SECRET_KEY, SESSION_TOKEN);
    }

    @AfterEach
    void stop() {
        kms.close();
    }

    @Test
    void aConfiguredSdkLoggerCreatedDuringTheFirstOperationDoesNotLogTheSessionToken() throws Exception {
        Path config = loggingConfig();
        String control = probe(config, "sdk");
        assertTrue(control.contains(SESSION_TOKEN), "harness: under " + CONFIGURED_LOGGER + ".level=ALL a bare SDK"
                + " client did not log the session token, so the provider run below would prove nothing:\n"
                + tail(control));

        // A new node's first boot: provision, then unseal what it just sealed.
        String provider = probe(config, "provider");
        assertFalse(provider.contains(SESSION_TOKEN), "with " + CONFIGURED_LOGGER + ".level=ALL in the logging"
                + " configuration, the provider's operations in a fresh JVM wrote the STS session token to the log"
                + " (lines naming it, token redacted):\n" + linesWith(provider, SESSION_TOKEN));
    }

    @Test
    void anExistingNodesBootUnsealDoesNotLogTheSessionTokenEither() throws Exception {
        // The carrier an earlier boot persisted, sealed here in the parent JVM.
        Map<String, String> m = new HashMap<>();
        m.put("configd.kms.aws.key.id", keyArn);
        m.put("configd.kms.aws.region", AwsKmsProviderContractTest.REGION);
        m.put("configd.kms.aws.endpoint", kms.endpoint().toString());
        m.put("configd.kms.aws.timeout.ms", "60000");
        WrappedKey carrier;
        try (KmsProvider p = new AwsKmsProvider(AwsKmsConfig.parse(new MapConfig(m), new KmsBootContext("probe-node")),
                http -> StaticCredentialsProvider.create(
                        AwsSessionCredentials.create(ACCESS_KEY_ID, SECRET_KEY, SESSION_TOKEN)),
                new SecureRandom())) {
            carrier = p.generateRootKey().wrapped();
        }
        String boot = probe(loggingConfig(), "unseal", carrier.keyId().reference(),
                Base64.getEncoder().encodeToString(carrier.ciphertext()));
        assertFalse(boot.contains(SESSION_TOKEN), "with " + CONFIGURED_LOGGER + ".level=ALL in the logging"
                + " configuration, a boot whose only provider operation is the unseal wrote the STS session token to"
                + " the log (lines naming it, token redacted):\n" + linesWith(boot, SESSION_TOKEN));
    }

    private Path loggingConfig() throws IOException {
        Path config = dir.resolve("logging.properties");
        Files.writeString(config, String.join("\n",
                "handlers=java.util.logging.ConsoleHandler",
                ".level=INFO",
                "java.util.logging.ConsoleHandler.level=ALL",
                "java.util.logging.ConsoleHandler.formatter=java.util.logging.SimpleFormatter",
                CONFIGURED_LOGGER + ".level=ALL",
                ""));
        return config;
    }

    private String probe(Path loggingConfig, String mode, String... extra) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-preview", "-Djava.util.logging.config.file=" + loggingConfig,
                "-Daws.configFile=" + dir.resolve("none"), "-Daws.sharedCredentialsFile=" + dir.resolve("none"),
                "-cp", System.getProperty("java.class.path"), SdkLoggingProbe.class.getName(), mode,
                kms.endpoint().toString(), keyArn, ACCESS_KEY_ID, SECRET_KEY, SESSION_TOKEN));
        cmd.addAll(List.of(extra));
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().keySet().removeIf(k -> k.startsWith("AWS_"));
        Process p = pb.start();
        p.getOutputStream().close();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(300, TimeUnit.SECONDS), "probe JVM hung");
        assertEquals(0, p.exitValue(), "probe (" + mode + ") failed:\n" + tail(out));
        assertTrue(out.contains("DONE"), tail(out));
        return out;
    }

    /** Each line naming {@code needle}, redacted, with the probe operation and the log record header it falls in. */
    private static String linesWith(String out, String needle) {
        StringBuilder sb = new StringBuilder();
        String op = "before any operation";
        String header = "";
        for (String line : out.split("\n")) {
            if (line.startsWith("PROBE-OP ")) {
                op = line.substring("PROBE-OP ".length());
            } else if (RECORD_HEADER.matcher(line).find()) {
                header = line;
            }
            if (line.contains(needle)) {
                String redacted = line.replace(needle, "<session token>");
                sb.append("[operation ").append(op).append("] ").append(header).append("\n    ")
                        .append(redacted, 0, Math.min(redacted.length(), 200)).append('\n');
            }
        }
        return sb.toString();
    }

    /** SimpleFormatter's first line: date, time, source class and method. */
    private static final java.util.regex.Pattern RECORD_HEADER =
            java.util.regex.Pattern.compile("^[A-Z][a-z]{2} \\d{1,2}, \\d{4} \\d{1,2}:\\d{2}:\\d{2} [AP]M ");

    private static String tail(String s) {
        return s.length() > 3000 ? s.substring(s.length() - 3000) : s;
    }
}
