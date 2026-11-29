package io.configd.kms.aws;

import io.configd.common.kms.KmsBootContext;
import io.configd.common.kms.KmsProvider;
import io.configd.common.kms.KmsProviderContract;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;

import java.io.IOException;
import java.net.URI;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@link KmsProviderContract} for {@code aws-kms} against the in-process {@link FakeAwsKms}: real HTTP, real SigV4
 * verification and real AES-GCM, no Docker, so it runs on every PR. {@code AwsKmsContractIT} runs the same cases
 * against a moto container nightly.
 */
class AwsKmsProviderContractTest extends KmsProviderContract {

    static final String REGION = "eu-west-1";
    static final String ALIAS = "alias/configd-root";
    static final String ACCESS_KEY_ID = "TESTFAKECONFIGD00001";
    static final String SECRET_KEY = "fake/Secret+Access+Key/for+the+contract0001";
    private static final String UNKNOWN_ACCESS_KEY_ID = "TESTUNKNOWNCONFIGD02";
    private static final String UNKNOWN_SECRET_KEY = "unknown/Secret+Access+Key/never+registered02";
    /** The bounded-timeout subject: only {@link #providerAt} endpoints run under it. */
    private static final Duration TIMEOUT = Duration.ofMillis(1000);
    /** Functional cases are not latency tests; a cold first SDK call on a contended box can exceed 1 s. */
    private static final Duration BACKEND_TIMEOUT = Duration.ofSeconds(30);

    private FakeAwsKms kms;
    private String keyArn;
    private String otherKeyArn;

    @BeforeEach
    void startKms() throws IOException {
        kms = new FakeAwsKms(REGION);
        keyArn = kms.createKey();
        kms.alias(ALIAS, keyArn);
        otherKeyArn = kms.createKey();
        kms.credentials(ACCESS_KEY_ID, SECRET_KEY);
    }

    @AfterEach
    void stopKms() {
        kms.close();
    }

    static AwsKmsProvider provider(URI endpoint, String keyId, String aad, String accessKeyId, String secretKey,
                                   Duration timeout) {
        return provider(endpoint, keyId, aad, accessKeyId, secretKey, timeout, null);
    }

    /** @param caFile {@code tls.ca.file}, or {@code null} for the JDK's default trust */
    static AwsKmsProvider provider(URI endpoint, String keyId, String aad, String accessKeyId, String secretKey,
                                   Duration timeout, java.nio.file.Path caFile) {
        Map<String, String> m = new HashMap<>();
        m.put("configd.kms.aws.key.id", keyId);
        m.put("configd.kms.aws.region", REGION);
        m.put("configd.kms.aws.endpoint", endpoint.toString());
        m.put("configd.kms.aws.timeout.ms", Long.toString(timeout.toMillis()));
        if (caFile != null) {
            m.put("configd.kms.aws.tls.ca.file", caFile.toString());
        }
        AwsKmsConfig cfg = AwsKmsConfig.parse(new MapConfig(m), new KmsBootContext(aad));
        return new AwsKmsProvider(cfg,
                http -> StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKeyId, secretKey)),
                new SecureRandom());
    }

    @Override
    protected Set<Capability> capabilities() {
        return EnumSet.allOf(Capability.class);
    }

    @Override
    protected KmsProvider provider() {
        return provider(kms.endpoint(), ALIAS, "node-A", ACCESS_KEY_ID, SECRET_KEY, BACKEND_TIMEOUT);
    }

    @Override
    protected KmsProvider wrongContextProvider() {
        return provider(kms.endpoint(), ALIAS, "node-B", ACCESS_KEY_ID, SECRET_KEY, BACKEND_TIMEOUT);
    }

    @Override
    protected KmsProvider wrongKeyProvider() {
        return provider(kms.endpoint(), otherKeyArn, "node-A", ACCESS_KEY_ID, SECRET_KEY, BACKEND_TIMEOUT);
    }

    @Override
    protected KmsProvider badCredentialProvider() {
        return provider(kms.endpoint(), ALIAS, "node-A", UNKNOWN_ACCESS_KEY_ID, UNKNOWN_SECRET_KEY, BACKEND_TIMEOUT);
    }

    @Override
    protected KmsProvider providerAt(URI endpoint) {
        return provider(endpoint, ALIAS, "node-A", ACCESS_KEY_ID, SECRET_KEY, TIMEOUT);
    }

    @Override
    protected KmsProvider materialEchoingProvider() {
        // The signature still verifies; only the calls that carry the custody secret or its carrier echo.
        kms.echoAfterAuth("Encrypt");
        kms.echoAfterAuth("Decrypt");
        return provider();
    }

    @Override
    protected Duration configuredTimeout() {
        return TIMEOUT;
    }

    @Override
    protected void rotateBackend() {
        kms.rotate(keyArn);
    }

    @Override
    protected Collection<String> knownSecrets() {
        return List.of(SECRET_KEY, UNKNOWN_SECRET_KEY);
    }
}
