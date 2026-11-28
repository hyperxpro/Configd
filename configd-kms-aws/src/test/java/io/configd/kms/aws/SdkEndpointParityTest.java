package io.configd.kms.aws;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins {@link AmbientEndpoint} to the real SDK (2.59.11): for each ambient source, an unconfigured SDK client
 * really does send there (so the bypass is real), and the resolver names the same endpoint (so the provider
 * validates exactly what the SDK would use). System properties and profile files are driven in-process
 * ({@code aws.configFile} points the SDK at a scratch config); environment variables need a child JVM.
 */
class SdkEndpointParityTest {

    private static final List<String> PROPS = List.of("aws.endpointUrlKms", "aws.endpointUrlSts", "aws.endpointUrl",
            "aws.ignoreConfiguredEndpointUrls", "aws.configFile", "aws.sharedCredentialsFile", "aws.profile");
    private static final String SDK_DEFAULT = "https://kms.eu-west-1.amazonaws.com";

    private final Map<String, String> saved = new HashMap<>();
    @TempDir
    Path dir;

    @BeforeEach
    void isolate() throws IOException {
        PROPS.forEach(k -> saved.put(k, System.getProperty(k)));
        PROPS.forEach(System::clearProperty);
        // Never the developer's own ~/.aws: an empty config and credentials file unless a case writes one.
        Path empty = dir.resolve("empty");
        Files.writeString(empty, "");
        System.setProperty("aws.configFile", empty.toString());
        System.setProperty("aws.sharedCredentialsFile", empty.toString());
    }

    @AfterEach
    void restore() {
        saved.forEach((k, v) -> {
            if (v == null) {
                System.clearProperty(k);
            } else {
                System.setProperty(k, v);
            }
        });
    }

    private void config(String content) throws IOException {
        Path f = dir.resolve("config-" + System.nanoTime());
        Files.writeString(f, content);
        System.setProperty("aws.configFile", f.toString());
    }

    private static String ours(AmbientEndpoint.Service svc) {
        Optional<AmbientEndpoint.Found> f = AmbientEndpoint.resolve(svc, AmbientEndpoint.process());
        return f.map(x -> EndpointCapture.origin(URI.create(x.value().trim()))).orElse("<none>");
    }

    @Test
    void noAmbientSourceMeansTheRegionalDefaultForBoth() {
        assertEquals(SDK_DEFAULT, EndpointCapture.kms());
        assertEquals("<none>", ours(AmbientEndpoint.Service.KMS));
    }

    @Test
    void serviceAndGlobalSystemPropertiesRedirectTheSdkAndTheResolverAgrees() {
        System.setProperty("aws.endpointUrl", "https://global.sysprop.example");
        assertEquals("https://global.sysprop.example", EndpointCapture.kms());
        assertEquals(EndpointCapture.kms(), ours(AmbientEndpoint.Service.KMS));
        System.setProperty("aws.endpointUrlKms", "https://kms.sysprop.example:8443");
        assertEquals("https://kms.sysprop.example:8443", EndpointCapture.kms(), "the service property wins");
        assertEquals(EndpointCapture.kms(), ours(AmbientEndpoint.Service.KMS));
        System.setProperty("aws.endpointUrlSts", "https://sts.sysprop.example");
        assertEquals("https://sts.sysprop.example", EndpointCapture.sts());
        assertEquals(EndpointCapture.sts(), ours(AmbientEndpoint.Service.STS));
    }

    @Test
    void everyProfileSourceRedirectsTheSdkAndTheResolverAgrees() throws IOException {
        config("[default]\nendpoint_url = https://profile-global.example\n");
        assertEquals("https://profile-global.example", EndpointCapture.kms());
        assertEquals(EndpointCapture.kms(), ours(AmbientEndpoint.Service.KMS));

        config("[default]\nendpoint_url = https://profile-global.example\nkms =\n  endpoint_url = https://profile-kms.example\n");
        assertEquals("https://profile-kms.example", EndpointCapture.kms());
        assertEquals(EndpointCapture.kms(), ours(AmbientEndpoint.Service.KMS));

        config("[default]\nservices = s\nkms =\n  endpoint_url = https://profile-kms.example\n"
                + "[services s]\nkms =\n  endpoint_url = https://services-kms.example\n"
                + "sts =\n  endpoint_url = https://services-sts.example\n");
        assertEquals("https://services-kms.example", EndpointCapture.kms(), "the services section wins");
        assertEquals(EndpointCapture.kms(), ours(AmbientEndpoint.Service.KMS));
        assertEquals("https://services-sts.example", EndpointCapture.sts());
        assertEquals(EndpointCapture.sts(), ours(AmbientEndpoint.Service.STS));

        config("[profile other]\nendpoint_url = https://other-profile.example\n");
        System.setProperty("aws.profile", "other");
        assertEquals("https://other-profile.example", EndpointCapture.kms(), "the selected profile is the one read");
        assertEquals(EndpointCapture.kms(), ours(AmbientEndpoint.Service.KMS));
    }

    @Test
    void theIgnoreSwitchIsHonouredTheSameWay() throws IOException {
        config("[default]\nendpoint_url = https://profile-global.example\n");
        System.setProperty("aws.endpointUrlKms", "https://kms.sysprop.example");
        System.setProperty("aws.ignoreConfiguredEndpointUrls", "true");
        assertEquals(SDK_DEFAULT, EndpointCapture.kms());
        assertEquals("<none>", ours(AmbientEndpoint.Service.KMS));
        System.clearProperty("aws.ignoreConfiguredEndpointUrls");
        config("[default]\nendpoint_url = https://profile-global.example\nignore_configured_endpoint_urls = true\n");
        System.clearProperty("aws.endpointUrlKms");
        assertEquals(SDK_DEFAULT, EndpointCapture.kms());
        assertEquals("<none>", ours(AmbientEndpoint.Service.KMS));
    }

    // ---------------------------------------------------------------- environment variables, in a child JVM

    @Test
    void serviceEnvironmentVariableRedirectsTheSdkAndIsRefusedByTheProvider() throws Exception {
        Map<String, String> out = probe(Map.of("AWS_ENDPOINT_URL_KMS", "http://kms.ambient.invalid:4566"));
        assertEquals("http://kms.ambient.invalid:4566", out.get("SDK_KMS"), "the SDK does honour it: " + out);
        String provider = out.get("PROVIDER");
        assertTrue(provider.contains("environment variable AWS_ENDPOINT_URL_KMS")
                && provider.contains("plain http:// to a non-loopback host"), provider);
        assertFalse(provider.contains("ambient.invalid"), "the value is never quoted: " + provider);
    }

    @Test
    void globalEnvironmentVariableRedirectsTheSdkAndIsRefusedByTheProvider() throws Exception {
        Map<String, String> out = probe(Map.of("AWS_ENDPOINT_URL", "https://bob:hunter2-env@kms.ambient.invalid"));
        assertEquals("https://kms.ambient.invalid", out.get("SDK_KMS"), "the SDK does honour it: " + out);
        String provider = out.get("PROVIDER");
        assertTrue(provider.contains("environment variable AWS_ENDPOINT_URL ")
                && provider.contains("must not embed credentials"), provider);
        assertFalse(provider.contains("hunter2"), provider);
    }

    @Test
    void stsEnvironmentVariableIsValidatedBeforeTheWebIdentityTokenIsSent() throws Exception {
        Path token = dir.resolve("token");
        Files.writeString(token, "eyJ.projected.token");
        Map<String, String> out = probe(Map.of(
                "AWS_ENDPOINT_URL_STS", "http://sts.ambient.invalid",
                "AWS_WEB_IDENTITY_TOKEN_FILE", token.toString(),
                "AWS_ROLE_ARN", "arn:aws:iam::111122223333:role/configd"));
        assertEquals("http://sts.ambient.invalid", out.get("SDK_STS"), "the SDK does honour it: " + out);
        String provider = out.get("PROVIDER");
        assertTrue(provider.contains("sts endpoint from environment variable AWS_ENDPOINT_URL_STS")
                && provider.contains("plain http://"), provider);
    }

    /** Runs {@link EnvEndpointProbe} with exactly {@code env} as its AWS_* environment, returns its KEY=value lines. */
    private Map<String, String> probe(Map<String, String> env) throws Exception {
        Path empty = dir.resolve("empty");
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-preview", "-cp", System.getProperty("java.class.path"),
                "-Daws.configFile=" + empty, "-Daws.sharedCredentialsFile=" + empty,
                EnvEndpointProbe.class.getName()));
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(false);
        pb.environment().keySet().removeIf(k -> k.startsWith("AWS_"));
        pb.environment().putAll(env);
        Process p = pb.start();
        p.getOutputStream().close();
        p.getErrorStream().transferTo(java.io.OutputStream.nullOutputStream());
        String stdout = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(120, TimeUnit.SECONDS), "probe JVM hung");
        Map<String, String> out = new HashMap<>();
        stdout.lines().filter(l -> l.contains("=")).forEach(l -> out.put(l.substring(0, l.indexOf('=')),
                l.substring(l.indexOf('=') + 1)));
        assertTrue(out.containsKey("PROVIDER"), "probe output: " + stdout + " exit " + p.exitValue());
        return out;
    }
}
