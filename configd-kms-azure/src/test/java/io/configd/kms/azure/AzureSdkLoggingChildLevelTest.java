package io.configd.kms.azure;

import io.configd.common.kms.KmsProvider;
import io.configd.common.kms.KmsUnavailableException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The documented claim (Configuration.md "Logging" and "Logger levels": "The Azure provider silences its (relocated)
 * SDK loggers the same way" as the AWS provider, whose silencing covers "children given a level of their own"):
 * azure-core, azure-identity, msal4j and reactor are switched off, because azure-core logs an HTTP failure's message,
 * which quotes the response body, before throwing it, and an echoing endpoint fills that body with the request.
 *
 * <p>java.util.logging lets a child logger with a level of its own override an OFF parent. Setting one is what a
 * logging configuration line such as {@code com.azure.core.level = FINE} (in the shaded jar,
 * {@code io.configd.kms.azure.shaded.com.azure.core.level}) does. This test sets such levels, makes Key Vault echo the
 * authenticated wrap request (the bearer token and K) into its error, and checks that none of it reaches a log
 * record. {@code AzureKeyVaultHardeningTest#anAuthenticatedEchoLeaksNoKeyNoSecretAndNoBearerToAMessageACauseOrALog}
 * covers the same echo with no child levels.
 */
class AzureSdkLoggingChildLevelTest {

    private static final String KEY = "custody";
    private static final String BEARER = "child-level-bearer-" + HexFormat.of().formatHex(SecureRandom.getSeed(6));

    /** Held strongly while set: java.util.logging keeps loggers only weakly. */
    private final List<Logger> children = new ArrayList<>();
    private final List<LogRecord> captured = new CopyOnWriteArrayList<>();
    private FakeKeyVault kv;
    private Handler capture;

    @BeforeEach
    void start() throws IOException {
        kv = new FakeKeyVault();
        kv.createKey(KEY);
        kv.accept(BEARER);
        capture = new Handler() {
            @Override
            public void publish(LogRecord r) {
                captured.add(r);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        capture.setLevel(Level.ALL);
        Logger.getLogger("").addHandler(capture);
    }

    @AfterEach
    void stop() {
        Logger.getLogger("").removeHandler(capture);
        children.forEach(l -> l.setLevel(null));
        kv.close();
    }

    @Test
    void aChildSdkLoggerWithALevelOfItsOwnLogsNoEchoedBearerOrKey() throws Exception {
        RecordingRandom rng = new RecordingRandom();
        AzureKeyVaultProvider node = new AzureKeyVaultProvider(
                Providers.config(Providers.settings(kv, KEY, "node-A", Duration.ofSeconds(60))),
                http -> new Providers.StaticBearer(BEARER), rng);
        // The SDK's own root, as AzureSdkLogging derives it (com.azure here, relocated in the shaded jar).
        String sdkRoot = AzureSdkLogging.silencedLoggerNames().get(0);
        for (String child : List.of(sdkRoot + ".core", sdkRoot + ".security.keyvault.keys")) {
            Logger l = Logger.getLogger(child);
            l.setLevel(Level.ALL);
            children.add(l);
        }
        kv.echoAfterAuth("wrapKey");

        KmsUnavailableException e = assertThrows(KmsUnavailableException.class, () -> {
            try (KmsProvider p = node) {
                p.generateRootKey();
            }
        });
        assertTrue(kv.calls("wrapKey") >= 1, "harness: the authenticated wrap was really echoed: " + e.getMessage());

        List<String> needles = new ArrayList<>(List.of(BEARER));
        for (byte[] b : rng.produced) {
            if (b.length == SealedCarrier.KEY_BYTES) {
                needles.add(Base64.getUrlEncoder().withoutPadding().encodeToString(b));
            }
        }
        Set<String> leakingLoggers = new TreeSet<>();
        Set<String> sdkLoggers = new TreeSet<>();
        for (LogRecord r : captured) {
            String name = String.valueOf(r.getLoggerName());
            if (AzureSdkLogging.silencedLoggerNames().stream().anyMatch(name::startsWith)) {
                String msg = String.valueOf(r.getMessage());
                sdkLoggers.add(name + "@" + r.getLevel() + " \"" + msg.substring(0, Math.min(msg.length(), 90)) + "\"");
            }
            String text = render(r);
            if (needles.stream().anyMatch(text::contains)) {
                leakingLoggers.add(name + "@" + r.getLevel());
            }
        }
        assertTrue(leakingLoggers.isEmpty(), "with " + children.stream().map(Logger::getName).toList()
                + " given a level of their own, the echoed bearer token or K reached log records from "
                + leakingLoggers);
        // Checked second, so a run that leaks a secret reports that first. Even with no secret in this echo, an SDK
        // that logs at all under an OFF root contradicts "switched off": the next code path to log a response body
        // (an identity-library debug line, an SDK upgrade) would leak through the same gap.
        assertTrue(sdkLoggers.isEmpty(), "the Azure SDK's loggers are documented as off, yet "
                + children.stream().map(Logger::getName).toList() + " given a level of their own logged "
                + sdkLoggers.size() + " records: " + sdkLoggers);
    }

    private static String render(LogRecord r) {
        StringBuilder sb = new StringBuilder(String.valueOf(r.getMessage()));
        if (r.getParameters() != null) {
            sb.append(' ').append(java.util.Arrays.toString(r.getParameters()));
        }
        if (r.getThrown() != null) {
            StringWriter w = new StringWriter();
            r.getThrown().printStackTrace(new PrintWriter(w));
            sb.append(' ').append(w);
        }
        return sb.toString();
    }

    /** Records every byte array it fills, so the test knows K. */
    static final class RecordingRandom extends SecureRandom {

        private static final long serialVersionUID = 1L;

        final transient List<byte[]> produced = new CopyOnWriteArrayList<>();

        @Override
        public void nextBytes(byte[] bytes) {
            super.nextBytes(bytes);
            produced.add(bytes.clone());
        }
    }
}
