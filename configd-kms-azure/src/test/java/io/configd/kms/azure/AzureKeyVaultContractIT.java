package io.configd.kms.azure;

import io.configd.common.kms.KmsProvider;
import io.configd.common.kms.KmsProviderContract;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@link KmsProviderContract} for {@code azure-key-vault} against a pinned Lowkey Vault container, through the
 * production credential chain (workload identity, its token issued by the in-process {@link FakeEntra}).
 *
 * <p>What this can and cannot prove: Lowkey implements RSA-OAEP-256 wrap and unwrap, key versions and rotation, and
 * the bearer challenge, so the round-trip, context, wrong-key, tampering and rotation cases run against a real
 * independent implementation. It accepts any bearer and has no RBAC, so the bad-credential case is judged by Entra
 * (the fake rejects an assertion for another subject) rather than by the vault. Lowkey never echoes a request, so
 * the echo case (c12) points at an echoing {@link FakeKeyVault}, as the AWS IT points it at an echoing fake.
 *
 * <p>Flag-guarded on {@code -Dconfigd.it.containers=true} and selected by name in the nightly
 * {@code container-integration} job.
 */
@EnabledIfSystemProperty(named = "configd.it.containers", matches = "true")
class AzureKeyVaultContractIT extends KmsProviderContract {

    private static final Duration TIMEOUT = Duration.ofMillis(2000);
    private static final Duration BACKEND_TIMEOUT = Duration.ofSeconds(60);

    private static Path dir;
    private static LowkeyVaultFixture lowkey;
    private static String key;
    private static String otherKey;
    private static Path assertion;
    private static Path foreignAssertion;

    private final List<AutoCloseable> closeables = new ArrayList<>();

    @BeforeAll
    static void startLowkey() throws Exception {
        dir = Files.createTempDirectory("configd-lowkey-it");
        lowkey = LowkeyVaultFixture.start(dir);
        key = lowkey.createKey("configd-root");
        otherKey = lowkey.createKey("configd-other");
        assertion = lowkey.writeAssertion(dir);
        foreignAssertion = lowkey.writeForeignAssertion(dir);
    }

    @AfterAll
    static void stopLowkey() {
        if (lowkey != null) {
            lowkey.close();
        }
    }

    @AfterEach
    void closeFixtures() throws Exception {
        for (AutoCloseable c : closeables) {
            c.close();
        }
    }

    /** {@code versions}: the key versions a carrier may name, as the operator lists them in key.versions. */
    private static KmsProvider provider(String keyId, String versions, String aad, Path tokenFile, Duration timeout,
                                        Path ca) {
        Map<String, String> m = Providers.settings(keyId, aad, timeout, ca);
        m.put(AzureKeyVaultConfig.PREFIX + "key.versions", versions);
        m.put(AzureKeyVaultConfig.PREFIX + "identity.instance.discovery", "false");
        AzureKeyVaultConfig cfg = Providers.config(m);
        Map<String, String> props = new HashMap<>(Map.of(
                "AZURE_FEDERATED_TOKEN_FILE", tokenFile.toString(),
                "AZURE_TENANT_ID", LowkeyVaultFixture.TENANT,
                "AZURE_CLIENT_ID", LowkeyVaultFixture.CLIENT,
                "AZURE_AUTHORITY_HOST", lowkey.entraAuthorityHost().toString()));
        AmbientIdentity.Surroundings env = new AmbientIdentity.Surroundings() {
            @Override
            public String environmentVariable(String name) {
                return null;
            }

            @Override
            public String systemProperty(String name) {
                return props.get(name);
            }
        };
        return new AzureKeyVaultProvider(cfg, http -> AzureCredentialChain.create(http, cfg, env), new SecureRandom());
    }

    @Override
    protected Set<Capability> capabilities() {
        return EnumSet.allOf(Capability.class);
    }

    @Override
    protected KmsProvider provider() {
        return provider(key, lowkey.versions("configd-root"), "node-A", assertion, BACKEND_TIMEOUT, lowkey.caPem());
    }

    @Override
    protected KmsProvider wrongContextProvider() {
        return provider(key, lowkey.versions("configd-root"), "node-B", assertion, BACKEND_TIMEOUT, lowkey.caPem());
    }

    @Override
    protected KmsProvider wrongKeyProvider() {
        return provider(otherKey, lowkey.versions("configd-other"), "node-A", assertion, BACKEND_TIMEOUT,
                lowkey.caPem());
    }

    @Override
    protected KmsProvider badCredentialProvider() {
        return provider(key, lowkey.versions("configd-root"), "node-A", foreignAssertion, BACKEND_TIMEOUT,
                lowkey.caPem());
    }

    @Override
    protected KmsProvider providerAt(URI endpoint) throws IOException {
        TlsRelay relay = new TlsRelay(endpoint);
        closeables.add(relay);
        return provider(relay.uri() + "/keys/configd-root", Providers.SOME_VERSION, "node-A", assertion, TIMEOUT,
                lowkey.caPem());
    }

    @Override
    protected KmsProvider materialEchoingProvider() throws IOException {
        FakeKeyVault echoing = new FakeKeyVault();
        closeables.add(echoing);
        echoing.createKey("configd-root");
        echoing.accept("lowkey-ignores-this-bearer-0001");
        echoing.echoAfterAuth("wrapKey");
        echoing.echoAfterAuth("unwrapKey");
        return provider(echoing.keyUrl("configd-root"), echoing.versions("configd-root"), "node-A", assertion,
                BACKEND_TIMEOUT, lowkey.caPem());
    }

    @Override
    protected Duration configuredTimeout() {
        return TIMEOUT;
    }

    @Override
    protected void rotateBackend() throws Exception {
        lowkey.rotate("configd-root");
    }
}
