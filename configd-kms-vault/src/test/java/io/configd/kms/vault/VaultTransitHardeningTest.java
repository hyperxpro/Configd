package io.configd.kms.vault;

import com.sun.net.httpserver.HttpServer;

import io.configd.common.kms.HostileHttpEndpoint;
import io.configd.common.kms.KeyId;
import io.configd.common.kms.KmsBootContext;
import io.configd.common.kms.KmsUnavailableException;
import io.configd.common.kms.RootKey;
import io.configd.common.kms.WrappedKey;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for the Vault provider's behaviour against hostile or broken servers: the end-to-end
 * deadline, secret-free failure messages when a proxy echoes the request, and fail-closed mapping of every
 * malformed response (no unchecked exception may escape to the boot path).
 */
class VaultTransitHardeningTest {

    private static final String MOUNT = "transit";
    private static final String KEY = "configd-root-kek";
    /** The timeout under test, used only where the deadline is the subject. */
    private static final long TIMEOUT_MS = 2000;
    /** Everywhere else: a cold first request on a contended 2-vCPU box can exceed a tight timeout. */
    private static final long BACKEND_TIMEOUT_MS = 10_000;
    /** Scheduling slack on a loaded 2-vCPU CI box; the pre-fix behaviour overran a 2 s timeout by 11 s. */
    private static final long SLACK_MS = 1000;
    private static final String TOKEN = "hvs.static-token-under-test-0004";

    private static Map<String, String> base(String address) {
        Map<String, String> m = new HashMap<>();
        m.put("configd.kms.vault.address", address);
        m.put("configd.kms.vault.transit.mount", MOUNT);
        m.put("configd.kms.vault.transit.key.name", KEY);
        m.put("configd.kms.vault.timeout.ms", Long.toString(BACKEND_TIMEOUT_MS));
        return m;
    }

    private static VaultTransitKmsProvider appRole(String address) {
        return appRole(address, BACKEND_TIMEOUT_MS);
    }

    private static VaultTransitKmsProvider appRole(String address, long timeoutMs) {
        Map<String, String> m = base(address);
        m.put("configd.kms.vault.timeout.ms", Long.toString(timeoutMs));
        m.put("configd.kms.vault.auth.approle.role.id", FakeVaultTransit.ROLE_ID);
        m.put("configd.kms.vault.auth.approle.secret.id", FakeVaultTransit.SECRET_ID);
        return new VaultTransitKmsProvider(VaultConfig.parse(new MapConfig(m), new KmsBootContext("node-A")));
    }

    private static VaultTransitKmsProvider tokenAuth(String address) {
        Map<String, String> m = base(address);
        m.put("configd.kms.vault.auth.method", "token");
        m.put("configd.kms.vault.auth.token", TOKEN);
        return new VaultTransitKmsProvider(VaultConfig.parse(new MapConfig(m), new KmsBootContext("node-A")));
    }

    private static WrappedKey carrier(VaultTransitKmsProvider p) {
        return new WrappedKey(p.currentKeyId(),
                "vault:v1:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
                        .getBytes(StandardCharsets.UTF_8), Map.of());
    }

    private static long elapsedMs(Executable op) {
        long t0 = System.nanoTime();
        assertThrows(KmsUnavailableException.class, op);
        return (System.nanoTime() - t0) / 1_000_000;
    }

    private static String render(Throwable t) {
        StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        return sw.toString();
    }

    // ---------------------------------------------------------------- the end-to-end deadline

    @Test
    void appRoleLoginAgainstADrippingBodyIsBoundedByTheTimeout() throws Exception {
        try (HostileHttpEndpoint drip = new HostileHttpEndpoint(HostileHttpEndpoint.Behavior.DRIP_BODY)) {
            VaultTransitKmsProvider p = appRole(drip.uri().toString(), TIMEOUT_MS);
            long ms = elapsedMs(() -> p.unwrap(carrier(p)));
            assertTrue(ms <= TIMEOUT_MS + SLACK_MS, "login against a dripping body took " + ms + " ms");
            KmsUnavailableException e = assertThrows(KmsUnavailableException.class, () -> p.unwrap(carrier(p)));
            assertTrue(e.getMessage().contains("did not complete within the " + TIMEOUT_MS + " ms"), e.getMessage());
            assertTrue(e.getMessage().contains(VaultTransitClient.LOGIN_PATH), e.getMessage());
        }
    }

    @Test
    void loginAndTransitCallShareOneDeadline() throws Exception {
        // Login succeeds slowly, then decrypt drips. One shared budget ends the unwrap near TIMEOUT_MS; a fresh
        // budget per request would take LOGIN_DELAY_MS + TIMEOUT_MS, which the bound below excludes.
        long loginDelayMs = 1500;
        assertTrue(TIMEOUT_MS + SLACK_MS < loginDelayMs + TIMEOUT_MS, "the bound must separate the two models");
        try (FakeVaultTransit vault = new FakeVaultTransit(MOUNT, KEY)) {
            WrappedKey wrapped = appRole(vault.baseUrl()).generateRootKey().wrapped();
            vault.delayOn(VaultTransitClient.LOGIN_PATH, loginDelayMs);
            vault.dripOn("/decrypt/");
            VaultTransitKmsProvider p = appRole(vault.baseUrl(), TIMEOUT_MS);
            long ms = elapsedMs(() -> p.unwrap(wrapped));
            assertTrue(ms <= TIMEOUT_MS + SLACK_MS, "slow login + dripping decrypt took " + ms
                    + " ms: login and the transit call must share one " + TIMEOUT_MS + " ms deadline");
        }
    }

    @Test
    void healthCheckAgainstADrippingBodyIsBounded() throws Exception {
        try (FakeVaultTransit vault = new FakeVaultTransit(MOUNT, KEY)) {
            vault.dripOn("/sys/health");
            VaultTransitKmsProvider p = appRole(vault.baseUrl(), TIMEOUT_MS);
            long ms = elapsedMs(p::healthCheck);
            assertTrue(ms <= TIMEOUT_MS + SLACK_MS, "dripping health probe took " + ms + " ms");
        }
    }

    // ---------------------------------------------------------------- no echoed secrets in messages

    @Test
    void echoedAppRoleSecretNeverReachesAnExceptionMessageOrCause() throws Exception {
        try (FakeVaultTransit vault = new FakeVaultTransit(MOUNT, KEY)) {
            vault.echoErrorsOn("/auth/approle/login");
            VaultTransitKmsProvider p = appRole(vault.baseUrl());
            for (Executable op : new Executable[]{p::generateRootKey, () -> p.unwrap(carrier(p))}) {
                KmsUnavailableException e = assertThrows(KmsUnavailableException.class, op);
                String all = render(e);
                assertFalse(all.contains(FakeVaultTransit.SECRET_ID), "echoed secret_id leaked:\n" + all);
                assertTrue(e.getMessage().contains("HTTP 500"), e.getMessage());
            }
        }
    }

    @Test
    void echoedPlaintextAndTokenNeverReachAnExceptionMessageOrCause() throws Exception {
        byte[] material = new byte[32];
        new java.security.SecureRandom().nextBytes(material);
        String plaintextB64 = Base64.getEncoder().encodeToString(material);
        try (FakeVaultTransit vault = new FakeVaultTransit(MOUNT, KEY)) {
            // An echoing proxy in front of transit/encrypt would reflect the root key being sealed.
            vault.echoErrorsOn("/encrypt/");
            VaultTransitKmsProvider p = appRole(vault.baseUrl());
            RootKey root = new RootKey(material, p.currentKeyId());
            String all = render(assertThrows(KmsUnavailableException.class, () -> p.wrap(root)));
            assertFalse(all.contains(plaintextB64), "echoed plaintext leaked:\n" + all);
            assertFalse(all.contains(FakeVaultTransit.CLIENT_TOKEN), "echoed X-Vault-Token leaked:\n" + all);
        }
        try (HostileHttpEndpoint echo = new HostileHttpEndpoint(HostileHttpEndpoint.Behavior.ECHO_TEXT_ERROR)) {
            VaultTransitKmsProvider p = tokenAuth(echo.uri().toString());
            RootKey root = new RootKey(material, p.currentKeyId());
            String all = render(assertThrows(KmsUnavailableException.class, () -> p.wrap(root)));
            assertFalse(all.contains(TOKEN), "echoed static token leaked:\n" + all);
            assertFalse(all.contains(plaintextB64), "echoed plaintext leaked:\n" + all);
        }
    }

    @Test
    void secretEchoedIntoTheStatusLineDoesNotLeakThroughTheTransportException() throws Exception {
        // The JDK quotes an invalid status line in its ProtocolException message, so a transport cause
        // must never be chained or quoted.
        try (HostileHttpEndpoint echo = new HostileHttpEndpoint(HostileHttpEndpoint.Behavior.ECHO_AS_STATUS_LINE)) {
            VaultTransitKmsProvider p = appRole(echo.uri().toString());
            String all = render(assertThrows(KmsUnavailableException.class, () -> p.unwrap(carrier(p))));
            assertFalse(all.contains(FakeVaultTransit.SECRET_ID), "status-line echo leaked:\n" + all);
        }
    }

    @Test
    void configAndProviderToStringRedactCredentials() {
        VaultTransitKmsProvider approle = appRole("http://127.0.0.1:1");
        VaultTransitKmsProvider token = tokenAuth("http://127.0.0.1:1");
        assertFalse(approle.toString().contains(FakeVaultTransit.SECRET_ID), approle.toString());
        assertTrue(approle.toString().contains("secretId=<redacted>"), approle.toString());
        assertFalse(token.toString().contains(TOKEN), token.toString());
        assertTrue(token.toString().contains("token=<redacted>"), token.toString());
    }

    // ---------------------------------------------------------------- hostile responses fail closed

    @Test
    void malformedResponsesFailClosedInsteadOfEscapingUnchecked() throws Exception {
        String deep = "[".repeat(5000) + "]".repeat(5000);
        String huge = "{\"pad\":\"" + "x".repeat(VaultTransitClient.MAX_RESPONSE_BYTES) + "\"}";
        Map<String, String[]> cases = new java.util.LinkedHashMap<>();
        // name -> {login body, decrypt body}
        cases.put("plaintext not base64", ok("{\"data\":{\"plaintext\":\"!!not-base64!!\"}}"));
        cases.put("empty plaintext", ok("{\"data\":{\"plaintext\":\"\"}}"));
        cases.put("odd-sized plaintext", ok("{\"data\":{\"plaintext\":\"AAAA\"}}"));
        cases.put("deeply nested JSON", ok(deep));
        cases.put("oversized body", ok(huge));
        cases.put("bad unicode escape", ok("{\"data\":{\"plaintext\":\"\\uZZZZ\"}}"));
        cases.put("login token with CRLF", new String[]{
                "{\"auth\":{\"client_token\":\"hvs.a\\r\\nX-Injected: 1\"}}", "{}"});
        cases.put("login without a token", new String[]{"{\"auth\":{}}", "{}"});
        cases.put("non-JSON 200", ok("<html>proxy page</html>"));
        for (Map.Entry<String, String[]> c : cases.entrySet()) {
            try (Scripted vault = new Scripted(c.getValue()[0], c.getValue()[1])) {
                VaultTransitKmsProvider p = appRole(vault.baseUrl());
                assertThrows(KmsUnavailableException.class, () -> p.unwrap(carrier(p)), c.getKey());
            }
        }
    }

    @Test
    void encryptReturningANonTransitCiphertextFailsClosedAtProvisionTime() throws Exception {
        try (Scripted vault = new Scripted(loginOk(), "{\"data\":{\"ciphertext\":\"plain-text-not-sealed\"}}")) {
            VaultTransitKmsProvider p = appRole(vault.baseUrl());
            assertThrows(KmsUnavailableException.class, p::generateRootKey,
                    "a carrier that is not a vault:vN: ciphertext must never be persisted");
        }
    }

    @Test
    void foreignOrMalformedCarrierIsRefusedWithoutAnyVaultRequest() throws Exception {
        try (FakeVaultTransit vault = new FakeVaultTransit(MOUNT, KEY)) {
            VaultTransitKmsProvider p = appRole(vault.baseUrl());
            WrappedKey foreign = new WrappedKey(new KeyId("aws-kms", "arn:aws:kms:eu-west-1:1:key/x", 1),
                    "vault:v1:AAAA".getBytes(StandardCharsets.UTF_8), Map.of());
            KmsUnavailableException e = assertThrows(KmsUnavailableException.class, () -> p.unwrap(foreign));
            assertTrue(e.getMessage().contains("'aws-kms'") && e.getMessage().contains("'vault-transit'"),
                    e.getMessage());
            WrappedKey notTransit = new WrappedKey(p.currentKeyId(),
                    "garbage\u0000bytes".getBytes(StandardCharsets.UTF_8), Map.of());
            assertThrows(KmsUnavailableException.class, () -> p.unwrap(notTransit));
            assertEquals(0, vault.requestCount(), "neither refusal may touch Vault");
        }
    }

    private static String loginOk() {
        return "{\"auth\":{\"client_token\":\"hvs.scripted\"}}";
    }

    private static String[] ok(String decryptBody) {
        return new String[]{loginOk(), decryptBody};
    }

    /** Answers login with one fixed body and every other POST with another. */
    private static final class Scripted implements AutoCloseable {
        private final HttpServer server;

        Scripted(String loginBody, String otherBody) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", ex -> {
                ex.getRequestBody().readAllBytes();
                byte[] body = (ex.getRequestURI().getPath().equals(VaultTransitClient.LOGIN_PATH) ? loginBody : otherBody)
                        .getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, body.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(body);
                }
            });
            server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
