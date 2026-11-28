package io.configd.kms.vault;

import io.configd.common.kms.KmsBootContext;
import io.configd.common.kms.KmsProvider;
import io.configd.common.kms.KmsProviderContract;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@link KmsProviderContract} for {@code vault-transit} against the in-process {@link FakeVaultTransit}:
 * real HTTP and real AES-GCM, no Docker, so it runs on every PR. {@code VaultTransitKmsContractIT} runs the
 * same cases against a real Vault container nightly.
 */
class VaultTransitKmsProviderContractTest extends KmsProviderContract {

    private static final String MOUNT = "transit";
    private static final String KEY = "configd-root-kek";
    private static final String OTHER_KEY = "some-other-kek";
    private static final String WRONG_SECRET_ID = "wr0ng-approle-secret-id-0002";
    /** The bounded-timeout subject: only {@link #providerAt} endpoints run under it. */
    private static final Duration TIMEOUT = Duration.ofMillis(1000);
    /** Functional cases are not latency tests; a cold first login on a contended box can exceed 1 s. */
    private static final Duration BACKEND_TIMEOUT = Duration.ofSeconds(10);

    private FakeVaultTransit vault;

    @BeforeEach
    void startVault() throws IOException {
        vault = new FakeVaultTransit(MOUNT, KEY, OTHER_KEY);
    }

    @AfterEach
    void stopVault() {
        vault.close();
    }

    private static VaultTransitKmsProvider provider(String address, String key, String aad, String secretId,
                                                    Duration timeout) {
        Map<String, String> m = new HashMap<>();
        m.put("configd.kms.vault.address", address);
        m.put("configd.kms.vault.transit.mount", MOUNT);
        m.put("configd.kms.vault.transit.key.name", key);
        m.put("configd.kms.vault.auth.approle.role.id", FakeVaultTransit.ROLE_ID);
        m.put("configd.kms.vault.auth.approle.secret.id", secretId);
        m.put("configd.kms.vault.timeout.ms", Long.toString(timeout.toMillis()));
        return new VaultTransitKmsProvider(VaultConfig.parse(new MapConfig(m), new KmsBootContext(aad)));
    }

    @Override
    protected Set<Capability> capabilities() {
        return EnumSet.allOf(Capability.class);
    }

    @Override
    protected KmsProvider provider() {
        return provider(vault.baseUrl(), KEY, "node-A", FakeVaultTransit.SECRET_ID, BACKEND_TIMEOUT);
    }

    @Override
    protected KmsProvider wrongContextProvider() {
        return provider(vault.baseUrl(), KEY, "node-B", FakeVaultTransit.SECRET_ID, BACKEND_TIMEOUT);
    }

    @Override
    protected KmsProvider wrongKeyProvider() {
        return provider(vault.baseUrl(), OTHER_KEY, "node-A", FakeVaultTransit.SECRET_ID, BACKEND_TIMEOUT);
    }

    @Override
    protected KmsProvider badCredentialProvider() {
        return provider(vault.baseUrl(), KEY, "node-A", WRONG_SECRET_ID, BACKEND_TIMEOUT);
    }

    @Override
    protected KmsProvider providerAt(URI endpoint) {
        return provider(endpoint.toString(), KEY, "node-A", FakeVaultTransit.SECRET_ID, TIMEOUT);
    }

    @Override
    protected KmsProvider materialEchoingProvider() {
        // AppRole still succeeds; only the calls that carry the root key's material (or its carrier) echo.
        vault.echoErrorsOn("/encrypt/");
        vault.echoErrorsOn("/decrypt/");
        vault.echoErrorsOn("/rewrap/");
        return provider();
    }

    @Override
    protected Duration configuredTimeout() {
        return TIMEOUT;
    }

    @Override
    protected void rotateBackend() {
        vault.rotate(KEY);
    }

    @Override
    protected Collection<String> knownSecrets() {
        return List.of(FakeVaultTransit.SECRET_ID, WRONG_SECRET_ID, FakeVaultTransit.CLIENT_TOKEN);
    }
}
