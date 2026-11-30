package io.configd.kms.aws;

import io.configd.common.kms.KmsBootContext;
import io.configd.common.kms.KmsProvider;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;

import java.io.IOException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogManager;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertFalse;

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
 */
class AwsKmsSdkLoggingTest {

    private static final String SESSION_TOKEN =
            "FAKE-STS-SESSION-TOKEN-REUSABLE-CREDENTIAL-abcdefghijklmnop0123456789";
    private static final String ACCESS_KEY_ID = "TESTFAKECONFIGD00001";
    private static final String SECRET_KEY = "fake/Secret+Access+Key/for+the+contract0001";

    private FakeAwsKms kms;
    private String keyArn;
    private final List<String> captured = new CopyOnWriteArrayList<>();
    private Handler handler;
    private Level rootLevel;

    @BeforeEach
    void start() throws IOException {
        kms = new FakeAwsKms(AwsKmsProviderContractTest.REGION);
        keyArn = kms.createKey();
        kms.credentials(ACCESS_KEY_ID, SECRET_KEY);

        Logger root = LogManager.getLogManager().getLogger("");
        rootLevel = root.getLevel();
        handler = new Handler() {
            @Override
            public void publish(LogRecord r) {
                StringBuilder sb = new StringBuilder(r.getLoggerName()).append(' ').append(r.getMessage());
                if (r.getParameters() != null) {
                    sb.append(' ').append(java.util.Arrays.toString(r.getParameters()));
                }
                captured.add(sb.toString());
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
        // The documented SDK debug switch: turn request logging up. This is the AWS equivalent of
        // -Djdk.httpclient.HttpClient.log=headers, which the providers refuse to run under.
        Logger.getLogger("software.amazon.awssdk").setLevel(Level.ALL);
        Logger.getLogger("software.amazon.awssdk.request").setLevel(Level.ALL);
    }

    @AfterEach
    void stop() {
        Logger root = LogManager.getLogManager().getLogger("");
        root.removeHandler(handler);
        root.setLevel(rootLevel);
        Logger.getLogger("software.amazon.awssdk").setLevel(null);
        Logger.getLogger("software.amazon.awssdk.request").setLevel(null);
        kms.close();
    }

    @Test
    void neitherTheSdkSignerNorTheJdkHeaderTraceLogsTheSessionToken() throws Exception {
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
            p.generateRootKey();
        }

        String log = String.join("\n", captured);
        // Which loggers carried the token (names only; the token itself is a fixture value).
        captured.stream().filter(s -> s.contains(SESSION_TOKEN)).map(s -> s.substring(0, s.indexOf(' ')))
                .distinct().forEach(name -> System.out.println("TOKEN-LOGGED-BY " + name));
        // Sanity: the handler captured records (the provider's own endpoint line, at least).
        assertFalse(captured.isEmpty(), "no log records were captured; the handler was not installed");
        assertFalse(log.contains(SESSION_TOKEN),
                "the STS session token reached the log; sample of what was logged:\n" + sample(log));
    }

    private static String sample(String log) {
        return log.length() > 4000 ? log.substring(0, 4000) : log;
    }
}
