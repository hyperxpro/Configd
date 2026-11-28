package io.configd.kms.azure;

import io.configd.common.kms.KmsProvider;
import io.configd.common.kms.KmsUnavailableException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The production credential chain's workload-identity step, end to end: the real {@code WorkloadIdentityCredential}
 * and msal4j read the projected token file and exchange it at an in-process Entra ID token endpoint, on the
 * provider's own HTTP client, and Key Vault accepts the access token issued.
 */
class AzureCredentialChainTest {

    private static final String TENANT = FakeKeyVault.TENANT;
    private static final String CLIENT = "66666666-7777-8888-9999-000000000000";
    private static final String KEY = "configd-root";

    private FakeKeyVault kv;
    private FakeEntra entra;
    private String assertion;
    private String issued;
    private final Map<String, String> props = new HashMap<>();

    private final AmbientIdentity.Surroundings surroundings = new AmbientIdentity.Surroundings() {
        @Override
        public String environmentVariable(String name) {
            return null;
        }

        @Override
        public String systemProperty(String name) {
            return props.get(name);
        }
    };

    @BeforeEach
    void start(@TempDir Path dir) throws IOException {
        assertion = FakeEntra.fakeJwt("system:serviceaccount:configd:configd-node");
        issued = "entra-issued-bearer-" + Long.toHexString(new SecureRandom().nextLong());
        Path tokenFile = dir.resolve("azure-identity-token");
        Files.writeString(tokenFile, assertion);
        entra = new FakeEntra(TENANT, CLIENT, assertion, issued);
        kv = new FakeKeyVault();
        kv.createKey(KEY);
        kv.accept(issued);
        props.put("AZURE_FEDERATED_TOKEN_FILE", tokenFile.toString());
        props.put("AZURE_TENANT_ID", TENANT);
        props.put("AZURE_CLIENT_ID", CLIENT);
        props.put("AZURE_AUTHORITY_HOST", entra.authorityHost().toString());
    }

    @AfterEach
    void stop() {
        kv.close();
        entra.close();
    }

    private AzureKeyVaultProvider provider() {
        Map<String, String> m = Providers.settings(kv.keyUrl(KEY), "node-A", Duration.ofSeconds(30));
        // An emulated authority cannot be validated against Microsoft's instance-discovery service.
        m.put(AzureKeyVaultConfig.PREFIX + "identity.instance.discovery", "false");
        AzureKeyVaultConfig cfg = Providers.config(m);
        return new AzureKeyVaultProvider(cfg, http -> AzureCredentialChain.create(http, cfg, surroundings),
                new SecureRandom());
    }

    @Test
    void workloadIdentityExchangesTheProjectedTokenAndKeyVaultAcceptsTheResult() throws Exception {
        KmsProvider.Provisioned prov;
        try (KmsProvider p = provider()) {
            prov = p.generateRootKey();
        }
        try (KmsProvider p = provider()) {
            assertArrayEquals(prov.rootKey().withMaterial(byte[]::clone),
                    p.unwrap(prov.wrapped()).withMaterial(byte[]::clone));
        }
        assertEquals(2, entra.issued(), "one token exchange per provider operation: " + entra.requests());
        assertEquals(1, kv.calls("unwrapKey"), "Key Vault accepted the token Entra issued");
    }

    @Test
    void aRejectedAssertionIsACredentialFailureThatQuotesNothing() throws Exception {
        Files.writeString(Path.of(props.get("AZURE_FEDERATED_TOKEN_FILE")), FakeEntra.fakeJwt("someone-else"));
        KmsUnavailableException e = assertThrows(KmsUnavailableException.class, provider()::generateRootKey);
        StringWriter sw = new StringWriter();
        e.printStackTrace(new PrintWriter(sw));
        assertTrue(e.getMessage().contains("could not acquire an Entra ID access token"), e.getMessage());
        assertFalse(sw.toString().contains("AADSTS700213"), "the token endpoint's text is withheld: " + sw);
        assertFalse(sw.toString().contains(FakeEntra.fakeJwt("someone-else").split("\\.")[1]), sw.toString());
        assertTrue(entra.rejected() >= 1);
        assertEquals(0, kv.calls("getKey"), "no authenticated Key Vault request without a token");
    }

    @Test
    void anAuthorityOverPlainHttpIsRefusedBeforeAnyRequest() {
        props.put("AZURE_AUTHORITY_HOST", "http://127.0.0.1:" + entra.authorityHost().getPort() + "/");
        String msg = assertThrows(KmsUnavailableException.class, provider()::generateRootKey).getMessage();
        assertTrue(msg.contains("system property AZURE_AUTHORITY_HOST must be https://"), msg);
        assertTrue(entra.requests().isEmpty() && kv.calls("getKey:any") == 0, "refused before any I/O");
    }
}
