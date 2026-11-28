package io.configd.kms.aws;

import io.configd.common.kms.KmsBootContext;
import io.configd.common.kms.KmsProvider;
import io.configd.common.kms.KmsProviderContract;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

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
 * {@link KmsProviderContract} for {@code aws-kms} against a {@code motoserver/moto} container with moto's IAM
 * enforcement on, so the fake's fidelity is itself checked by an independent implementation: wrong key, wrong
 * EncryptionContext and tampering are judged by moto's KMS, and bad credentials by moto's SigV4 check.
 *
 * <p>Moto is not AWS. It enforces signatures and identity-policy actions but not key policies, policy resources
 * or conditions; its EncryptionContext binding is real AES-GCM AAD but built by concatenating key and value; and
 * it answers a wrong-key Decrypt with {@code AccessDeniedException} where AWS answers
 * {@code IncorrectKeyException}. See {@link MotoContainerFixture}.
 *
 * <p>Flag-guarded on {@code -Dconfigd.it.containers=true} like the Vault ITs, and selected by name in the nightly
 * {@code container-integration} job.
 */
@EnabledIfSystemProperty(named = "configd.it.containers", matches = "true")
final class AwsKmsContractIT extends KmsProviderContract {

    /** The bounded-timeout subject: only {@link #providerAt} endpoints run under it. */
    private static final Duration TIMEOUT = Duration.ofMillis(2000);
    private static final Duration BACKEND_TIMEOUT = Duration.ofSeconds(30);
    private static final String WRONG_SECRET = "wrong/secret/key+for+the+moto+contract+0007";

    private static MotoContainerFixture moto;

    @BeforeAll
    static void startMoto() throws Exception {
        moto = MotoContainerFixture.start();
    }

    @AfterAll
    static void stopMoto() {
        if (moto != null) {
            moto.close();
        }
    }

    private static AwsKmsProvider provider(URI endpoint, String keyId, String aad, String secret, Duration timeout) {
        Map<String, String> m = new HashMap<>();
        m.put("configd.kms.aws.key.id", keyId);
        m.put("configd.kms.aws.region", MotoContainerFixture.REGION);
        m.put("configd.kms.aws.endpoint", endpoint.toString());
        m.put("configd.kms.aws.timeout.ms", Long.toString(timeout.toMillis()));
        if (!AwsKmsConfig.isLoopbackHost(endpoint.getHost())) {
            // A remote Docker host: moto only speaks plain HTTP.
            m.put("configd.kms.aws.allow.insecure.http", "true");
        }
        String akid = moto.accessKeyId();
        return new AwsKmsProvider(AwsKmsConfig.parse(new MapConfig(m), new KmsBootContext(aad)),
                http -> StaticCredentialsProvider.create(AwsBasicCredentials.create(akid, secret)), new SecureRandom());
    }

    @Override
    protected Set<Capability> capabilities() {
        return EnumSet.allOf(Capability.class);
    }

    @Override
    protected KmsProvider provider() {
        return provider(moto.endpoint(), MotoContainerFixture.ALIAS, "node-A", moto.secretKey(), BACKEND_TIMEOUT);
    }

    @Override
    protected KmsProvider wrongContextProvider() {
        return provider(moto.endpoint(), MotoContainerFixture.ALIAS, "node-B", moto.secretKey(), BACKEND_TIMEOUT);
    }

    @Override
    protected KmsProvider wrongKeyProvider() {
        return provider(moto.endpoint(), moto.otherKeyArn(), "node-A", moto.secretKey(), BACKEND_TIMEOUT);
    }

    @Override
    protected KmsProvider badCredentialProvider() {
        // The real access key id with the wrong secret: only a recomputed signature can catch it.
        return provider(moto.endpoint(), MotoContainerFixture.ALIAS, "node-A", WRONG_SECRET, BACKEND_TIMEOUT);
    }

    @Override
    protected KmsProvider providerAt(URI endpoint) {
        return provider(endpoint, MotoContainerFixture.ALIAS, "node-A", moto.secretKey(), TIMEOUT);
    }

    /** Moto never echoes; the echoing fake stands in for the proxy or backend that would. Closed after each case. */
    private FakeAwsKms echoing;

    @AfterEach
    void stopEchoing() {
        if (echoing != null) {
            echoing.close();
            echoing = null;
        }
    }

    @Override
    protected KmsProvider materialEchoingProvider() throws IOException {
        echoing = new FakeAwsKms(MotoContainerFixture.REGION);
        echoing.alias(MotoContainerFixture.ALIAS, echoing.createKey());
        echoing.credentials(moto.accessKeyId(), moto.secretKey());
        echoing.echoAfterAuth("Encrypt");
        echoing.echoAfterAuth("Decrypt");
        return provider(echoing.endpoint(), MotoContainerFixture.ALIAS, "node-A", moto.secretKey(), BACKEND_TIMEOUT);
    }

    @Override
    protected Duration configuredTimeout() {
        return TIMEOUT;
    }

    @Override
    protected void rotateBackend() {
        moto.rotate();
    }

    @Override
    protected Collection<String> knownSecrets() {
        return List.of(moto.secretKey(), moto.adminSecretKey(), WRONG_SECRET);
    }
}
