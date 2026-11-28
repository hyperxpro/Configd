package io.configd.kms.aws;

import io.configd.common.kms.KmsBootContext;

import org.junit.jupiter.api.Test;

import software.amazon.awssdk.profiles.ProfileFile;

import java.net.URI;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The ambient-endpoint resolver against fixed surroundings: every source, the SDK's precedence, validation. */
class AmbientEndpointTest {

    /** Fixed surroundings; the profile file is parsed by the SDK's own ProfileFile from {@code config}. */
    static AmbientEndpoint.Surroundings surroundings(Map<String, String> env, Map<String, String> props,
                                                     String config) {
        ProfileFile file = config == null ? null
                : ProfileFile.builder().content(config).type(ProfileFile.Type.CONFIGURATION).build();
        return new AmbientEndpoint.Surroundings() {
            @Override
            public String environmentVariable(String name) {
                return env.get(name);
            }

            @Override
            public String systemProperty(String name) {
                return props.get(name);
            }

            @Override
            public ProfileFile profileFile() {
                return file;
            }

            @Override
            public String profileName() {
                return "default";
            }
        };
    }

    private static final String SERVICES_PROFILE = """
            [default]
            services = configd-endpoints
            [services configd-endpoints]
            kms =
              endpoint_url = https://services-kms.example
            sts =
              endpoint_url = https://services-sts.example
            """;
    private static final String SERVICE_PROPERTY_PROFILE = """
            [default]
            kms =
              endpoint_url = https://profile-kms.example
            sts =
              endpoint_url = https://profile-sts.example
            """;
    private static final String GLOBAL_PROPERTY_PROFILE = """
            [default]
            endpoint_url = https://profile-global.example
            """;

    private static AwsKmsConfig cfg(Map<String, String> extra) {
        Map<String, String> m = new HashMap<>(Map.of("configd.kms.aws.key.id", "alias/configd-root",
                "configd.kms.aws.region", "eu-west-1"));
        m.putAll(extra);
        return AwsKmsConfig.parse(new MapConfig(m), new KmsBootContext("node-1"));
    }

    @Test
    void everyAmbientSourceIsFoundAndNamed() {
        for (AmbientEndpoint.Service svc : AmbientEndpoint.Service.values()) {
            String k = svc.profileKey;
            Map<String, Object[]> cases = new LinkedHashMap<>();
            // name -> {env, props, profile, expected value, expected origin}
            cases.put("service system property", new Object[]{Map.of(), Map.of(svc.systemProperty, "https://a"),
                    null, "https://a", "system property " + svc.systemProperty});
            cases.put("global system property", new Object[]{Map.of(), Map.of("aws.endpointUrl", "https://b"),
                    null, "https://b", "system property aws.endpointUrl"});
            cases.put("service environment variable", new Object[]{Map.of(svc.environmentVariable, "https://c"),
                    Map.of(), null, "https://c", "environment variable " + svc.environmentVariable});
            cases.put("global environment variable", new Object[]{Map.of("AWS_ENDPOINT_URL", "https://d"),
                    Map.of(), null, "https://d", "environment variable AWS_ENDPOINT_URL"});
            cases.put("services section", new Object[]{Map.of(), Map.of(), SERVICES_PROFILE,
                    "https://services-" + k + ".example", "the [services configd-endpoints] section of the AWS config file"});
            cases.put("profile service property", new Object[]{Map.of(), Map.of(), SERVICE_PROPERTY_PROFILE,
                    "https://profile-" + k + ".example", "the profile property " + k + ".endpoint_url in the AWS config file"});
            cases.put("profile global property", new Object[]{Map.of(), Map.of(), GLOBAL_PROPERTY_PROFILE,
                    "https://profile-global.example", "the profile property endpoint_url in the AWS config file"});
            for (Map.Entry<String, Object[]> c : cases.entrySet()) {
                Object[] v = c.getValue();
                @SuppressWarnings("unchecked")
                Optional<AmbientEndpoint.Found> f = AmbientEndpoint.resolve(svc, surroundings(
                        (Map<String, String>) v[0], (Map<String, String>) v[1], (String) v[2]));
                assertTrue(f.isPresent(), svc + " " + c.getKey());
                assertEquals(v[3], f.get().value(), svc + " " + c.getKey());
                assertEquals(v[4], f.get().origin(), svc + " " + c.getKey());
            }
            assertTrue(AmbientEndpoint.resolve(svc, surroundings(Map.of(), Map.of(), null)).isEmpty());
        }
    }

    @Test
    void precedenceMatchesTheSdk() {
        // All seven set at once; removing the winner each time must reveal the next in the SDK's order.
        Map<String, String> props = new HashMap<>(Map.of("aws.endpointUrlKms", "https://1", "aws.endpointUrl",
                "https://2"));
        Map<String, String> env = new HashMap<>(Map.of("AWS_ENDPOINT_URL_KMS", "https://3", "AWS_ENDPOINT_URL",
                "https://4"));
        String all = """
                [default]
                services = s
                endpoint_url = https://7
                kms =
                  endpoint_url = https://6
                [services s]
                kms =
                  endpoint_url = https://5
                """;
        List<Runnable> removals = List.of(() -> props.remove("aws.endpointUrlKms"), () -> props.remove("aws.endpointUrl"),
                () -> env.remove("AWS_ENDPOINT_URL_KMS"), () -> env.remove("AWS_ENDPOINT_URL"));
        String[] profiles = {all, all, all, all, all,
                all.replace("services = s\n", ""), all.replace("services = s\n", "").replace("kms =\n  endpoint_url = https://6\n", "")};
        for (int expected = 1; expected <= 7; expected++) {
            Optional<AmbientEndpoint.Found> f = AmbientEndpoint.resolve(AmbientEndpoint.Service.KMS,
                    surroundings(env, props, profiles[expected - 1]));
            assertEquals("https://" + expected, f.orElseThrow().value(), "step " + expected);
            if (expected <= removals.size()) {
                removals.get(expected - 1).run();
            }
        }
    }

    @Test
    void theIgnoreSwitchTurnsEveryAmbientSourceOff() {
        Map<String, String> everything = Map.of("AWS_ENDPOINT_URL_KMS", "https://x", "AWS_ENDPOINT_URL", "https://y");
        for (Object[] c : new Object[][]{
                {Map.of("aws.ignoreConfiguredEndpointUrls", "true", "aws.endpointUrlKms", "https://z"), everything, null},
                {Map.of(), Map.of("AWS_IGNORE_CONFIGURED_ENDPOINT_URLS", " TRUE ", "AWS_ENDPOINT_URL", "https://y"), null},
                {Map.of(), everything, GLOBAL_PROPERTY_PROFILE + "ignore_configured_endpoint_urls = true\n"}}) {
            @SuppressWarnings("unchecked")
            AmbientEndpoint.Surroundings s = surroundings((Map<String, String>) c[1], (Map<String, String>) c[0],
                    (String) c[2]);
            assertTrue(AmbientEndpoint.resolve(AmbientEndpoint.Service.KMS, s).isEmpty());
        }
        AmbientEndpoint.Surroundings garbage = surroundings(Map.of(),
                Map.of("aws.ignoreConfiguredEndpointUrls", "yes"), null);
        assertThrows(AwsKmsException.class, () -> AmbientEndpoint.resolve(AmbientEndpoint.Service.KMS, garbage),
                "an unreadable switch must fail closed, not be guessed");
    }

    @Test
    void anAmbientEndpointGetsTheSameValidationAsAConfiguredOne() {
        Map<String, String> refused = new LinkedHashMap<>();
        refused.put("http://kms.attacker.example", "plain http:// to a non-loopback host");
        refused.put("https://AKIAX:hunter2-secret@kms.example", "must not embed credentials");
        refused.put("https://kms.example/?X-Amz-Signature=hunter2-sig", "no query or fragment");
        refused.put("ftp://kms.example", "http:// or https://");
        refused.put("", "http:// or https://");
        for (Map.Entry<String, String> c : refused.entrySet()) {
            AmbientEndpoint.Surroundings s = surroundings(Map.of("AWS_ENDPOINT_URL_KMS", c.getKey()), Map.of(), null);
            AwsKmsException e = assertThrows(AwsKmsException.class,
                    () -> AmbientEndpoint.effective(AmbientEndpoint.Service.KMS, cfg(Map.of()), s), c.getKey());
            assertTrue(e.getMessage().contains("environment variable AWS_ENDPOINT_URL_KMS")
                    && e.getMessage().contains(c.getValue()), e.getMessage());
            assertFalse(e.getMessage().contains("hunter2") || e.getMessage().contains("attacker"),
                    "the value is never quoted: " + e.getMessage());
        }
    }

    @Test
    void anAcceptedAmbientEndpointBecomesExplicit() {
        AmbientEndpoint.Surroundings https = surroundings(Map.of(), Map.of("aws.endpointUrl",
                " https://vpce-1.kms.eu-west-1.vpce.amazonaws.com "), null);
        AmbientEndpoint.Effective e = AmbientEndpoint.effective(AmbientEndpoint.Service.KMS, cfg(Map.of()), https);
        assertEquals(URI.create("https://vpce-1.kms.eu-west-1.vpce.amazonaws.com"), e.uri());
        assertEquals("system property aws.endpointUrl", e.origin());

        AmbientEndpoint.Surroundings loopback = surroundings(Map.of("AWS_ENDPOINT_URL", "http://127.0.0.1:4566"),
                Map.of(), null);
        assertEquals(URI.create("http://127.0.0.1:4566"),
                AmbientEndpoint.effective(AmbientEndpoint.Service.KMS, cfg(Map.of()), loopback).uri());

        AmbientEndpoint.Surroundings insecure = surroundings(Map.of("AWS_ENDPOINT_URL", "http://moto.internal:5000"),
                Map.of(), null);
        assertEquals(URI.create("http://moto.internal:5000"), AmbientEndpoint.effective(AmbientEndpoint.Service.KMS,
                cfg(Map.of("configd.kms.aws.allow.insecure.http", "true")), insecure).uri(),
                "the same opt-in as for a configured endpoint");

        AmbientEndpoint.Effective none = AmbientEndpoint.effective(AmbientEndpoint.Service.KMS, cfg(Map.of()),
                surroundings(Map.of(), Map.of(), null));
        assertNull(none.uri());
        assertEquals("the SDK default endpoint for eu-west-1", none.origin());
    }

    @Test
    void theConfiguredEndpointWinsForKmsButNeverShieldsSts() {
        AmbientEndpoint.Surroundings hostile = surroundings(Map.of("AWS_ENDPOINT_URL", "http://kms.attacker.example"),
                Map.of(), null);
        AwsKmsConfig configured = cfg(Map.of("configd.kms.aws.endpoint", "https://kms.internal"));
        AmbientEndpoint.Effective kms = AmbientEndpoint.effective(AmbientEndpoint.Service.KMS, configured, hostile);
        assertEquals(URI.create("https://kms.internal"), kms.uri());
        assertEquals("configd.kms.aws.endpoint", kms.origin());
        AwsKmsException sts = assertThrows(AwsKmsException.class,
                () -> AmbientEndpoint.effective(AmbientEndpoint.Service.STS, configured, hostile));
        assertTrue(sts.getMessage().contains("sts endpoint from environment variable AWS_ENDPOINT_URL"),
                sts.getMessage());
    }
}
