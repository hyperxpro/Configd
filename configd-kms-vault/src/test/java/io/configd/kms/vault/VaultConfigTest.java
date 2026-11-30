package io.configd.kms.vault;

import io.configd.common.config.ConfigException;
import io.configd.common.config.ConfigSource;
import io.configd.common.config.EnvShapedConfig;
import io.configd.common.kms.JdkHttpClientSwitches;
import io.configd.common.kms.KmsBootContext;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VaultConfigTest {

    @Test
    void everyKeyIsReachableFromTheEnvironment() {
        for (String suffix : VaultConfig.KEYS) {
            String key = VaultConfig.PREFIX + suffix;
            assertTrue(key.matches("[a-z0-9]+(\\.[a-z0-9]+)*"),
                    key + " must be lowercase dotted: EnvConfigSource can only produce such keys");
            String envName = key.toUpperCase(Locale.ROOT).replace('.', '_');
            ConfigSource env = EnvShapedConfig.fromEnv(Map.of(envName, "v"));
            assertEquals("v", env.getString(key).orElse(null), envName + " must reach " + key);
        }
    }

    @Test
    void configuresAppRoleVaultPurelyFromEnvironmentVariables(@TempDir Path dir) throws Exception {
        Path ca = dir.resolve("vault-ca.pem");
        Files.writeString(ca, "unused by parse");
        Map<String, String> env = new HashMap<>();
        env.put("CONFIGD_KMS_VAULT_ADDRESS", "https://vault.internal:8200");
        env.put("CONFIGD_KMS_VAULT_TRANSIT_MOUNT", "team-a/transit");
        env.put("CONFIGD_KMS_VAULT_TRANSIT_KEY_NAME", "configd-root-kek");
        env.put("CONFIGD_KMS_VAULT_NAMESPACE", "admin/team-a");
        env.put("CONFIGD_KMS_VAULT_TLS_CA_FILE", ca.toString());
        env.put("CONFIGD_KMS_VAULT_AAD_CONTEXT", "cluster-1/node-7");
        env.put("CONFIGD_KMS_VAULT_BITS", "512");
        env.put("CONFIGD_KMS_VAULT_TIMEOUT_MS", "2500");
        env.put("CONFIGD_KMS_VAULT_AUTH_METHOD", "approle");
        env.put("CONFIGD_KMS_VAULT_AUTH_APPROLE_ROLE_ID", "role-from-env");
        env.put("CONFIGD_KMS_VAULT_AUTH_APPROLE_SECRET_ID", "secret-from-env");
        VaultConfig cfg = VaultConfig.parse(EnvShapedConfig.fromEnv(env), CTX);
        assertEquals("https://vault.internal:8200", cfg.address());
        assertEquals("team-a/transit", cfg.transitMount());
        assertEquals("configd-root-kek", cfg.keyName());
        assertEquals("admin/team-a", cfg.namespace());
        assertEquals(ca, cfg.caFile());
        assertEquals("cluster-1/node-7", cfg.aadContext());
        assertEquals(512, cfg.bits());
        assertEquals(2500, cfg.timeout().toMillis());
        assertEquals(VaultConfig.Auth.Method.APPROLE, cfg.auth().method());
        assertEquals("role-from-env", cfg.auth().roleId());
        assertEquals("secret-from-env", cfg.auth().secretId());
    }

    @Test
    void configuresTokenAuthAndSecretFilesFromEnvironmentVariables(@TempDir Path dir) throws Exception {
        Path tokenFile = dir.resolve("token");
        Files.writeString(tokenFile, "hvs.from-file\n");
        Path secretFile = dir.resolve("secret-id");
        Files.writeString(secretFile, "secret-id-from-file\n");
        VaultConfig token = VaultConfig.parse(EnvShapedConfig.fromEnv(Map.of(
                "CONFIGD_KMS_VAULT_ADDRESS", "http://127.0.0.1:8200",
                "CONFIGD_KMS_VAULT_TRANSIT_KEY_NAME", "k",
                "CONFIGD_KMS_VAULT_AUTH_METHOD", "token",
                "CONFIGD_KMS_VAULT_AUTH_TOKEN_FILE", tokenFile.toString())), CTX);
        assertEquals("hvs.from-file", token.auth().token(), "file contents are trimmed");
        VaultConfig approle = VaultConfig.parse(EnvShapedConfig.fromEnv(Map.of(
                "CONFIGD_KMS_VAULT_ADDRESS", "http://127.0.0.1:8200",
                "CONFIGD_KMS_VAULT_TRANSIT_KEY_NAME", "k",
                "CONFIGD_KMS_VAULT_AUTH_APPROLE_ROLE_ID", "r",
                "CONFIGD_KMS_VAULT_AUTH_APPROLE_SECRET_ID_FILE", secretFile.toString())), CTX);
        assertEquals("secret-id-from-file", approle.auth().secretId());
    }

    @Test
    void oldCamelCaseKeysAreNotRead() {
        Map<String, String> m = minimal();
        m.remove("configd.kms.vault.transit.key.name");
        m.put("configd.kms.vault.transitKeyName", "legacy");
        assertThrows(ConfigException.class, () -> VaultConfig.parse(new MapConfig(m), CTX),
                "one spelling only: the pre-rename key must not silently still work");
    }

    @Test
    void toStringRedactsSecretIdAndToken() {
        VaultConfig approle = VaultConfig.parse(new MapConfig(minimal()), CTX);
        assertFalse(approle.toString().contains("secret-xyz"), approle.toString());
        assertFalse(approle.auth().toString().contains("secret-xyz"), approle.auth().toString());
        assertTrue(approle.toString().contains("secretId=<redacted>"), approle.toString());
        assertTrue(approle.toString().contains("roleId=role-abc"), "the non-secret role id stays visible");

        VaultConfig token = VaultConfig.parse(new MapConfig(Map.of(
                "configd.kms.vault.address", "http://localhost:8200",
                "configd.kms.vault.transit.key.name", "k",
                "configd.kms.vault.auth.method", "token",
                "configd.kms.vault.auth.token", "s.rootdev-token-value")), CTX);
        assertFalse(token.toString().contains("s.rootdev-token-value"), token.toString());
        assertTrue(token.toString().contains("token=<redacted>"), token.toString());
    }

    @Test
    void addressWithEmbeddedCredentialsIsRefusedWithoutEchoingThem() {
        Map<String, String> m = minimal();
        m.put("configd.kms.vault.address", "https://user:hunter2-password@vault.internal:8200");
        ConfigException ex = assertThrows(ConfigException.class, () -> VaultConfig.parse(new MapConfig(m), CTX));
        assertFalse(ex.getMessage().contains("hunter2"), ex.getMessage());
    }

    @Test
    void malformedAddressMountKeyNamespaceAndTimeoutFailAtParseNotAtFirstRequest() {
        Map<String, Map.Entry<String, String>> bad = new java.util.LinkedHashMap<>();
        bad.put("space in host", Map.entry("configd.kms.vault.address", "http://vault internal:8200"));
        bad.put("non-http scheme", Map.entry("configd.kms.vault.address", "file:///etc/passwd"));
        bad.put("query in address", Map.entry("configd.kms.vault.address", "http://vault:8200?x=1"));
        bad.put("mount path traversal", Map.entry("configd.kms.vault.transit.mount", "../sys"));
        bad.put("mount empty segment", Map.entry("configd.kms.vault.transit.mount", "a//b"));
        bad.put("key with slash", Map.entry("configd.kms.vault.transit.key.name", "a/b"));
        bad.put("namespace with CRLF", Map.entry("configd.kms.vault.namespace", "ns\r\nX-Injected: 1"));
        bad.put("zero timeout", Map.entry("configd.kms.vault.timeout.ms", "0"));
        bad.put("huge timeout", Map.entry("configd.kms.vault.timeout.ms", Long.toString(Long.MAX_VALUE)));
        for (Map.Entry<String, Map.Entry<String, String>> c : bad.entrySet()) {
            Map<String, String> m = minimal();
            m.put(c.getValue().getKey(), c.getValue().getValue());
            assertThrows(ConfigException.class, () -> VaultConfig.parse(new MapConfig(m), CTX), c.getKey());
        }
    }

    @Test
    void tokenWithControlCharactersIsRefusedWithoutEchoingIt() {
        ConfigException ex = assertThrows(ConfigException.class, () -> VaultConfig.parse(new MapConfig(Map.of(
                "configd.kms.vault.address", "http://localhost:8200",
                "configd.kms.vault.transit.key.name", "k",
                "configd.kms.vault.auth.method", "token",
                "configd.kms.vault.auth.token", "hvs.abc\ndef")), CTX));
        assertFalse(ex.getMessage().contains("hvs.abc"), ex.getMessage());
    }

    private static final KmsBootContext CTX = new KmsBootContext("node-7");

    private static Map<String, String> minimal() {
        return new java.util.HashMap<>(Map.of(
                "configd.kms.vault.address", "https://vault.internal:8200/",
                "configd.kms.vault.transit.key.name", "configd-root-kek",
                "configd.kms.vault.auth.approle.role.id", "role-abc",
                "configd.kms.vault.auth.approle.secret.id", "secret-xyz"));
    }

    @Test
    void parsesDefaultsAndAppRole() {
        VaultConfig cfg = VaultConfig.parse(new MapConfig(minimal()), CTX);
        assertEquals("https://vault.internal:8200", cfg.address(), "trailing slash trimmed");
        assertEquals("transit", cfg.transitMount(), "default mount");
        assertEquals("configd-root-kek", cfg.keyName());
        assertNull(cfg.namespace());
        assertEquals("node-7", cfg.aadContext(), "AAD defaults to the boot nodeId");
        assertEquals(256, cfg.bits());
        assertEquals(VaultConfig.Auth.Method.APPROLE, cfg.auth().method());
        assertEquals("role-abc", cfg.auth().roleId());
        assertEquals("secret-xyz", cfg.auth().secretId());
    }

    @Test
    void honoursExplicitOverrides() {
        Map<String, String> m = minimal();
        m.put("configd.kms.vault.transit.mount", "transit-2");
        m.put("configd.kms.vault.namespace", "team-a");
        m.put("configd.kms.vault.aad.context", "custom-aad");
        m.put("configd.kms.vault.bits", "512");
        m.put("configd.kms.vault.timeout.ms", "1500");
        VaultConfig cfg = VaultConfig.parse(new MapConfig(m), CTX);
        assertEquals("transit-2", cfg.transitMount());
        assertEquals("team-a", cfg.namespace());
        assertEquals("custom-aad", cfg.aadContext());
        assertEquals(512, cfg.bits());
        assertEquals(1500, cfg.timeout().toMillis());
    }

    @Test
    void tokenAuthMethod() {
        Map<String, String> m = new java.util.HashMap<>(Map.of(
                "configd.kms.vault.address", "http://localhost:8200",
                "configd.kms.vault.transit.key.name", "k",
                "configd.kms.vault.auth.method", "token",
                "configd.kms.vault.auth.token", "s.rootdev"));
        VaultConfig cfg = VaultConfig.parse(new MapConfig(m), CTX);
        assertEquals(VaultConfig.Auth.Method.TOKEN, cfg.auth().method());
        assertEquals("s.rootdev", cfg.auth().token());
    }

    @Test
    void missingRequiredAddressFailsLoud() {
        Map<String, String> m = minimal();
        m.remove("configd.kms.vault.address");
        ConfigException ex = assertThrows(ConfigException.class, () -> VaultConfig.parse(new MapConfig(m), CTX));
        org.junit.jupiter.api.Assertions.assertTrue(ex.getMessage().contains("address"));
    }

    @Test
    void missingKeyNameFailsLoud() {
        Map<String, String> m = minimal();
        m.remove("configd.kms.vault.transit.key.name");
        assertThrows(ConfigException.class, () -> VaultConfig.parse(new MapConfig(m), CTX));
    }

    @Test
    void appRoleWithoutSecretFailsLoud() {
        Map<String, String> m = minimal();
        m.remove("configd.kms.vault.auth.approle.secret.id");
        assertThrows(ConfigException.class, () -> VaultConfig.parse(new MapConfig(m), CTX));
    }

    @Test
    void unsupportedAuthMethodFailsLoud() {
        Map<String, String> m = minimal();
        m.put("configd.kms.vault.auth.method", "kubernetes");
        ConfigException ex = assertThrows(ConfigException.class, () -> VaultConfig.parse(new MapConfig(m), CTX));
        org.junit.jupiter.api.Assertions.assertTrue(ex.getMessage().contains("kubernetes"));
    }

    @Test
    void invalidBitsFailsLoud() {
        Map<String, String> m = minimal();
        m.put("configd.kms.vault.bits", "300");
        assertThrows(ConfigException.class, () -> VaultConfig.parse(new MapConfig(m), CTX));
    }

    @Test
    void jdkHostnameVerificationSwitchRefusesTheProviderUnlessVaultIsLoopback() {
        String prop = JdkHttpClientSwitches.DISABLE_HOSTNAME_VERIFICATION;
        // The JDK's own reading: set and empty, or "true" in any case, disables hostname checks; and it reads the
        // switch once, so one given at launch and cleared since is still in force.
        for (JdkHttpClientSwitches.Sources on : List.of(live(prop, ""), live(prop, "TRUE"),
                launched("-D" + prop + "=true"))) {
            String msg = assertThrows(ConfigException.class,
                    () -> VaultConfig.parse(new MapConfig(minimal()), CTX, on)).getMessage();
            assertTrue(msg.contains("-D" + prop) && msg.contains("https://vault.internal:8200"), msg);
            assertFalse(msg.contains("secret-xyz"), msg);
        }
        for (String value : new String[]{"false", "no"}) {
            VaultConfig.parse(new MapConfig(minimal()), CTX, live(prop, value));
        }
        for (String loopback : new String[]{"https://127.0.0.1:8200", "https://localhost:8200", "http://[::1]:8200"}) {
            Map<String, String> m = minimal();
            m.put("configd.kms.vault.address", loopback);
            VaultConfig.parse(new MapConfig(m), CTX, live(prop, "true"));
        }
        VaultConfig.parse(new MapConfig(minimal()), CTX, launched("-Xmx1g"));
    }

    @Test
    void jdkHeaderLoggingRefusesTheProviderUnlessVaultIsLoopback() {
        String prop = JdkHttpClientSwitches.LOG;
        for (JdkHttpClientSwitches.Sources on : List.of(live(prop, "headers"), live(prop, "errors,all"),
                launched("-D" + prop + "=headers"))) {
            String msg = assertThrows(ConfigException.class,
                    () -> VaultConfig.parse(new MapConfig(minimal()), CTX, on)).getMessage();
            assertTrue(msg.contains("-D" + prop) && msg.contains("X-Vault-Token"), msg);
        }
        VaultConfig.parse(new MapConfig(minimal()), CTX, live(prop, "errors,requests"));
        Map<String, String> m = minimal();
        m.put("configd.kms.vault.address", "http://127.0.0.1:8200");
        VaultConfig.parse(new MapConfig(m), CTX, live(prop, "headers"));
    }

    @Test
    void aTlsPlaintextDumpRefusesTheProviderUnlessVaultIsLoopback() {
        String prop = JdkHttpClientSwitches.TLS_DEBUG;
        for (JdkHttpClientSwitches.Sources on : List.of(live(prop, "all"), live(prop, ""),
                launched("-D" + prop + "=ssl:record:plaintext"), launched("-D" + prop))) {
            String msg = assertThrows(ConfigException.class,
                    () -> VaultConfig.parse(new MapConfig(minimal()), CTX, on)).getMessage();
            assertTrue(msg.contains("-D" + prop) && msg.contains("X-Vault-Token"), msg);
        }
        VaultConfig.parse(new MapConfig(minimal()), CTX, live(prop, "ssl:handshake"));
        Map<String, String> m = minimal();
        m.put("configd.kms.vault.address", "https://127.0.0.1:8200");
        VaultConfig.parse(new MapConfig(m), CTX, live(prop, "all"));
    }

    @Test
    void theClientIsPinnedToHttp11SoTheHpackHeaderTraceNeverSeesItsHeaders() {
        Map<String, String> m = minimal();
        m.put("configd.kms.vault.address", "http://127.0.0.1:8200");
        try (VaultTransitClient client = new VaultTransitClient(VaultConfig.parse(new MapConfig(m), CTX,
                switches(List.of(), Map.of())))) {
            assertEquals(java.net.http.HttpClient.Version.HTTP_1_1, client.httpVersion());
        }
    }

    private static JdkHttpClientSwitches.Sources live(String name, String value) {
        return switches(List.of(), Map.of(name, value));
    }

    private static JdkHttpClientSwitches.Sources launched(String arg) {
        return switches(List.of(arg), Map.of());
    }

    private static JdkHttpClientSwitches.Sources switches(List<String> launch, Map<String, String> live) {
        return new JdkHttpClientSwitches.Sources() {
            @Override
            public String liveProperty(String name) {
                return live.get(name);
            }

            @Override
            public List<String> launchArguments() {
                return launch;
            }

            @Override
            public String netProperty(String name) {
                return null;
            }
        };
    }
}
