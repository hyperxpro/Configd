package io.configd.kms.azure;

import io.configd.common.config.ConfigException;
import io.configd.common.config.ConfigSource;
import io.configd.common.config.EnvShapedConfig;
import io.configd.common.kms.KmsBootContext;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AzureKeyVaultConfigTest {

    private static final KmsBootContext CTX = new KmsBootContext("node-7");
    private static final String P = AzureKeyVaultConfig.PREFIX;
    private static final String KEY = "https://configd-prod.vault.azure.net/keys/configd-root";
    private static final String VERSION = "0123456789abcdef0123456789abcdef";

    private static Map<String, String> minimal() {
        return new HashMap<>(Map.of(P + "key.id", KEY, P + "key.versions", VERSION));
    }

    private static AzureKeyVaultConfig parse(Map<String, String> m) {
        return AzureKeyVaultConfig.parse(new MapConfig(m), CTX);
    }

    private static String refusal(Map<String, String> m) {
        return assertThrows(ConfigException.class, () -> parse(m)).getMessage();
    }

    @Test
    void everyKeyIsReachableFromTheEnvironment() {
        for (String suffix : AzureKeyVaultConfig.KEYS) {
            String key = P + suffix;
            assertTrue(key.matches("[a-z0-9]+(\\.[a-z0-9]+)*"),
                    key + " must be lowercase dotted: EnvConfigSource can only produce such keys");
            String envName = key.toUpperCase(Locale.ROOT).replace('.', '_');
            ConfigSource env = EnvShapedConfig.fromEnv(Map.of(envName, "v"));
            assertEquals("v", env.getString(key).orElse(null), envName + " must reach " + key);
        }
    }

    @Test
    void noStaticCredentialKeyExists() {
        for (String suffix : AzureKeyVaultConfig.KEYS) {
            assertFalse(suffix.contains("secret") || suffix.contains("password") || suffix.contains("certificate")
                            || suffix.contains("token"),
                    suffix + ": credentials come from workload or managed identity, never from Configd config");
        }
    }

    @Test
    void configuresPurelyFromEnvironmentVariables() {
        Map<String, String> env = new HashMap<>();
        env.put("CONFIGD_KMS_AZURE_KEY_ID", KEY + "/" + VERSION);
        env.put("CONFIGD_KMS_AZURE_AAD_CONTEXT", "cluster-1/node-7");
        env.put("CONFIGD_KMS_AZURE_TIMEOUT_MS", "8000");
        env.put("CONFIGD_KMS_AZURE_ATTEMPT_TIMEOUT_MS", "3000");
        env.put("CONFIGD_KMS_AZURE_MANAGED_IDENTITY_CLIENT_ID", "00000000-1111-2222-3333-444444444444");
        env.put("CONFIGD_KMS_AZURE_IDENTITY_INSTANCE_DISCOVERY", "false");
        AzureKeyVaultConfig cfg = AzureKeyVaultConfig.parse(EnvShapedConfig.fromEnv(env), CTX);
        assertEquals(KEY + "/" + VERSION, cfg.keyId().toString());
        assertEquals("cluster-1/node-7", cfg.aadContext());
        assertEquals(8000, cfg.timeout().toMillis());
        assertEquals(3000, cfg.attemptTimeout().toMillis());
        assertEquals("00000000-1111-2222-3333-444444444444", cfg.managedIdentityClientId());
        assertFalse(cfg.instanceDiscovery());
    }

    @Test
    void parsesDefaults() {
        AzureKeyVaultConfig cfg = parse(minimal());
        assertEquals(KEY, cfg.keyId().toString());
        assertFalse(cfg.keyId().versioned(), "unversioned: each seal uses the key's current version");
        assertEquals("node-7", cfg.aadContext(), "the AAD context defaults to the boot nodeId");
        assertEquals(AzureKeyVaultConfig.DEFAULT_TIMEOUT_MS, cfg.timeout().toMillis());
        assertEquals(AzureKeyVaultConfig.DEFAULT_TIMEOUT_MS / 2, cfg.attemptTimeout().toMillis());
        assertFalse(cfg.allowInsecureHttp());
        assertNull(cfg.proxy());
        assertNull(cfg.caFile());
        assertTrue(cfg.challengeResourceVerification());
        assertTrue(cfg.instanceDiscovery());
    }

    @Test
    void anUnversionedKeyIdNeedsTheVersionsACarrierMayName() {
        Map<String, String> m = minimal();
        m.remove(P + "key.versions");
        String msg = refusal(m);
        assertTrue(msg.contains(P + "key.versions") && msg.contains("import"), msg);
        for (String blank : new String[]{"", " "}) {
            m.put(P + "key.versions", blank);
            assertTrue(refusal(m).contains("is unset"), "a blank list reads as unset: '" + blank + "'");
        }
        for (String bad : new String[]{"0123", VERSION + ",", VERSION + ";" + VERSION, "g" + VERSION.substring(1)}) {
            m.put(P + "key.versions", bad);
            assertTrue(refusal(m).startsWith(P + "key.versions must be"), "'" + bad + "'");
        }
        String other = "fedcba9876543210fedcba9876543210";
        m.put(P + "key.versions", " " + VERSION.toUpperCase(Locale.ROOT) + " , " + other);
        assertEquals(java.util.Set.of(VERSION, other), parse(m).acceptedVersions(), "trimmed, case-folded");
    }

    @Test
    void aVersionedKeyIdIsAcceptedAndKeyVersionsAddsTheOlderOnes() {
        Map<String, String> m = new HashMap<>(Map.of(P + "key.id", KEY + "/" + VERSION));
        AzureKeyVaultConfig pinned = parse(m);
        assertEquals(java.util.Set.of(VERSION), pinned.acceptedVersions());
        KeyVaultKeyId mine = KeyVaultKeyId.parse(KEY + "/" + VERSION);
        assertTrue(pinned.accepts(mine));
        assertFalse(pinned.accepts(KeyVaultKeyId.parse(KEY + "/fedcba9876543210fedcba9876543210")),
                "another version of the same key");
        assertFalse(pinned.accepts(KeyVaultKeyId.parse(KEY)), "no version at all");
        assertFalse(pinned.accepts(KeyVaultKeyId.parse("https://configd-prod.vault.azure.net/keys/other/" + VERSION)),
                "the same version string under another key");
        m.put(P + "key.versions", "fedcba9876543210fedcba9876543210");
        assertTrue(parse(m).accepts(KeyVaultKeyId.parse(KEY + "/fedcba9876543210fedcba9876543210")),
                "a rotated-away version a carrier still names");
    }

    @Test
    void missingKeyIdFailsLoud() {
        assertTrue(refusal(new HashMap<>()).contains("missing required config " + P + "key.id"));
    }

    @Test
    void keyIdMustBeAnHttpsKeyIdentifier() {
        for (String bad : new String[]{
                "configd-root",
                "http://configd-prod.vault.azure.net/keys/configd-root",
                "https://configd-prod.vault.azure.net/keys/",
                "https://configd-prod.vault.azure.net/keys/configd_root",
                "https://configd-prod.vault.azure.net/keys/configd-root/not-a-version",
                "https://configd-prod.vault.azure.net/keys/configd-root/" + VERSION + "/extra",
                "https://configd-prod.vault.azure.net/keys/configd-root/",
                "https://configd-prod.vault.azure.net/keys/configd-root?api-version=7.6",
                "https://configd-prod.vault.azure.net/keys/configd-root#frag",
                "https://configd-prod.vault.azure.net/certificates/configd-root"}) {
            Map<String, String> m = minimal();
            m.put(P + "key.id", bad);
            String msg = refusal(m);
            assertTrue(msg.startsWith(P + "key.id"), msg);
        }
    }

    @Test
    void aSecretIdentifierIsRefusedByName() {
        Map<String, String> m = minimal();
        m.put(P + "key.id", "https://configd-prod.vault.azure.net/secrets/configd-root");
        assertTrue(refusal(m).contains("names a Key Vault secret"));
    }

    @Test
    void managedHsmIsRefusedAsUntested() {
        Map<String, String> m = minimal();
        m.put(P + "key.id", "https://configd.managedhsm.azure.net/keys/configd-root");
        assertTrue(refusal(m).contains("Managed HSM"));
    }

    @Test
    void credentialBearingUrlsAreNeverQuoted() {
        String token = "user:pa55-not-to-be-quoted";
        for (String key : new String[]{"key.id", "proxy.url"}) {
            Map<String, String> m = minimal();
            m.put(P + key, key.equals("key.id") ? "https://" + token + "@vault.example/keys/k"
                    : "http://" + token + "@proxy.internal:3128");
            String msg = refusal(m);
            assertTrue(msg.contains("user-info"), msg);
            assertFalse(msg.contains("pa55"), "a credential-bearing URL must never be quoted: " + msg);
        }
    }

    @Test
    void malformedSettingsFailAtParseNotAtFirstRequest() {
        Map<String, Map.Entry<String, String>> bad = Map.of(
                "zero timeout", Map.entry("timeout.ms", "0"),
                "huge timeout", Map.entry("timeout.ms", Long.toString(AzureKeyVaultConfig.MAX_TIMEOUT_MS + 1)),
                "non-numeric timeout", Map.entry("timeout.ms", "soon"),
                "attempt beyond the operation", Map.entry("attempt.timeout.ms", "999999"),
                "control character in the context", Map.entry("aad.context", "node\n7"),
                "oversized context", Map.entry("aad.context", "x".repeat(AzureKeyVaultConfig.MAX_AAD_CONTEXT_CHARS + 1)),
                "https proxy", Map.entry("proxy.url", "https://proxy.internal:3128"),
                "portless proxy", Map.entry("proxy.url", "http://proxy.internal"),
                "bad client id", Map.entry("managed.identity.client.id", "not a guid"),
                "missing CA file", Map.entry("tls.ca.file", "/nonexistent/ca.pem"));
        bad.forEach((what, kv) -> {
            Map<String, String> m = minimal();
            m.put(P + kv.getKey(), kv.getValue());
            assertThrows(ConfigException.class, () -> parse(m), what);
        });
    }

    @Test
    void booleansAreStrict() {
        for (String key : new String[]{"allow.insecure.http", "challenge.resource.verification",
                "identity.instance.discovery"}) {
            for (String v : new String[]{"yes", "1", "on", "tru"}) {
                Map<String, String> m = minimal();
                m.put(P + key, v);
                assertThrows(ConfigException.class, () -> parse(m), key + "=" + v);
            }
            Map<String, String> m = minimal();
            m.put(P + key, " TRUE ");
            parse(m);
        }
    }

    @Test
    void challengeResourceVerificationCanBeSkippedOnlyForALoopbackEmulator() {
        Map<String, String> m = minimal();
        m.put(P + "challenge.resource.verification", "false");
        assertTrue(refusal(m).contains("literal loopback"));
        for (String host : new String[]{"localhost", "127.0.0.1", "[::1]"}) {
            m.put(P + "key.id", "https://" + host + ":8443/keys/configd-root");
            assertFalse(parse(m).challengeResourceVerification(), host);
        }
        m.put(P + "key.id", "https://localhost.attacker.example/keys/configd-root");
        assertThrows(ConfigException.class, () -> parse(m), "a name merely starting with localhost is not loopback");
    }

    @Test
    void caFileMustHoldCertificates(@TempDir Path dir) throws IOException {
        Path junk = dir.resolve("junk.pem");
        Files.writeString(junk, "not a certificate");
        Map<String, String> m = minimal();
        m.put(P + "tls.ca.file", junk.toString());
        assertTrue(refusal(m).contains("X.509"));
        m.put(P + "tls.ca.file", TestTls.get().caPem.toString());
        assertEquals(1, parse(m).caCertificates().size());
    }

    @Test
    void toStringNamesEveryNonSecretSettingAndOnlyProxyOrigins() {
        Map<String, String> m = minimal();
        m.put(P + "proxy.url", "http://proxy.internal:3128/");
        String s = parse(m).toString();
        for (String part : new String[]{KEY, "node-7", "proxy=http://proxy.internal:3128", "timeout=",
                "challengeResourceVerification=true", "instanceDiscovery=true"}) {
            assertTrue(s.contains(part), part + " in " + s);
        }
    }

    @Test
    void jdkHostnameVerificationSwitchRefusesTheProviderUnlessTheVaultIsLoopback() {
        String prop = io.configd.common.kms.JdkHttpClientSwitches.DISABLE_HOSTNAME_VERIFICATION;
        for (FixedSwitches on : new FixedSwitches[]{FixedSwitches.live(prop, ""), FixedSwitches.live(prop, "TRUE"),
                // Set at launch and cleared since: the JDK read it once, so it is still in force.
                FixedSwitches.launchedWith("-D" + prop + "=true")}) {
            String msg = assertThrows(ConfigException.class,
                    () -> AzureKeyVaultConfig.parse(new MapConfig(minimal()), CTX, on)).getMessage();
            assertTrue(msg.contains("-D" + prop) && msg.contains("https://configd-prod.vault.azure.net"), msg);
        }
        AzureKeyVaultConfig.parse(new MapConfig(minimal()), CTX, FixedSwitches.live(prop, "false"));
        AzureKeyVaultConfig.parse(new MapConfig(minimal()), CTX, FixedSwitches.none());
        Map<String, String> emulator = minimal();
        emulator.put(P + "key.id", "https://localhost:8443/keys/configd-root");
        AzureKeyVaultConfig.parse(new MapConfig(emulator), CTX, FixedSwitches.live(prop, "true"));
    }

    @Test
    void jdkHeaderLoggingRefusesTheProviderUnlessTheVaultIsLoopback() {
        String prop = io.configd.common.kms.JdkHttpClientSwitches.LOG;
        for (FixedSwitches on : new FixedSwitches[]{FixedSwitches.live(prop, "headers"),
                FixedSwitches.live(prop, "errors,all"), FixedSwitches.launchedWith("-D" + prop + "=headers")}) {
            String msg = assertThrows(ConfigException.class,
                    () -> AzureKeyVaultConfig.parse(new MapConfig(minimal()), CTX, on)).getMessage();
            assertTrue(msg.contains("-D" + prop) && msg.contains("bearer token"), msg);
        }
        AzureKeyVaultConfig.parse(new MapConfig(minimal()), CTX, FixedSwitches.live(prop, "errors,requests"));
        Map<String, String> emulator = minimal();
        emulator.put(P + "key.id", "https://127.0.0.1:8443/keys/configd-root");
        AzureKeyVaultConfig.parse(new MapConfig(emulator), CTX, FixedSwitches.live(prop, "headers"));
    }

    @Test
    void aTlsPlaintextDumpOrAnHttp2HeaderTraceRefusesTheProviderUnlessTheVaultIsLoopback() {
        String debug = io.configd.common.kms.JdkHttpClientSwitches.TLS_DEBUG;
        String hpack = io.configd.common.kms.JdkHttpClientSwitches.HPACK_LOG;
        for (FixedSwitches on : new FixedSwitches[]{FixedSwitches.live(debug, "all"),
                FixedSwitches.launchedWith("-D" + debug + "=ssl:record:plaintext"), FixedSwitches.live(debug, "")}) {
            String msg = assertThrows(ConfigException.class,
                    () -> AzureKeyVaultConfig.parse(new MapConfig(minimal()), CTX, on)).getMessage();
            assertTrue(msg.contains("-D" + debug) && msg.contains("plaintext"), msg);
        }
        String msg = assertThrows(ConfigException.class, () -> AzureKeyVaultConfig.parse(new MapConfig(minimal()), CTX,
                FixedSwitches.launchedWith("-D" + hpack + "=NORMAL"))).getMessage();
        assertTrue(msg.contains(hpack) && msg.contains("bearer token"), msg);
        AzureKeyVaultConfig.parse(new MapConfig(minimal()), CTX, FixedSwitches.live(debug, "ssl:handshake"));
        Map<String, String> emulator = minimal();
        emulator.put(P + "key.id", "https://127.0.0.1:8443/keys/configd-root");
        AzureKeyVaultConfig.parse(new MapConfig(emulator), CTX, FixedSwitches.live(debug, "all"));
        AzureKeyVaultConfig.parse(new MapConfig(emulator), CTX, FixedSwitches.live(hpack, "EXTRA"));
    }

    @Test
    void theProvidersClientIsPinnedToHttp11SoTheHpackHeaderTraceNeverSeesItsHeaders() {
        try (ProviderHttpClient http = ProviderHttpClient.create(parse(minimal()))) {
            assertEquals(java.net.http.HttpClient.Version.HTTP_1_1, http.httpVersion(),
                    "azure-core may ask its builder for any version; the provider's builder keeps HTTP/1.1");
        }
    }

    @Test
    void keyIdentifiersCompareByVaultKeyAndVersion() {
        KeyVaultKeyId a = KeyVaultKeyId.parse("https://Vault.Example:443/keys/K1/" + VERSION.toUpperCase(Locale.ROOT));
        KeyVaultKeyId b = KeyVaultKeyId.parse("https://vault.example/keys/k1/" + VERSION);
        assertEquals("https://vault.example/keys/K1/" + VERSION, a.toString(), "canonical: lower host, no :443");
        assertTrue(a.sameVersion(b), "hosts and names compare case-insensitively, versions as hex");
        assertTrue(a.sameKey(KeyVaultKeyId.parse("https://vault.example/keys/k1")));
        assertFalse(a.sameKey(KeyVaultKeyId.parse("https://vault.example:8443/keys/k1")), "the port is identity");
        assertFalse(a.sameKey(KeyVaultKeyId.parse("https://other.example/keys/k1")));
        assertFalse(a.sameVersion(KeyVaultKeyId.parse("https://vault.example/keys/k1")), "no version, no match");
    }
}
