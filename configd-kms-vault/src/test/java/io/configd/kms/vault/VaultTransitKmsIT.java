package io.configd.kms.vault;

import io.configd.common.kms.KmsBootContext;
import io.configd.common.kms.KmsProvider;
import io.configd.common.kms.KmsUnavailableException;
import io.configd.common.kms.RootKey;
import io.configd.common.kms.WrappedKey;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real-Vault proof against a {@code hashicorp/vault} container: the Transit seal-custodian works end to end -
 * AppRole login, boot-unseal round-trip, a Transit KEK ROTATE after which the OLD carrier still decrypts, an
 * AAD-mismatch rejection, and (the fail-closed law) an unreachable Vault surfacing as
 * {@link KmsUnavailableException}.
 *
 * <p>Flag-guarded on {@code -Dconfigd.it.containers=true} so it is skipped in the normal reactor (it needs a
 * Docker daemon and pulls the Vault image). Vault runs in dev mode (auto-unsealed, known root token); the
 * transit engine + a named key + AppRole are provisioned at startup, then the provider drives the real API.
 */
@EnabledIfSystemProperty(named = "configd.it.containers", matches = "true")
final class VaultTransitKmsIT {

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

    private static VaultConfig config(String address, String aad) {
        Map<String, String> m = new HashMap<>();
        m.put("configd.kms.vault.address", address);
        m.put("configd.kms.vault.transit.mount", VaultContainerFixture.MOUNT);
        m.put("configd.kms.vault.transit.key.name", VaultContainerFixture.KEY);
        m.put("configd.kms.vault.auth.approle.role.id", vault.roleId());
        m.put("configd.kms.vault.auth.approle.secret.id", vault.secretId());
        m.put("configd.kms.vault.timeout.ms", "5000");
        return VaultConfig.parse(new MapConfig(m), new KmsBootContext(aad));
    }

    private static VaultTransitKmsProvider provider(String aad) {
        return new VaultTransitKmsProvider(config(vault.address(), aad));
    }

    @Test
    void bootUnsealRoundTripsAgainstRealVault() throws Exception {
        VaultTransitKmsProvider provider = provider("node-alpha");
        provider.healthCheck();
        KmsProvider.Provisioned prov = provider.generateRootKey();
        byte[] original = prov.rootKey().withMaterial(byte[]::clone);
        assertEquals(32, original.length);
        WrappedKey wrapped = prov.wrapped();
        assertTrue(new String(wrapped.ciphertext(), StandardCharsets.UTF_8).startsWith("vault:v"),
                "real Vault returns a self-describing vault:vN: carrier");

        // A brand-new provider instance (fresh login) unseals the persisted carrier to the identical bytes.
        RootKey unsealed = provider("node-alpha").unwrap(wrapped);
        assertArrayEquals(original, unsealed.withMaterial(byte[]::clone));
    }

    @Test
    void rotateKekThenOldCarrierStillDecrypts() throws Exception {
        VaultTransitKmsProvider provider = provider("node-beta");
        KmsProvider.Provisioned prov = provider.generateRootKey();
        byte[] original = prov.rootKey().withMaterial(byte[]::clone);

        provider.rotateKek();

        RootKey afterRotate = provider("node-beta").unwrap(prov.wrapped());
        assertArrayEquals(original, afterRotate.withMaterial(byte[]::clone),
                "old data still decrypts after a KEK rotation");
    }

    @Test
    void aadMismatchIsRejectedByRealVault() throws Exception {
        WrappedKey wrapped = provider("node-gamma").generateRootKey().wrapped();
        assertThrows(KmsUnavailableException.class, () -> provider("node-DELTA").unwrap(wrapped));
    }

    @Test
    void unreachableVaultFailsClosed() {
        VaultTransitKmsProvider dead = new VaultTransitKmsProvider(config("http://127.0.0.1:1", "node-alpha"));
        assertThrows(KmsUnavailableException.class, dead::healthCheck);
        WrappedKey bogus = new WrappedKey(dead.currentKeyId(),
                "vault:v1:AAAA".getBytes(StandardCharsets.UTF_8), Map.of());
        assertThrows(KmsUnavailableException.class, () -> dead.unwrap(bogus));
    }
}
