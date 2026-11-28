package io.configd.kms.aws;

import io.configd.common.config.ConfigException;
import io.configd.common.config.ConfigSource;
import io.configd.common.config.EnvShapedConfig;
import io.configd.common.kms.KmsBootContext;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AwsKmsConfigTest {

    private static final KmsBootContext CTX = new KmsBootContext("node-7");
    private static final String KEY_ARN = "arn:aws:kms:eu-west-1:111122223333:key/1234abcd-12ab-34cd-56ef-1234567890ab";

    private static Map<String, String> minimal() {
        return new HashMap<>(Map.of(
                "configd.kms.aws.key.id", "alias/configd-root",
                "configd.kms.aws.region", "eu-west-1"));
    }

    @Test
    void everyKeyIsReachableFromTheEnvironment() {
        for (String suffix : AwsKmsConfig.KEYS) {
            String key = AwsKmsConfig.PREFIX + suffix;
            assertTrue(key.matches("[a-z0-9]+(\\.[a-z0-9]+)*"),
                    key + " must be lowercase dotted: EnvConfigSource can only produce such keys");
            String envName = key.toUpperCase(Locale.ROOT).replace('.', '_');
            ConfigSource env = EnvShapedConfig.fromEnv(Map.of(envName, "v"));
            assertEquals("v", env.getString(key).orElse(null), envName + " must reach " + key);
        }
    }

    @Test
    void noStaticCredentialKeyExists() {
        for (String suffix : AwsKmsConfig.KEYS) {
            assertFalse(suffix.contains("secret") || suffix.contains("access") || suffix.contains("token"),
                    suffix + ": credentials come from the SDK default chain, never from Configd config");
        }
    }

    @Test
    void configuresPurelyFromEnvironmentVariables() {
        Map<String, String> env = new HashMap<>();
        env.put("CONFIGD_KMS_AWS_KEY_ID", "alias/team-a/configd");
        env.put("CONFIGD_KMS_AWS_REGION", "us-gov-west-1");
        env.put("CONFIGD_KMS_AWS_ENDPOINT", "https://vpce-0abc.kms.us-gov-west-1.vpce.amazonaws.com");
        env.put("CONFIGD_KMS_AWS_TIMEOUT_MS", "8000");
        env.put("CONFIGD_KMS_AWS_ATTEMPT_TIMEOUT_MS", "3000");
        env.put("CONFIGD_KMS_AWS_AAD_CONTEXT", "cluster-1/node-7");
        AwsKmsConfig cfg = AwsKmsConfig.parse(EnvShapedConfig.fromEnv(env), CTX);
        assertEquals("alias/team-a/configd", cfg.keyId());
        assertEquals("us-gov-west-1", cfg.region());
        assertEquals(URI.create("https://vpce-0abc.kms.us-gov-west-1.vpce.amazonaws.com"), cfg.endpoint());
        assertEquals(8000, cfg.timeout().toMillis());
        assertEquals(3000, cfg.attemptTimeout().toMillis());
        assertEquals("cluster-1/node-7", cfg.aadContext());
    }

    @Test
    void parsesDefaults() {
        AwsKmsConfig cfg = AwsKmsConfig.parse(new MapConfig(minimal()), CTX);
        assertEquals("alias/configd-root", cfg.keyId());
        assertEquals("eu-west-1", cfg.region());
        assertNull(cfg.endpoint(), "no override: the SDK resolves the regional endpoint");
        assertEquals(AwsKmsConfig.DEFAULT_TIMEOUT_MS, cfg.timeout().toMillis());
        assertEquals(AwsKmsConfig.DEFAULT_TIMEOUT_MS / 2, cfg.attemptTimeout().toMillis(), "half: room for a retry");
        assertEquals("node-7", cfg.aadContext(), "the EncryptionContext defaults to the boot nodeId");
    }

    @Test
    void regionIsTakenFromAKeyOrAliasArnAndMustAgreeWithAnExplicitOne() {
        assertEquals("eu-west-1", AwsKmsConfig.parse(new MapConfig(Map.of("configd.kms.aws.key.id", KEY_ARN)), CTX)
                .region());
        assertEquals("ap-southeast-2", AwsKmsConfig.parse(new MapConfig(Map.of("configd.kms.aws.key.id",
                "arn:aws:kms:ap-southeast-2:111122223333:alias/configd")), CTX).region());
        ConfigException ex = assertThrows(ConfigException.class, () -> AwsKmsConfig.parse(new MapConfig(Map.of(
                "configd.kms.aws.key.id", KEY_ARN, "configd.kms.aws.region", "us-east-1")), CTX));
        assertTrue(ex.getMessage().contains("eu-west-1") && ex.getMessage().contains("us-east-1"), ex.getMessage());
    }

    @Test
    void regionIsRequiredForAnAliasNameOrBareKeyId() {
        for (String id : new String[]{"alias/configd-root", "1234abcd-12ab-34cd-56ef-1234567890ab",
                "mrk-1234abcd12ab34cd56ef1234567890ab"}) {
            ConfigException ex = assertThrows(ConfigException.class,
                    () -> AwsKmsConfig.parse(new MapConfig(Map.of("configd.kms.aws.key.id", id)), CTX), id);
            assertTrue(ex.getMessage().contains("configd.kms.aws.region"), ex.getMessage());
        }
    }

    @Test
    void missingKeyIdFailsLoud() {
        ConfigException ex = assertThrows(ConfigException.class,
                () -> AwsKmsConfig.parse(new MapConfig(Map.of("configd.kms.aws.region", "eu-west-1")), CTX));
        assertTrue(ex.getMessage().contains("configd.kms.aws.key.id"), ex.getMessage());
    }

    @Test
    void malformedSettingsFailAtParseNotAtFirstRequest() {
        Map<String, Map.Entry<String, String>> bad = new LinkedHashMap<>();
        bad.put("key id with a space", Map.entry("configd.kms.aws.key.id", "alias/configd root"));
        bad.put("key id that is a path", Map.entry("configd.kms.aws.key.id", "../../etc/passwd"));
        bad.put("non-kms arn", Map.entry("configd.kms.aws.key.id", "arn:aws:s3:::bucket"));
        bad.put("uppercase region", Map.entry("configd.kms.aws.region", "EU-WEST-1"));
        bad.put("region with CRLF", Map.entry("configd.kms.aws.region", "eu-west-1\r\nX: 1"));
        bad.put("non-http endpoint", Map.entry("configd.kms.aws.endpoint", "file:///etc/passwd"));
        bad.put("endpoint with query", Map.entry("configd.kms.aws.endpoint", "https://kms.local?x=1"));
        bad.put("endpoint with space", Map.entry("configd.kms.aws.endpoint", "https://kms local"));
        bad.put("zero timeout", Map.entry("configd.kms.aws.timeout.ms", "0"));
        bad.put("huge timeout", Map.entry("configd.kms.aws.timeout.ms", Long.toString(Long.MAX_VALUE)));
        bad.put("non-numeric timeout", Map.entry("configd.kms.aws.timeout.ms", "5s"));
        bad.put("attempt above total", Map.entry("configd.kms.aws.attempt.timeout.ms", "999999"));
        bad.put("zero attempt", Map.entry("configd.kms.aws.attempt.timeout.ms", "0"));
        bad.put("aad with newline", Map.entry("configd.kms.aws.aad.context", "node-1\nforged"));
        bad.put("aad too long", Map.entry("configd.kms.aws.aad.context", "x".repeat(AwsKmsConfig.MAX_AAD_CONTEXT_CHARS + 1)));
        for (Map.Entry<String, Map.Entry<String, String>> c : bad.entrySet()) {
            Map<String, String> m = minimal();
            m.put(c.getValue().getKey(), c.getValue().getValue());
            assertThrows(ConfigException.class, () -> AwsKmsConfig.parse(new MapConfig(m), CTX), c.getKey());
        }
    }

    @Test
    void endpointWithEmbeddedCredentialsIsRefusedWithoutEchoingThem() {
        Map<String, String> m = minimal();
        m.put("configd.kms.aws.endpoint", "https://AKIAEXAMPLE:hunter2-secret@kms.internal");
        ConfigException ex = assertThrows(ConfigException.class, () -> AwsKmsConfig.parse(new MapConfig(m), CTX));
        assertFalse(ex.getMessage().contains("hunter2"), ex.getMessage());
    }

    @Test
    void plainHttpToANonLoopbackEndpointIsRefusedUnlessExplicitlyAllowed() {
        Map<String, String> m = minimal();
        m.put("configd.kms.aws.endpoint", "http://moto.internal:5000");
        ConfigException ex = assertThrows(ConfigException.class, () -> AwsKmsConfig.parse(new MapConfig(m), CTX));
        assertTrue(ex.getMessage().contains("configd.kms.aws.allow.insecure.http"), ex.getMessage());
        for (String yes : new String[]{"true", " true "}) {
            m.put("configd.kms.aws.allow.insecure.http", yes);
            assertTrue(AwsKmsConfig.parse(new MapConfig(m), CTX).allowInsecureHttp(), yes);
        }
        m.put("configd.kms.aws.allow.insecure.http", "false");
        assertThrows(ConfigException.class, () -> AwsKmsConfig.parse(new MapConfig(m), CTX));
    }

    @Test
    void allowInsecureHttpIsAStrictBoolean() {
        for (String garbage : new String[]{"yes", "1", "on", "t", "true!", ""}) {
            Map<String, String> m = minimal();
            m.put("configd.kms.aws.endpoint", "http://moto.internal:5000");
            m.put("configd.kms.aws.allow.insecure.http", garbage);
            assertThrows(ConfigException.class, () -> AwsKmsConfig.parse(new MapConfig(m), CTX), "'" + garbage + "'");
        }
    }

    @Test
    void plainHttpToALiteralLoopbackHostNeedsNoOptIn() {
        for (String ep : new String[]{"http://localhost:4566", "http://127.0.0.1:5000", "http://127.1.2.3",
                "http://[::1]:5000", "http://LOCALHOST:1"}) {
            Map<String, String> m = minimal();
            m.put("configd.kms.aws.endpoint", ep);
            assertFalse(AwsKmsConfig.parse(new MapConfig(m), CTX).allowInsecureHttp(), ep);
        }
        assertFalse(AwsKmsConfig.isLoopbackHost("localhost.evil.example"), "names are not resolved, only matched");
        assertFalse(AwsKmsConfig.isLoopbackHost("128.0.0.1"));
    }

    @Test
    void httpsEndpointNeedsNoOptIn() {
        Map<String, String> m = minimal();
        m.put("configd.kms.aws.endpoint", "https://kms.eu-west-1.amazonaws.com");
        assertFalse(AwsKmsConfig.parse(new MapConfig(m), CTX).allowInsecureHttp());
    }

    @Test
    void proxyIsOnlyEverTheOneConfigured() {
        Map<String, String> m = minimal();
        assertNull(AwsKmsConfig.parse(new MapConfig(m), CTX).proxy(), "no proxy unless proxy.url names one");
        m.put("configd.kms.aws.proxy.url", "http://egress.internal:3128");
        assertEquals(URI.create("http://egress.internal:3128"), AwsKmsConfig.parse(new MapConfig(m), CTX).proxy());
        for (String bad : new String[]{"https://egress.internal:3128", "http://egress.internal",
                "http://egress.internal:3128/path", "http://egress.internal:3128?x=1", "socks5://egress:1080",
                "egress.internal:3128"}) {
            m.put("configd.kms.aws.proxy.url", bad);
            assertThrows(ConfigException.class, () -> AwsKmsConfig.parse(new MapConfig(m), CTX), bad);
        }
    }

    @Test
    void credentialBearingUrlsAreNeverQuoted() {
        Map<String, Map.Entry<String, String>> cases = new LinkedHashMap<>();
        cases.put("proxy user-info", Map.entry("configd.kms.aws.proxy.url", "http://bob:hunter2-proxy@egress:3128"));
        cases.put("proxy with query", Map.entry("configd.kms.aws.proxy.url", "http://egress:3128/?token=hunter2-q"));
        cases.put("endpoint query", Map.entry("configd.kms.aws.endpoint",
                "https://kms.internal/?X-Amz-Signature=hunter2-sig"));
        cases.put("endpoint fragment", Map.entry("configd.kms.aws.endpoint", "https://kms.internal/#hunter2-frag"));
        for (Map.Entry<String, Map.Entry<String, String>> c : cases.entrySet()) {
            Map<String, String> m = minimal();
            m.put(c.getValue().getKey(), c.getValue().getValue());
            ConfigException ex = assertThrows(ConfigException.class,
                    () -> AwsKmsConfig.parse(new MapConfig(m), CTX), c.getKey());
            assertFalse(ex.getMessage().contains("hunter2"), c.getKey() + ": " + ex.getMessage());
        }
    }

    @Test
    void toStringShowsOnlyTheOriginOfConfiguredUrls() {
        Map<String, String> m = minimal();
        m.put("configd.kms.aws.endpoint", "https://vpce.internal:8443/some/base-path");
        m.put("configd.kms.aws.proxy.url", "http://egress.internal:3128");
        String s = AwsKmsConfig.parse(new MapConfig(m), CTX).toString();
        assertTrue(s.contains("endpoint=https://vpce.internal:8443,") && s.contains("proxy=http://egress.internal:3128"), s);
        assertFalse(s.contains("base-path"), s);
    }

    @Test
    void acceptsEveryKeyIdFormKmsAccepts() {
        for (String id : new String[]{KEY_ARN, "arn:aws:kms:eu-west-1:111122223333:alias/configd",
                "arn:aws-us-gov:kms:eu-west-1:111122223333:key/mrk-1234abcd12ab34cd56ef1234567890ab",
                "alias/configd_root-2", "1234abcd-12ab-34cd-56ef-1234567890ab"}) {
            Map<String, String> m = minimal();
            m.put("configd.kms.aws.key.id", id);
            assertEquals(id, AwsKmsConfig.parse(new MapConfig(m), CTX).keyId());
        }
    }

    @Test
    void toStringNamesEveryNonSecretSetting() {
        String s = AwsKmsConfig.parse(new MapConfig(minimal()), CTX).toString();
        assertTrue(s.contains("keyId=alias/configd-root") && s.contains("region=eu-west-1")
                && s.contains("aadContext=node-7") && s.contains("endpoint=<sdk default>"), s);
    }

    @Test
    void sameKeyToleratesOnlyAMultiRegionReplica() {
        String a = "arn:aws:kms:eu-west-1:111122223333:key/1234abcd-12ab-34cd-56ef-1234567890ab";
        String otherRegion = "arn:aws:kms:us-east-1:111122223333:key/1234abcd-12ab-34cd-56ef-1234567890ab";
        String otherAccount = "arn:aws:kms:eu-west-1:444455556666:key/1234abcd-12ab-34cd-56ef-1234567890ab";
        String mrk = "arn:aws:kms:eu-west-1:111122223333:key/mrk-1234abcd12ab34cd56ef1234567890ab";
        String mrkReplica = "arn:aws:kms:us-east-1:111122223333:key/mrk-1234abcd12ab34cd56ef1234567890ab";
        assertTrue(AwsKmsConfig.sameKey(a, a));
        assertFalse(AwsKmsConfig.sameKey(a, otherRegion), "a single-Region key id is not the same key elsewhere");
        assertFalse(AwsKmsConfig.sameKey(a, otherAccount));
        assertTrue(AwsKmsConfig.sameKey(mrk, mrkReplica), "a multi-Region replica unseals the primary's carrier");
        assertFalse(AwsKmsConfig.sameKey(a, "not-an-arn"));
    }

    @Test
    void namesKeyChecksWhatTheConfiguredIdPins() {
        String arn = KEY_ARN;
        AwsKmsConfig byArn = AwsKmsConfig.parse(new MapConfig(Map.of("configd.kms.aws.key.id", arn)), CTX);
        assertTrue(byArn.namesKey(arn));
        assertFalse(byArn.namesKey(arn.replace("1234abcd-", "9999abcd-")));
        Map<String, String> m = minimal();
        m.put("configd.kms.aws.key.id", "1234abcd-12ab-34cd-56ef-1234567890ab");
        AwsKmsConfig byId = AwsKmsConfig.parse(new MapConfig(m), CTX);
        assertTrue(byId.namesKey(arn));
        assertFalse(byId.namesKey(arn.replace("1234abcd-", "9999abcd-")));
        AwsKmsConfig byAlias = AwsKmsConfig.parse(new MapConfig(minimal()), CTX);
        assertTrue(byAlias.namesKey(arn), "an alias resolves server-side, so any key in the region is plausible");
        assertFalse(byAlias.namesKey(arn.replace("eu-west-1", "us-east-1")), "but never a key in another region");
    }
}
