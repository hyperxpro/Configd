package io.configd.kms.vault;

import io.configd.common.kms.KmsBootContext;
import io.configd.common.kms.KmsProvider;
import io.configd.common.kms.KmsProviderContract;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.net.URI;
import java.time.Duration;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * {@link KmsProviderContract} for {@code vault-transit} against a real {@code hashicorp/vault} container, so
 * the fake's fidelity is itself checked: wrong key, wrong AAD, tampering and rotation are judged by real
 * Transit, and credential failures by real AppRole. Flag-guarded on {@code -Dconfigd.it.containers=true}
 * like {@link VaultTransitKmsIT}, and selected by name in the nightly {@code container-integration} job.
 */
@EnabledIfSystemProperty(named = "configd.it.containers", matches = "true")
final class VaultTransitKmsContractIT extends KmsProviderContract {

    /** The bounded-timeout subject: only {@link #providerAt} endpoints run under it. */
    private static final Duration TIMEOUT = Duration.ofMillis(2000);
    private static final Duration BACKEND_TIMEOUT = Duration.ofSeconds(15);
    private static final String WRONG_SECRET_ID = UUID.randomUUID().toString();

    private static VaultContainerFixture vault;

    @BeforeAll
    static void startVault() throws Exception {
        vault = VaultContainerFixture.start();
    }

    @AfterAll
    static void stopVault() {
        if (vault != null) {
            vault.close();
        }
    }

    private static VaultTransitKmsProvider provider(String address, String key, String aad, String secretId,
                                                    Duration timeout) {
        Map<String, String> m = new HashMap<>();
        m.put("configd.kms.vault.address", address);
        m.put("configd.kms.vault.transit.mount", VaultContainerFixture.MOUNT);
        m.put("configd.kms.vault.transit.key.name", key);
        m.put("configd.kms.vault.auth.approle.role.id", vault.roleId());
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
        return provider(vault.address(), VaultContainerFixture.KEY, "node-A", vault.secretId(), BACKEND_TIMEOUT);
    }

    @Override
    protected KmsProvider wrongContextProvider() {
        return provider(vault.address(), VaultContainerFixture.KEY, "node-B", vault.secretId(), BACKEND_TIMEOUT);
    }

    @Override
    protected KmsProvider wrongKeyProvider() {
        return provider(vault.address(), VaultContainerFixture.OTHER_KEY, "node-A", vault.secretId(), BACKEND_TIMEOUT);
    }

    @Override
    protected KmsProvider badCredentialProvider() {
        return provider(vault.address(), VaultContainerFixture.KEY, "node-A", WRONG_SECRET_ID, BACKEND_TIMEOUT);
    }

    @Override
    protected KmsProvider providerAt(URI endpoint) {
        return provider(endpoint.toString(), VaultContainerFixture.KEY, "node-A", vault.secretId(), TIMEOUT);
    }

    @Override
    protected Duration configuredTimeout() {
        return TIMEOUT;
    }

    @Override
    protected void rotateBackend() throws Exception {
        vault.rotate(VaultContainerFixture.KEY);
    }

    @Override
    protected Collection<String> knownSecrets() {
        return List.of(vault.secretId(), WRONG_SECRET_ID, VaultContainerFixture.ROOT_TOKEN);
    }
}
