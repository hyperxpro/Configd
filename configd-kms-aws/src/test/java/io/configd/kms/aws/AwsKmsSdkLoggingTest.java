package io.configd.kms.aws;

import io.configd.common.kms.KmsBootContext;
import io.configd.common.kms.KmsProvider;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.EncryptionAlgorithmSpec;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogManager;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * From the independent review (round 2), inverted once fixed. With java.util.logging turned up to FINE/ALL (the
 * ordinary way to debug SDK calls, the AWS analogue of {@code jdk.httpclient.HttpClient.log=headers}) the STS session
 * token, a reusable credential, used to be written to the log by TWO loggers:
 * <ul>
 *   <li>{@code software.amazon.awssdk.http.auth.aws.internal.signer.DefaultV4RequestSigner}: its DEBUG canonical
 *       request includes the signed {@code x-amz-security-token} header;</li>
 *   <li>{@code sun.net.www.protocol.http.HttpURLConnection}: the JDK logs every request header at FINE
 *       ({@code HttpURLConnection.writeRequests}), so the url-connection client leaks it too.</li>
 * </ul>
 * The provider now switches both off for every operation ({@code AwsSdkLogging}), so neither writes the token,
 * however the logging was configured before the operation.
 *
 * <h2>Why the test carries its own positive control</h2>
 * "The token is not in the log" is only evidence if, in this very JVM and with this very capture, the SDK would have
 * put it there. An earlier version checked only that some record was captured (the provider's own INFO endpoint line
 * satisfies that), so it passed just as well if slf4j was not bound to java.util.logging, if the signer no longer
 * logged at DEBUG, if an earlier test had left the loggers OFF, or if the token was never sent. Now:
 * <ol>
 *   <li>the fake KMS requires the session token on every request, so a successful provider call proves it was sent;</li>
 *   <li>the same SDK, unsilenced, signs and sends one Encrypt with the same credentials under the same logging, and
 *       the token must then reach the capture through BOTH loggers named above;</li>
 *   <li>only then is the provider run, with the same logging re-armed, and the token must reach neither.</li>
 * </ol>
 */
class AwsKmsSdkLoggingTest {

    private static final String SESSION_TOKEN =
            "FAKE-STS-SESSION-TOKEN-REUSABLE-CREDENTIAL-abcdefghijklmnop0123456789";
    private static final String ACCESS_KEY_ID = "TESTFAKECONFIGD00001";
    private static final String SECRET_KEY = "fake/Secret+Access+Key/for+the+contract0001";

    private static final String SDK = "software.amazon.awssdk";
    private static final String SIGNER_PACKAGE = SDK + ".http.auth.aws";
    /** Held strongly while the test runs: java.util.logging keeps loggers only weakly. */
    private static final Logger SDK_ROOT = Logger.getLogger(SDK);
    private static final Logger SDK_REQUEST = Logger.getLogger(SDK + ".request");
    private static final Logger URL_CONNECTION = Logger.getLogger(AwsSdkLogging.URL_CONNECTION_LOGGER);

    private FakeAwsKms kms;
    private String keyArn;
    private final List<LogRecord> captured = new CopyOnWriteArrayList<>();
    private final Map<Logger, Level> previousLevels = new HashMap<>();
    private Handler handler;
    private Level rootLevel;

    @BeforeEach
    void start() throws IOException {
        kms = new FakeAwsKms(AwsKmsProviderContractTest.REGION);
        keyArn = kms.createKey();
        kms.credentials(ACCESS_KEY_ID, SECRET_KEY, SESSION_TOKEN);

        Logger root = LogManager.getLogManager().getLogger("");
        rootLevel = root.getLevel();
        handler = new Handler() {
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
        handler.setLevel(Level.ALL);
        root.addHandler(handler);
        root.setLevel(Level.ALL);
    }

    @AfterEach
    void stop() {
        Logger root = LogManager.getLogManager().getLogger("");
        root.removeHandler(handler);
        root.setLevel(rootLevel);
        previousLevels.forEach(Logger::setLevel);
        kms.close();
    }

    @Test
    void neitherTheSdkSignerNorTheJdkHeaderTraceLogsTheSessionToken() throws Exception {
        // 1. Positive control: the unsilenced SDK, same JVM, same capture, same credentials, writes the token through
        //    both loggers. Without this the assertion in step 2 could pass because nothing was ever logged.
        armSdkLogging();
        try (KmsClient raw = KmsClient.builder()
                .region(Region.of(AwsKmsProviderContractTest.REGION))
                .endpointOverride(kms.endpoint())
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsSessionCredentials.create(ACCESS_KEY_ID, SECRET_KEY, SESSION_TOKEN)))
                .httpClient(UrlConnectionHttpClient.create(SdkLoggingProbe::directConnection))
                .build()) {
            raw.encrypt(b -> b.keyId(keyArn).plaintext(SdkBytes.fromByteArray(new byte[32]))
                    .encryptionContext(Map.of(AwsKmsProvider.CONTEXT_KEY, "control"))
                    .encryptionAlgorithm(EncryptionAlgorithmSpec.SYMMETRIC_DEFAULT));
        }
        Set<String> controlCarriers = loggersThatLogged(SESSION_TOKEN);
        assertTrue(controlCarriers.stream().anyMatch(n -> n.startsWith(SIGNER_PACKAGE)),
                "harness: the unsilenced SDK signer did not log the session token, so the provider check below would"
                        + " be vacuous; loggers that carried it: " + controlCarriers + ", all loggers seen: "
                        + loggerNames());
        assertTrue(controlCarriers.contains(AwsSdkLogging.URL_CONNECTION_LOGGER),
                "harness: the JDK's HttpURLConnection header trace did not log the session token, so the provider"
                        + " check below would be vacuous; loggers that carried it: " + controlCarriers);
        captured.clear();

        // 2. The provider, under exactly the logging that just leaked the token.
        armSdkLogging();
        Map<String, String> m = new HashMap<>();
        m.put("configd.kms.aws.key.id", keyArn);
        m.put("configd.kms.aws.region", AwsKmsProviderContractTest.REGION);
        m.put("configd.kms.aws.endpoint", kms.endpoint().toString());
        m.put("configd.kms.aws.timeout.ms", "30000");
        AwsKmsConfig cfg = AwsKmsConfig.parse(new MapConfig(m), new KmsBootContext("node-A"));
        AwsKmsProvider provider = new AwsKmsProvider(cfg,
                http -> StaticCredentialsProvider.create(
                        AwsSessionCredentials.create(ACCESS_KEY_ID, SECRET_KEY, SESSION_TOKEN)),
                new SecureRandom());
        try (KmsProvider p = provider) {
            // The fake refuses a request without the session token, so success proves the token was sent.
            p.unwrap(p.generateRootKey().wrapped()).close();
        }

        Set<String> carriers = loggersThatLogged(SESSION_TOKEN);
        assertTrue(carriers.isEmpty(), "the STS session token reached the log through " + carriers
                + "; sample of what was logged:\n" + sample());
        assertFalse(loggerNames().stream().anyMatch(n -> n.startsWith(SIGNER_PACKAGE)),
                "the SDK signer logged at all while the provider ran: " + loggerNames());
    }

    /**
     * What turning SDK debugging on does: the SDK root, every logger beneath it that has a level of its own (an
     * earlier provider operation in this JVM set those to OFF), and the JDK's HttpURLConnection logger, all to ALL.
     */
    private void armSdkLogging() {
        LogManager manager = LogManager.getLogManager();
        for (String name : Collections.list(manager.getLoggerNames())) {
            if (name.equals(SDK) || name.startsWith(SDK + ".")) {
                Logger l = manager.getLogger(name);
                if (l != null && l.getLevel() != null) {
                    arm(l);
                }
            }
        }
        arm(SDK_ROOT);
        arm(SDK_REQUEST);
        arm(URL_CONNECTION);
    }

    private void arm(Logger l) {
        previousLevels.putIfAbsent(l, l.getLevel());
        l.setLevel(Level.ALL);
    }

    private Set<String> loggersThatLogged(String needle) {
        Set<String> out = new TreeSet<>();
        for (LogRecord r : captured) {
            if (render(r).contains(needle)) {
                out.add(String.valueOf(r.getLoggerName()));
            }
        }
        return out;
    }

    private Set<String> loggerNames() {
        Set<String> out = new TreeSet<>();
        captured.forEach(r -> out.add(String.valueOf(r.getLoggerName())));
        return out;
    }

    private static String render(LogRecord r) {
        StringBuilder sb = new StringBuilder(String.valueOf(r.getLoggerName())).append(' ')
                .append(r.getMessage());
        if (r.getParameters() != null) {
            sb.append(' ').append(java.util.Arrays.toString(r.getParameters()));
        }
        if (r.getThrown() != null) {
            sb.append(' ').append(r.getThrown());
        }
        return sb.toString();
    }

    private String sample() {
        StringBuilder sb = new StringBuilder();
        for (LogRecord r : captured) {
            if (sb.length() > 4000) {
                break;
            }
            // Names and the first part of each message only; the token itself is a fixture value.
            String s = render(r);
            sb.append(s, 0, Math.min(s.length(), 300)).append('\n');
        }
        return sb.toString();
    }
}
