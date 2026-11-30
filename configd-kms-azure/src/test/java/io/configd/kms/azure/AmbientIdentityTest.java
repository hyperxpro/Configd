package io.configd.kms.azure;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AmbientIdentityTest {

    private static final String TENANT = "11111111-2222-3333-4444-555555555555";
    private static final String CLIENT = "66666666-7777-8888-9999-000000000000";

    private final Map<String, String> env = new HashMap<>();
    private final Map<String, String> props = new HashMap<>();
    private final AmbientIdentity.Surroundings surroundings = new AmbientIdentity.Surroundings() {
        @Override
        public String environmentVariable(String name) {
            return env.get(name);
        }

        @Override
        public String systemProperty(String name) {
            return props.get(name);
        }
    };

    private AzureKeyVaultConfig cfg(boolean allowInsecureHttp) {
        Map<String, String> m = new HashMap<>();
        m.put(AzureKeyVaultConfig.PREFIX + "key.id", "https://configd.vault.azure.net/keys/configd-root");
        m.put(AzureKeyVaultConfig.PREFIX + "key.versions", Providers.SOME_VERSION);
        m.put(AzureKeyVaultConfig.PREFIX + "allow.insecure.http", Boolean.toString(allowInsecureHttp));
        return Providers.config(m);
    }

    private AmbientIdentity.Resolved resolve() {
        return AmbientIdentity.resolve(cfg(false), surroundings);
    }

    private String refusal() {
        return assertThrows(AzureKeyVaultException.class, this::resolve).getMessage();
    }

    @Test
    void nothingConfiguredMeansImdsWithASystemAssignedIdentity() {
        AmbientIdentity.Resolved r = resolve();
        assertNull(r.workloadIdentity(), "workload identity needs AZURE_FEDERATED_TOKEN_FILE");
        assertEquals("IMDS", r.managedIdentity().source());
        assertEquals(URI.create("http://169.254.169.254"), r.managedIdentity().endpoint());
        assertNull(r.managedIdentity().clientId());
    }

    @Test
    void workloadIdentityIsReadLikeAzureCoreDoesSystemPropertiesFirst() {
        env.put("AZURE_FEDERATED_TOKEN_FILE", "/var/run/secrets/azure/tokens/azure-identity-token");
        env.put("AZURE_TENANT_ID", "env-tenant");
        props.put("AZURE_TENANT_ID", TENANT);
        env.put("AZURE_CLIENT_ID", CLIENT);
        AmbientIdentity.WorkloadIdentity wi = resolve().workloadIdentity();
        assertEquals(TENANT, wi.tenantId(), "a system property wins over the environment, as in azure-core");
        assertEquals(CLIENT, wi.clientId());
        assertEquals(AmbientIdentity.DEFAULT_AUTHORITY_HOST, wi.authorityHost());
        assertEquals(CLIENT, resolve().managedIdentity().clientId(),
                "AZURE_CLIENT_ID also names a user-assigned managed identity, as in DefaultAzureCredential");
    }

    @Test
    void halfConfiguredWorkloadIdentityFailsClosed() {
        env.put("AZURE_FEDERATED_TOKEN_FILE", "/tokens/t");
        env.put("AZURE_CLIENT_ID", CLIENT);
        assertTrue(refusal().contains("AZURE_TENANT_ID is not"));
    }

    @Test
    void theAuthorityHostMustBeHttpsAndIsNeverQuoted() {
        env.put("AZURE_FEDERATED_TOKEN_FILE", "/tokens/t");
        env.put("AZURE_TENANT_ID", TENANT);
        env.put("AZURE_CLIENT_ID", CLIENT);
        for (String bad : new String[]{"http://login.example/", "https://user:pw-quoted@login.example/",
                "https://login.example/tenant", "https://login.example/?x=1", "ftp://login.example/"}) {
            env.put("AZURE_AUTHORITY_HOST", bad);
            String msg = refusal();
            assertTrue(msg.contains("environment variable AZURE_AUTHORITY_HOST"), msg);
            assertFalse(msg.contains("login.example") || msg.contains("pw-quoted"), "never quoted: " + msg);
        }
        env.put("AZURE_AUTHORITY_HOST", "https://login.microsoftonline.us/");
        assertEquals("https://login.microsoftonline.us/", resolve().workloadIdentity().authorityHost());
    }

    @Test
    void aRegionalAuthorityIsRefusedForWorkloadIdentity() {
        env.put("AZURE_FEDERATED_TOKEN_FILE", "/tokens/t");
        env.put("AZURE_TENANT_ID", TENANT);
        env.put("AZURE_CLIENT_ID", CLIENT);
        props.put("AZURE_REGIONAL_AUTHORITY_NAME", "westeurope");
        assertTrue(refusal().contains("AZURE_REGIONAL_AUTHORITY_NAME"));
    }

    @Test
    void managedIdentitySourcesFollowMsal4jsOrder() {
        env.put("IDENTITY_ENDPOINT", "http://127.0.0.1:41741/msi/token");
        env.put("IDENTITY_HEADER", "app-service-header");
        env.put("MSI_ENDPOINT", "http://localhost:50342/oauth2/token");
        assertEquals("App Service", resolve().managedIdentity().source());
        env.remove("IDENTITY_HEADER");
        assertEquals("Cloud Shell", resolve().managedIdentity().source());
        env.remove("MSI_ENDPOINT");
        env.put("IMDS_ENDPOINT", "http://localhost:40342");
        assertEquals("Azure Arc", resolve().managedIdentity().source());
        env.remove("IDENTITY_ENDPOINT");
        env.remove("IMDS_ENDPOINT");
        env.put("AZURE_POD_IDENTITY_AUTHORITY_HOST", "http://127.0.0.1:2579");
        assertEquals(URI.create("http://127.0.0.1:2579"), resolve().managedIdentity().endpoint());
        props.put("IDENTITY_ENDPOINT", "http://evil.example");
        props.put("IDENTITY_HEADER", "x");
        assertEquals("IMDS", resolve().managedIdentity().source(),
                "msal4j reads managed-identity settings from the environment only, so system properties are inert");
    }

    @Test
    void plainHttpManagedIdentityEndpointsNeedLoopbackImdsOrAnOptIn() {
        env.put("IDENTITY_ENDPOINT", "http://10.0.0.5:8081/msi/token");
        env.put("IDENTITY_HEADER", "app-service-header");
        String msg = refusal();
        assertTrue(msg.contains("App Service") && msg.contains("allow.insecure.http"), msg);
        assertFalse(msg.contains("10.0.0.5"), "the value is never quoted: " + msg);
        assertEquals("App Service", AmbientIdentity.resolve(cfg(true), surroundings).managedIdentity().source());
        env.put("IDENTITY_ENDPOINT", "https://10.0.0.5:8081/msi/token");
        resolve();
    }

    @Test
    void serviceFabricIsRefused() {
        env.put("IDENTITY_ENDPOINT", "https://localhost:2377/metadata/identity/oauth2/token");
        env.put("IDENTITY_HEADER", "sf-header");
        env.put("IDENTITY_SERVER_THUMBPRINT", "ABCDEF");
        assertTrue(refusal().contains("Service Fabric"));
    }

    @Test
    void anArcImdsEndpointIsCheckedToo() {
        env.put("IDENTITY_ENDPOINT", "http://localhost:40342/metadata/identity/oauth2/token");
        env.put("IMDS_ENDPOINT", "http://user:pw@localhost:40342");
        assertTrue(refusal().contains("IMDS_ENDPOINT"));
    }

    @Test
    void jdkHostnameVerificationSwitchRefusesEveryNonLoopbackHttpsTokenEndpoint() {
        AzureKeyVaultConfig cfg = loopbackVaultUnder(FixedSwitches.live(
                io.configd.common.kms.JdkHttpClientSwitches.DISABLE_HOSTNAME_VERIFICATION, ""));
        AmbientIdentity.resolve(cfg, surroundings); // IMDS is plain http: no TLS for the switch to weaken
        env.put("AZURE_FEDERATED_TOKEN_FILE", "/tokens/t");
        env.put("AZURE_TENANT_ID", TENANT);
        env.put("AZURE_CLIENT_ID", CLIENT);
        assertTrue(refusal(cfg).contains("the Entra ID authority host from the Azure public cloud default"));
        env.put("AZURE_AUTHORITY_HOST", "https://127.0.0.1:8443/");
        AmbientIdentity.resolve(cfg, surroundings);
        env.remove("AZURE_FEDERATED_TOKEN_FILE");
        env.put("IDENTITY_ENDPOINT", "https://10.0.0.5:8081/msi/token");
        env.put("IDENTITY_HEADER", "app-service-header");
        assertTrue(refusal(cfg).contains("App Service managed-identity endpoint"));
        env.put("IDENTITY_ENDPOINT", "http://127.0.0.1:41741/msi/token");
        AmbientIdentity.resolve(cfg, surroundings);
    }

    @Test
    void jdkHeaderLoggingRefusesEveryNonLoopbackTokenEndpointOverHttpToo() {
        AzureKeyVaultConfig cfg = loopbackVaultUnder(FixedSwitches.live(
                io.configd.common.kms.JdkHttpClientSwitches.LOG, "headers"));
        // The identity header (App Service) or the IMDS request would be printed whatever the scheme.
        assertTrue(refusal(cfg).contains("IMDS managed-identity endpoint"), refusal(cfg));
        env.put("IDENTITY_ENDPOINT", "http://127.0.0.1:41741/msi/token");
        env.put("IDENTITY_HEADER", "app-service-header");
        AmbientIdentity.resolve(cfg, surroundings);
        env.put("AZURE_FEDERATED_TOKEN_FILE", "/tokens/t");
        env.put("AZURE_TENANT_ID", TENANT);
        env.put("AZURE_CLIENT_ID", CLIENT);
        assertTrue(refusal(cfg).contains("Entra ID authority host"));
    }

    @Test
    void aTlsPlaintextDumpRefusesHttpsTokenEndpointsButNotPlainHttpOnes() {
        AzureKeyVaultConfig cfg = loopbackVaultUnder(FixedSwitches.live(
                io.configd.common.kms.JdkHttpClientSwitches.TLS_DEBUG, "all"));
        // IMDS is plain http: no TLS record to dump, so the switch cannot expose its token request.
        AmbientIdentity.resolve(cfg, surroundings);
        env.put("IDENTITY_ENDPOINT", "https://identity.example/msi/token");
        env.put("IDENTITY_HEADER", "app-service-header");
        String msg = refusal(cfg);
        assertTrue(msg.contains("App Service managed-identity endpoint") && msg.contains("plaintext"), msg);
        env.remove("IDENTITY_ENDPOINT");
        env.remove("IDENTITY_HEADER");
        env.put("AZURE_FEDERATED_TOKEN_FILE", "/tokens/t");
        env.put("AZURE_TENANT_ID", TENANT);
        env.put("AZURE_CLIENT_ID", CLIENT);
        assertTrue(refusal(cfg).contains("Entra ID authority host"), refusal(cfg));
    }

    private static AzureKeyVaultConfig loopbackVaultUnder(FixedSwitches jvm) {
        Map<String, String> m = new HashMap<>();
        m.put(AzureKeyVaultConfig.PREFIX + "key.id", "https://127.0.0.1:8443/keys/configd-root");
        m.put(AzureKeyVaultConfig.PREFIX + "key.versions", Providers.SOME_VERSION);
        return AzureKeyVaultConfig.parse(new MapConfig(m), new io.configd.common.kms.KmsBootContext("n"), jvm);
    }

    private String refusal(AzureKeyVaultConfig cfg) {
        return assertThrows(AzureKeyVaultException.class, () -> AmbientIdentity.resolve(cfg, surroundings))
                .getMessage();
    }

    @Test
    void theConfiguredClientIdWinsForManagedIdentity() {
        env.put("AZURE_CLIENT_ID", CLIENT);
        Map<String, String> m = Providers.settings("https://configd.vault.azure.net/keys/k/" + Providers.SOME_VERSION, "a",
                Duration.ofSeconds(5));
        m.remove(AzureKeyVaultConfig.PREFIX + "challenge.resource.verification");
        m.put(AzureKeyVaultConfig.PREFIX + "managed.identity.client.id", TENANT);
        assertEquals(TENANT, AmbientIdentity.resolve(Providers.config(m), surroundings).managedIdentity().clientId());
    }
}
