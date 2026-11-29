package io.configd.kms.azure;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What only the real process environment can show, checked in a child JVM ({@link EnvironmentProbe}):
 * {@code AZURE_HTTP_LOG_DETAIL_LEVEL=body_and_headers} cannot make the provider log a wrap request,
 * {@code HTTPS_PROXY} is never used, and the managed-identity step of the production chain fetches its token from
 * the endpoint msal4j finds in {@code IDENTITY_ENDPOINT} / {@code IDENTITY_HEADER}.
 */
class AzureKeyVaultEnvironmentTest {

    private static final String KEY = "configd-root";

    private FakeKeyVault kv;
    private String kid;
    private ServerSocket proxyTrap;
    private final AtomicInteger trapped = new AtomicInteger();

    @BeforeEach
    void start() throws IOException {
        kv = new FakeKeyVault();
        kid = kv.createKey(KEY);
        proxyTrap = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().start(() -> {
            while (!proxyTrap.isClosed()) {
                try {
                    proxyTrap.accept().close();
                    trapped.incrementAndGet();
                } catch (IOException e) {
                    return;
                }
            }
        });
    }

    @AfterEach
    void stop() throws IOException {
        kv.close();
        proxyTrap.close();
    }

    private Map<String, String> hostileEnvironment() {
        String trap = "http://127.0.0.1:" + proxyTrap.getLocalPort();
        return Map.of("AZURE_HTTP_LOG_DETAIL_LEVEL", "body_and_headers", "AZURE_LOG_LEVEL", "verbose",
                "HTTPS_PROXY", trap, "https_proxy", trap, "HTTP_PROXY", trap, "http_proxy", trap,
                "AZURE_REQUEST_RETRY_COUNT", "50");
    }

    private static String run(Map<String, String> env, String... args) throws Exception {
        return run(List.of(), env, args);
    }

    private static String run(List<String> jvmArgs, Map<String, String> env, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-preview"));
        cmd.addAll(jvmArgs);
        cmd.addAll(List.of("-cp", System.getProperty("java.class.path"), EnvironmentProbe.class.getName()));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().keySet().removeIf(k -> k.startsWith("AZURE_") || k.startsWith("IDENTITY_")
                || k.startsWith("MSI_") || k.startsWith("IMDS_") || k.toLowerCase(java.util.Locale.ROOT).endsWith("_proxy"));
        pb.environment().putAll(env);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(180, TimeUnit.SECONDS), "probe hung:\n" + out);
        assertEquals(0, p.exitValue(), "probe failed:\n" + out);
        return out;
    }

    @Test
    void theLogDetailEnvironmentVariableCannotMakeTheProviderLogAWrapRequest() throws Exception {
        String bearer = "env-probe-bearer-" + HexFormat.of().formatHex(SecureRandom.getSeed(8));
        kv.accept(bearer);
        byte[] marker = new byte[32];
        new SecureRandom().nextBytes(marker);
        String b64 = Base64.getUrlEncoder().withoutPadding().encodeToString(marker);
        String out = run(hostileEnvironment(), "logging", kid, TestTls.get().caPem.toString(), bearer, b64);
        assertTrue(out.contains("LOGGING-DONE"), out);
        assertTrue(out.lines().anyMatch(l -> l.startsWith("LOG[sdk-default]") && l.contains(b64)),
                "control: with the SDK's default log options the environment variable logs the wrap body:\n" + out);
        assertTrue(out.lines().filter(l -> l.startsWith("LOG[provider]")).noneMatch(l -> l.contains(b64)),
                "the provider's pipeline must never log the wrap body:\n" + out);
        assertEquals(0, trapped.get(), "HTTPS_PROXY must never be used");
    }

    /**
     * {@code -Djdk.internal.httpclient.disableHostnameVerification} cannot weaken the provider's own client: it pins
     * hostname verification in its SSL parameters, which the JDK keeps whatever the switch says. A plain JDK client in
     * the same JVM, trusting the same certificate, connects to the impostor (the switch is really in force).
     */
    @Test
    void theHostnameVerificationSwitchCannotWeakenTheProvidersClient(@org.junit.jupiter.api.io.TempDir Path dir)
            throws Exception {
        TestTls wrongName = TestTls.forSan(dir, "dns:not-the-vault.invalid");
        AtomicInteger reached = new AtomicInteger();
        com.sun.net.httpserver.HttpsServer impostor = com.sun.net.httpserver.HttpsServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        impostor.setHttpsConfigurator(new com.sun.net.httpserver.HttpsConfigurator(wrongName.server));
        impostor.createContext("/", ex -> {
            reached.incrementAndGet();
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        impostor.start();
        try {
            String out = run(List.of("-Djdk.internal.httpclient.disableHostnameVerification"
                    + "=true"), Map.of(), "pin", "https://127.0.0.1:" + impostor.getAddress().getPort(),
                    wrongName.caPem.toString());
            assertTrue(out.contains("CONTROL-CONNECTED"), "control: the switch must be in force in the child:\n" + out);
            assertTrue(out.contains("PIN-REFUSED"), "the provider's client accepted a certificate for another host:\n"
                    + out);
            assertEquals(1, reached.get(), "only the control reached the impostor");
        } finally {
            impostor.stop(0);
        }
    }

    /**
     * The JDK reads its HttpClient switches once. A switch given at launch and cleared from the live properties
     * afterwards is still in force, so the provider must still refuse a non-loopback vault.
     */
    @Test
    void aSwitchClearedAfterLaunchStillRefusesTheProvider() throws Exception {
        String vault = "https://configd-prod.vault.azure.net/keys/configd-root";
        for (String property : List.of("jdk.internal.httpclient.disableHostnameVerification=true",
                "jdk.httpclient.HttpClient.log=headers")) {
            String name = property.substring(0, property.indexOf('='));
            String out = run(List.of("-D" + property), Map.of(), "guard", name, vault);
            assertTrue(out.contains("GUARD-REFUSED"), "-D" + property + " cleared after launch fooled the guard:\n"
                    + out);
        }
        String out = run(List.of(), Map.of(), "guard", "unset.property", vault);
        assertTrue(out.contains("GUARD-ACCEPTED"), "control: with no switch the config is accepted:\n" + out);
    }

    @Test
    void managedIdentityFromTheEnvironmentRoundTripsAndNoAmbientProxyIsUsed() throws Exception {
        String bearer = "managed-identity-bearer-" + HexFormat.of().formatHex(SecureRandom.getSeed(8));
        String header = "identity-header-" + HexFormat.of().formatHex(SecureRandom.getSeed(8));
        kv.accept(bearer);
        AtomicInteger issued = new AtomicInteger();
        HttpServer mi = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        mi.createContext("/msi/token", ex -> {
            boolean ok = header.equals(ex.getRequestHeaders().getFirst("X-IDENTITY-HEADER"));
            String query = String.valueOf(ex.getRequestURI().getQuery());
            byte[] body = (ok ? "{\"access_token\":\"" + bearer + "\",\"expires_on\":\""
                    + (System.currentTimeMillis() / 1000 + 3600) + "\",\"resource\":\"https://vault.azure.net\","
                    + "\"token_type\":\"Bearer\"}" : "{\"error\":\"bad header\"}").getBytes(StandardCharsets.UTF_8);
            if (ok && query.contains("resource=https")) {
                issued.incrementAndGet();
            }
            ex.sendResponseHeaders(ok ? 200 : 401, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        mi.start();
        try {
            Map<String, String> env = new java.util.HashMap<>(hostileEnvironment());
            env.put("IDENTITY_ENDPOINT", "http://127.0.0.1:" + mi.getAddress().getPort() + "/msi/token");
            env.put("IDENTITY_HEADER", header);
            String out = run(env, "roundtrip", kv.keyUrl(KEY), TestTls.get().caPem.toString());
            assertTrue(out.contains("ROUNDTRIP-OK"), out);
            assertTrue(issued.get() >= 1, "the token came from the App Service managed-identity endpoint");
            assertEquals(1, kv.calls("unwrapKey"), "Key Vault accepted the managed-identity token");
            assertEquals(0, trapped.get(), "HTTPS_PROXY must never be used");
            assertFalse(out.contains(bearer) || out.contains(header), "no token or identity header in any output:\n"
                    + out);
            assertTrue(out.contains("managed identity (App Service at http://127.0.0.1:"), out);
        } finally {
            mi.stop(0);
        }
    }
}
