package io.configd.kms.aws;

import io.configd.common.kms.KmsBootContext;
import io.configd.common.kms.KmsProvider;
import io.configd.common.kms.KmsUnavailableException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The provider end to end with {@code configd.kms.aws.endpoint} unset: an endpoint the SDK picks up from its
 * surroundings is validated, pinned and logged, or the operation fails closed before any request is sent.
 */
class AmbientEndpointProviderTest {

    private static final String REGION = AwsKmsProviderContractTest.REGION;
    private static final List<String> PROPS = List.of("aws.endpointUrlKms", "aws.endpointUrlSts", "aws.endpointUrl",
            "aws.configFile", "aws.sharedCredentialsFile", "aws.webIdentityTokenFile", "aws.roleArn",
            "aws.accessKeyId", "aws.secretAccessKey");

    private final Map<String, String> saved = new HashMap<>();
    private final List<LogRecord> logged = new ArrayList<>();
    private final Handler capture = new Handler() {
        @Override
        public void publish(LogRecord r) {
            synchronized (logged) {
                logged.add(r);
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };
    private FakeAwsKms kms;
    @TempDir
    Path dir;

    @BeforeEach
    void start() throws IOException {
        PROPS.forEach(k -> saved.put(k, System.getProperty(k)));
        PROPS.forEach(System::clearProperty);
        Path empty = dir.resolve("empty");
        Files.writeString(empty, "");
        System.setProperty("aws.configFile", empty.toString());
        System.setProperty("aws.sharedCredentialsFile", empty.toString());
        Logger.getLogger("io.configd.kms.aws").addHandler(capture);
        kms = new FakeAwsKms(REGION);
        kms.alias(AwsKmsProviderContractTest.ALIAS, kms.createKey());
        kms.credentials(AwsKmsProviderContractTest.ACCESS_KEY_ID, AwsKmsProviderContractTest.SECRET_KEY);
    }

    @AfterEach
    void stop() {
        Logger.getLogger("io.configd.kms.aws").removeHandler(capture);
        kms.close();
        saved.forEach((k, v) -> {
            if (v == null) {
                System.clearProperty(k);
            } else {
                System.setProperty(k, v);
            }
        });
    }

    private static AwsKmsProvider unconfiguredEndpoint(Map<String, String> extra) {
        Map<String, String> m = new HashMap<>(Map.of("configd.kms.aws.key.id", AwsKmsProviderContractTest.ALIAS,
                "configd.kms.aws.region", REGION, "configd.kms.aws.timeout.ms", "30000"));
        m.putAll(extra);
        return new AwsKmsProvider(AwsKmsConfig.parse(new MapConfig(m), new KmsBootContext("node-A")),
                http -> StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        AwsKmsProviderContractTest.ACCESS_KEY_ID, AwsKmsProviderContractTest.SECRET_KEY)),
                new SecureRandom());
    }

    private boolean loggedEndpoint(String text) {
        synchronized (logged) {
            return logged.stream().anyMatch(r -> r.getMessage().contains(text));
        }
    }

    @Test
    void anAcceptedAmbientEndpointIsUsedExplicitlyAndLogged() throws Exception {
        System.setProperty("aws.endpointUrlKms", kms.endpoint().toString());
        AwsKmsProvider p = unconfiguredEndpoint(Map.of());
        p.unwrap(p.generateRootKey().wrapped());
        assertEquals(1, kms.calls("Encrypt"));
        assertEquals(1, kms.calls("Decrypt"));
        assertTrue(loggedEndpoint("KMS endpoint " + kms.endpoint() + " (from system property aws.endpointUrlKms)"),
                "the effective endpoint and its source are logged");
    }

    @Test
    void anUnsafeAmbientEndpointFailsClosedBeforeAnyRequest() {
        for (String value : new String[]{"http://kms.ambient.invalid", "https://u:hunter2-p@kms.ambient.invalid"}) {
            System.setProperty("aws.endpointUrl", value);
            AwsKmsProvider p = unconfiguredEndpoint(Map.of());
            long t0 = System.nanoTime();
            KmsUnavailableException e = assertThrows(KmsUnavailableException.class, p::generateRootKey, value);
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 5000, "refused without waiting on any network");
            assertTrue(e.getMessage().contains("system property aws.endpointUrl"), e.getMessage());
            assertFalse(e.getMessage().contains("hunter2") || e.getMessage().contains("ambient.invalid"),
                    e.getMessage());
        }
        assertEquals(0, kms.requestCount());
    }

    @Test
    void theConfiguredEndpointWinsOverAHostileAmbientOne() throws Exception {
        System.setProperty("aws.endpointUrl", "http://kms.ambient.invalid");
        AwsKmsProvider p = unconfiguredEndpoint(Map.of("configd.kms.aws.endpoint", kms.endpoint().toString()));
        p.generateRootKey();
        assertEquals(1, kms.calls("Encrypt"));
        assertTrue(loggedEndpoint("KMS endpoint " + kms.endpoint() + " (from configd.kms.aws.endpoint)"));
    }

    @Test
    void theIrsaStsEndpointIsValidatedBeforeTheTokenIsSent() throws Exception {
        Path token = dir.resolve("token");
        Files.writeString(token, "eyJ.projected.token");
        System.setProperty("aws.webIdentityTokenFile", token.toString());
        System.setProperty("aws.roleArn", "arn:aws:iam::111122223333:role/configd");
        System.setProperty("aws.endpointUrlSts", "http://sts.ambient.invalid");
        Map<String, String> m = Map.of("configd.kms.aws.key.id", AwsKmsProviderContractTest.ALIAS,
                "configd.kms.aws.region", REGION, "configd.kms.aws.endpoint", kms.endpoint().toString());
        try (KmsProvider p = new AwsKmsProviderFactory().create(new MapConfig(m), new KmsBootContext("node-A"))) {
            KmsUnavailableException e = assertThrows(KmsUnavailableException.class, p::generateRootKey);
            assertTrue(e.getMessage().contains("sts endpoint from system property aws.endpointUrlSts")
                    && e.getMessage().contains("plain http://"), e.getMessage());
        }
        assertEquals(0, kms.requestCount());
    }
}
