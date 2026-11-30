package io.configd.kms.azure;

import com.azure.core.credential.AccessToken;
import com.azure.core.credential.TokenCredential;
import com.azure.core.credential.TokenRequestContext;
import com.azure.core.exception.ClientAuthenticationException;

import io.configd.common.kms.HostileHttpEndpoint;
import io.configd.common.kms.KeyId;
import io.configd.common.kms.KmsProvider;
import io.configd.common.kms.KmsUnavailableException;
import io.configd.common.kms.WrappedKey;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import reactor.core.publisher.Mono;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Azure Key Vault provider against hostile or broken endpoints: the hard end-to-end deadline (token
 * acquisition and retries included), secret-free failures and logs when an endpoint echoes the request, the
 * allowlisted error mapping, no ambient proxy, exact-version handling, and fail-closed handling of every malformed
 * response or carrier.
 */
class AzureKeyVaultHardeningTest {

    private static final String KEY = AzureKeyVaultProviderContractTest.KEY;
    private static final String BEARER = AzureKeyVaultProviderContractTest.BEARER;
    private static final long TIMEOUT_MS = 2000;
    private static final long BACKEND_TIMEOUT_MS = 30_000;
    private static final long SLACK_MS = 1500;

    private FakeKeyVault kv;
    private String currentKid;
    private final List<AutoCloseable> closeables = new ArrayList<>();

    /**
     * The timed cases measure the operation deadline, which starts after the client is built. The SDK warm-up that
     * precedes it runs once per JVM and can take tens of seconds on a starved box, so it happens here, untimed.
     */
    @BeforeAll
    static void warmTheSdk() throws Exception {
        try (FakeKeyVault warm = new FakeKeyVault()) {
            warm.createKey(KEY);
            warm.accept(BEARER);
            try (KmsProvider p = Providers.withBearer(Providers.settings(warm, KEY, "warm",
                    Duration.ofMillis(BACKEND_TIMEOUT_MS * 4)), BEARER)) {
                p.unwrap(p.generateRootKey().wrapped());
            }
        }
    }

    @BeforeEach
    void start() throws IOException {
        kv = new FakeKeyVault();
        currentKid = kv.createKey(KEY);
        kv.accept(BEARER);
    }

    @AfterEach
    void stop() throws Exception {
        kv.close();
        for (AutoCloseable c : closeables) {
            c.close();
        }
    }

    /**
     * An unversioned {@code keyId} lists every version the fake holds for that key, as the operator who created them
     * would; a key the fake does not hold (a relay to a hostile endpoint) gets a placeholder version.
     */
    private Map<String, String> settings(String keyId, long timeoutMs) {
        Map<String, String> m = Providers.settings(keyId, "node-A", Duration.ofMillis(timeoutMs));
        KeyVaultKeyId id = KeyVaultKeyId.parse(keyId);
        if (!id.versioned()) {
            m.put(Providers.P + "key.versions", kv != null && kv.holds(id.name()) ? kv.versions(id.name())
                    : Providers.SOME_VERSION);
        }
        return m;
    }

    private AzureKeyVaultProvider provider() {
        return Providers.withBearer(settings(kv.keyUrl(KEY), BACKEND_TIMEOUT_MS), BEARER);
    }

    private AzureKeyVaultProvider providerAt(URI upstream, long timeoutMs) throws IOException {
        TlsRelay relay = new TlsRelay(upstream);
        closeables.add(relay);
        return Providers.withBearer(settings(relay.uri() + "/keys/" + KEY, timeoutMs), BEARER);
    }

    private static String render(Throwable t) {
        StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        return sw.toString();
    }

    private static long elapsedMs(Executable op) {
        long t0 = System.nanoTime();
        assertThrows(KmsUnavailableException.class, op);
        return (System.nanoTime() - t0) / 1_000_000;
    }

    // ------------------------------------------------------------------ deadline

    @Test
    void dripBodyIsCutAtTheDeadline() throws Exception {
        try (HostileHttpEndpoint drip = new HostileHttpEndpoint(HostileHttpEndpoint.Behavior.DRIP_BODY)) {
            AzureKeyVaultProvider p = providerAt(drip.uri(), TIMEOUT_MS);
            long ms = elapsedMs(p::generateRootKey);
            assertTrue(ms <= TIMEOUT_MS + SLACK_MS, "took " + ms + " ms");
            String msg = assertThrows(KmsUnavailableException.class, p::generateRootKey).getMessage();
            assertTrue(msg.contains("operation deadline") || msg.contains("timed out"), msg);
        }
    }

    @Test
    void retriesShareOneDeadline() {
        // The retry schedule (two retries, 5 s apart as Retry-After asks) outlasts the deadline: the first retry
        // lands inside it even when a starved box spends seconds getting the first attempt out, and the deadline
        // cuts the second.
        long deadlineMs = 10_000;
        kv.script("getKey", new FakeKeyVault.Scripted(503, FakeKeyVault.error("ServiceUnavailable", "busy"),
                Map.of("Retry-After", "5")));
        AzureKeyVaultProvider p = Providers.withBearer(settings(kv.keyUrl(KEY), deadlineMs), BEARER);
        long ms = elapsedMs(p::generateRootKey);
        assertTrue(ms <= deadlineMs + SLACK_MS, "retries must stay inside the one deadline, took " + ms + " ms");
        assertTrue(kv.calls("getKey") >= 2, "the 503 was retried: " + kv.calls("getKey"));
    }

    @Test
    void tokenAcquisitionThatNeverReturnsIsBoundedToo() {
        CountDownLatch never = new CountDownLatch(1);
        TokenCredential hanging = new TokenCredential() {
            @Override
            public Mono<AccessToken> getToken(TokenRequestContext request) {
                return Mono.fromSupplier(() -> getTokenSync(request));
            }

            @Override
            public AccessToken getTokenSync(TokenRequestContext request) {
                try {
                    never.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new IllegalStateException("interrupted");
            }
        };
        AzureKeyVaultProvider p = Providers.withCredential(settings(kv.keyUrl(KEY), TIMEOUT_MS), hanging);
        long ms = elapsedMs(p::generateRootKey);
        assertTrue(ms <= TIMEOUT_MS + SLACK_MS, "a stalled token endpoint must not hold boot: " + ms + " ms");
    }

    @Test
    void anAbandonedOperationSendsNothingAfterItsDeadline() throws Exception {
        try (HostileHttpEndpoint silent = new HostileHttpEndpoint(HostileHttpEndpoint.Behavior.SILENT)) {
            AzureKeyVaultProvider p = providerAt(silent.uri(), TIMEOUT_MS);
            assertThrows(KmsUnavailableException.class, p::generateRootKey);
            int atDeadline = silent.connections();
            Thread.sleep(2500);
            assertEquals(atDeadline, silent.connections(), "no retry may reach the network after the deadline");
        }
    }

    // ------------------------------------------------------------------ credentials

    @Test
    void credentialFailureSaysSoWithoutQuotingTheIdentityLibrary() {
        String quoted = "AADSTS7000215-quoted-response-with-assertion-material-xyz";
        TokenCredential failing = new TokenCredential() {
            @Override
            public Mono<AccessToken> getToken(TokenRequestContext request) {
                return Mono.error(new ClientAuthenticationException(quoted, null));
            }

            @Override
            public AccessToken getTokenSync(TokenRequestContext request) {
                throw new ClientAuthenticationException(quoted, null);
            }
        };
        AzureKeyVaultProvider p = Providers.withCredential(settings(kv.keyUrl(KEY), BACKEND_TIMEOUT_MS), failing);
        KmsUnavailableException e = assertThrows(KmsUnavailableException.class, p::generateRootKey);
        assertTrue(e.getMessage().contains("could not acquire an Entra ID access token"), e.getMessage());
        assertTrue(e.getMessage().contains(ClientAuthenticationException.class.getName()), e.getMessage());
        assertFalse(render(e).contains(quoted), render(e));
        assertEquals(0, kv.calls("getKey"), "no authenticated request without a token");
    }

    @Test
    void anUnknownBearerIsACredentialFailure() {
        AzureKeyVaultProvider p = Providers.withBearer(settings(kv.keyUrl(KEY), BACKEND_TIMEOUT_MS), "unknown-bearer-x1");
        String msg = assertThrows(KmsUnavailableException.class, p::generateRootKey).getMessage();
        assertTrue(msg.contains("HTTP 401 Unauthorized") && msg.contains("credentials"), msg);
    }

    @Test
    void theChallengeNeverSteersTheTenant() throws Exception {
        List<String> tenants = new CopyOnWriteArrayList<>();
        TokenCredential recording = new Providers.StaticBearer(BEARER);
        TokenCredential spy = new TokenCredential() {
            @Override
            public Mono<AccessToken> getToken(TokenRequestContext request) {
                tenants.add(String.valueOf(request.getTenantId()));
                return recording.getToken(request);
            }

            @Override
            public AccessToken getTokenSync(TokenRequestContext request) {
                tenants.add(String.valueOf(request.getTenantId()));
                return recording.getTokenSync(request);
            }
        };
        try (KmsProvider p = Providers.withCredential(settings(kv.keyUrl(KEY), BACKEND_TIMEOUT_MS), spy)) {
            p.generateRootKey();
        }
        assertFalse(tenants.isEmpty());
        assertTrue(tenants.stream().allMatch("null"::equals),
                "the fake's challenge names tenant " + FakeKeyVault.TENANT + "; the provider must drop it: " + tenants);
    }

    @Test
    void theRequestBodyIsNeverSentBeforeTheChallengeAndTheVersionIsPinned() throws Exception {
        try (KmsProvider p = provider()) {
            p.unwrap(p.generateRootKey().wrapped());
        }
        assertEquals(0, kv.bodiesWithoutToken(), "the SDK stashes the body until Key Vault has authenticated");
        assertTrue(kv.apiVersions().stream().allMatch("7.6"::equals), kv.apiVersions().toString());
    }

    @Test
    void aChallengeForAnotherResourceFailsClosedWhenVerificationIsOn() {
        Map<String, String> m = settings(kv.keyUrl(KEY), BACKEND_TIMEOUT_MS);
        m.put(AzureKeyVaultConfig.PREFIX + "challenge.resource.verification", "true");
        kv.challengeResource("https://vault.azure.net");
        AzureKeyVaultProvider p = Providers.withBearer(m, BEARER);
        assertThrows(KmsUnavailableException.class, p::generateRootKey);
        assertEquals(0, kv.calls("getKey"), "no token may be sent to a vault whose challenge names another domain");
    }

    // ------------------------------------------------------------------ error mapping

    @Test
    void everyStatusGetsAnActionableExplanationAndKnownCodes() {
        Map<Integer, String[]> cases = Map.of(
                403, new String[]{"{\"error\":{\"code\":\"Forbidden\",\"message\":\"m\",\"innererror\":"
                        + "{\"code\":\"ForbiddenByRbac\"}}}", "Forbidden/ForbiddenByRbac", "denied keys/get to this identity: it needs keys read, wrap, unwrap and sign on the key"},
                404, new String[]{FakeKeyVault.error("KeyNotFound", "m"), "KeyNotFound", "no such key"},
                400, new String[]{FakeKeyVault.error("BadParameter", "m"), "BadParameter", "RSA key"},
                429, new String[]{FakeKeyVault.error("Throttled", "m"), "Throttled", "throttling"},
                409, new String[]{FakeKeyVault.error("Conflict", "m"), "Conflict", "conflict"});
        cases.forEach((status, c) -> {
            kv.script("getKey", new FakeKeyVault.Scripted(status, c[0],
                    Map.of("x-ms-request-id", "0f8fad5b-d9cb-469f-a165-70867728950e")));
            String msg = assertThrows(KmsUnavailableException.class, provider()::generateRootKey).getMessage();
            assertTrue(msg.contains("HTTP " + status + " " + c[1]), msg);
            assertTrue(msg.contains(c[2]), msg);
            assertTrue(msg.contains("request id 0f8fad5b-d9cb-469f-a165-70867728950e"), msg);
        });
    }

    @Test
    void anErrorCodeOrRequestIdThatEchoesIsWithheld() {
        String echoed = "ZWNob2VkLXJlcXVlc3QtbWF0ZXJpYWw";
        kv.script("getKey", new FakeKeyVault.Scripted(400, FakeKeyVault.error(echoed, echoed),
                Map.of("x-ms-request-id", echoed)));
        KmsUnavailableException e = assertThrows(KmsUnavailableException.class, provider()::generateRootKey);
        assertTrue(e.getMessage().contains("unrecognised error code (withheld)"), e.getMessage());
        assertFalse(render(e).contains(echoed), render(e));
    }

    // ------------------------------------------------------------------ echo, logs

    @Test
    void anAuthenticatedEchoLeaksNoKeyNoSecretAndNoBearerToAMessageACauseOrALog() throws Exception {
        RecordingRandom rng = new RecordingRandom();
        KmsProvider.Provisioned prov;
        try (KmsProvider p = provider()) {
            prov = p.generateRootKey();
        }
        kv.echoAfterAuth("wrapKey");
        kv.echoAfterAuth("unwrapKey");
        AzureKeyVaultProvider echoing = new AzureKeyVaultProvider(
                Providers.config(settings(kv.keyUrl(KEY), BACKEND_TIMEOUT_MS)), http -> new Providers.StaticBearer(BEARER),
                rng);
        List<String> logged = new CopyOnWriteArrayList<>();
        Logger root = Logger.getLogger("");
        Level before = root.getLevel();
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord r) {
                logged.add(r.getLoggerName() + " " + r.getMessage() + " " + java.util.Arrays.toString(r.getParameters())
                        + (r.getThrown() == null ? "" : " " + render(r.getThrown())));
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        capture.setLevel(Level.ALL);
        root.addHandler(capture);
        root.setLevel(Level.ALL);
        List<Throwable> failures = new ArrayList<>();
        try {
            failures.add(assertThrows(KmsUnavailableException.class, () -> echoing.wrap(prov.rootKey())));
            failures.add(assertThrows(KmsUnavailableException.class, () -> echoing.unwrap(prov.wrapped())));
        } finally {
            root.removeHandler(capture);
            root.setLevel(before);
        }
        assertTrue(kv.calls("wrapKey") >= 2 && kv.calls("unwrapKey") >= 1, "the echoes were really provoked");
        List<String> needles = new ArrayList<>(List.of(BEARER));
        for (byte[] b : rng.produced) {
            if (b.length == SealedCarrier.KEY_BYTES) {
                needles.add(Base64.getUrlEncoder().withoutPadding().encodeToString(b));
                needles.add(HexFormat.of().formatHex(b));
            }
        }
        needles.add(Base64.getUrlEncoder().withoutPadding().encodeToString(
                SealedCarrier.decode(prov.wrapped().ciphertext()).wrappedKey()).substring(0, 40));
        List<String> surfaces = new ArrayList<>(logged);
        failures.forEach(f -> surfaces.add(render(f)));
        for (String s : surfaces) {
            for (String n : needles) {
                assertFalse(s.contains(n), "leaked " + n.substring(0, 6) + "... in: " + s);
            }
        }
        assertTrue(logged.stream().noneMatch(l -> l.startsWith(AzureSdkLogging.silencedLoggerNames().get(0))),
                "the SDK's own loggers are off: " + logged);
    }

    // ------------------------------------------------------------------ proxy

    @Test
    void jvmProxySettingsAreNeverPickedUp() throws Exception {
        AtomicInteger selected = new AtomicInteger();
        ProxySelector previous = ProxySelector.getDefault();
        String[] props = {"https.proxyHost", "https.proxyPort", "http.proxyHost", "http.proxyPort"};
        Map<String, String> saved = new java.util.HashMap<>();
        for (String k : props) {
            saved.put(k, System.getProperty(k));
        }
        try (ServerSocket trap = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            System.setProperty("https.proxyHost", "127.0.0.1");
            System.setProperty("https.proxyPort", Integer.toString(trap.getLocalPort()));
            System.setProperty("http.proxyHost", "127.0.0.1");
            System.setProperty("http.proxyPort", Integer.toString(trap.getLocalPort()));
            ProxySelector.setDefault(new ProxySelector() {
                @Override
                public List<Proxy> select(URI uri) {
                    selected.incrementAndGet();
                    return List.of(new Proxy(Proxy.Type.HTTP, trap.getLocalSocketAddress()));
                }

                @Override
                public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {
                }
            });
            try (KmsProvider p = provider()) {
                p.unwrap(p.generateRootKey().wrapped());
            }
            assertEquals(0, selected.get(), "the JVM default ProxySelector must never be consulted");
        } finally {
            ProxySelector.setDefault(previous);
            saved.forEach((k, v) -> {
                if (v == null) {
                    System.clearProperty(k);
                } else {
                    System.setProperty(k, v);
                }
            });
        }
    }

    @Test
    void anExplicitProxyIsUsed() throws Exception {
        try (ConnectProxy proxy = new ConnectProxy()) {
            Map<String, String> m = settings(kv.keyUrl(KEY), BACKEND_TIMEOUT_MS);
            m.put(AzureKeyVaultConfig.PREFIX + "proxy.url", "http://127.0.0.1:" + proxy.port());
            try (KmsProvider p = Providers.withBearer(m, BEARER)) {
                p.unwrap(p.generateRootKey().wrapped());
            }
            assertTrue(proxy.tunnels.get() >= 1, "every Key Vault connection goes through proxy.url");
        }
    }

    // ------------------------------------------------------------------ responses

    @Test
    void malformedWrapResponsesAreNeverPersisted() {
        String other = kv.createKey("configd-elsewhere");
        String sameKeyOtherVersion = kv.kid(KEY, "ffffffffffffffffffffffffffffffff");
        String good = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[256]);
        Map<String, String> bodies = Map.of(
                "another key's kid", "{\"kid\":\"" + other + "\",\"value\":\"" + good + "\"}",
                "another version's kid", "{\"kid\":\"" + sameKeyOtherVersion + "\",\"value\":\"" + good + "\"}",
                "no kid", "{\"value\":\"" + good + "\"}",
                "an unversioned kid", "{\"kid\":\"" + kv.keyUrl(KEY) + "\",\"value\":\"" + good + "\"}",
                "a short result", "{\"kid\":\"" + currentKid + "\",\"value\":\"AAAA\"}",
                "no result", "{\"kid\":\"" + currentKid + "\"}");
        bodies.forEach((what, body) -> {
            kv.script("wrapKey", new FakeKeyVault.Scripted(200, body, Map.of()));
            assertThrows(KmsUnavailableException.class, provider()::generateRootKey, what);
        });
    }

    @Test
    void malformedUnwrapResponsesFailClosed() throws Exception {
        WrappedKey carrier;
        try (KmsProvider p = provider()) {
            carrier = p.generateRootKey().wrapped();
        }
        String kid = carrier.keyId().reference();
        String other = kv.rotate(KEY);
        for (String body : new String[]{
                "{\"kid\":\"" + kid + "\",\"value\":\"AAAA\"}",
                "{\"kid\":\"" + other + "\",\"value\":\"" + Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(new byte[32]) + "\"}",
                "{\"kid\":\"" + kid + "\"}",
                "not json"}) {
            kv.script("unwrapKey", new FakeKeyVault.Scripted(200, body, Map.of()));
            assertThrows(KmsUnavailableException.class, () -> provider().unwrap(carrier), body);
        }
    }

    // ------------------------------------------------------------------ carriers and versions

    @Test
    void foreignOrMalformedCarriersAreRefusedWithoutAnyRequest() throws Exception {
        WrappedKey good;
        try (KmsProvider p = provider()) {
            good = p.generateRootKey().wrapped();
        }
        int before = kv.calls("unwrapKey:any");
        KeyId id = good.keyId();
        byte[] blob = good.ciphertext();
        String otherVersion = kv.kid(KEY, "ffffffffffffffffffffffffffffffff");
        List<WrappedKey> bad = List.of(
                new WrappedKey(new KeyId("azure-key-vault", "not-a-url", 1), blob, Map.of()),
                new WrappedKey(new KeyId("azure-key-vault", kv.keyUrl(KEY), 1), blob, Map.of()),
                new WrappedKey(new KeyId("azure-key-vault", otherVersion, 1), blob, Map.of()),
                new WrappedKey(id, java.util.Arrays.copyOf(blob, blob.length - 1), Map.of()),
                new WrappedKey(id, "vault:v1:AAAA".getBytes(StandardCharsets.UTF_8), Map.of()));
        try (KmsProvider p = provider()) {
            for (WrappedKey w : bad) {
                String msg = assertThrows(KmsUnavailableException.class, () -> p.unwrap(w)).getMessage();
                assertTrue(msg.contains("no Key Vault request was made"), msg);
            }
        }
        assertEquals(before, kv.calls("unwrapKey:any"));
    }

    @Test
    void aCarrierFromAnotherKeyIsRefusedBeforeAnyRequest() throws Exception {
        kv.createKey("configd-other");
        WrappedKey sealedElsewhere;
        try (KmsProvider p = Providers.withBearer(settings(kv.keyUrl("configd-other"), BACKEND_TIMEOUT_MS), BEARER)) {
            sealedElsewhere = p.generateRootKey().wrapped();
        }
        int before = kv.calls("unwrapKey:any");
        String msg = assertThrows(KmsUnavailableException.class, () -> provider().unwrap(sealedElsewhere)).getMessage();
        assertTrue(msg.contains("only unseals with the key that sealed it"), msg);
        assertEquals(before, kv.calls("unwrapKey:any"));
    }

    @Test
    void anUnversionedKeyIdSealsUnderTheCurrentVersionAndRecordsIt() throws Exception {
        KmsProvider.Provisioned prov;
        try (KmsProvider p = provider()) {
            prov = p.generateRootKey();
        }
        String kid = prov.wrapped().keyId().reference();
        assertTrue(kid.matches(java.util.regex.Pattern.quote(kv.keyUrl(KEY)) + "/[0-9a-f]{32}"), kid);
        assertEquals(kid, prov.wrapped().context().get("azureKeyId"));
        assertEquals("RSA-OAEP-256", prov.wrapped().context().get("keyWrapAlgorithm"));
        assertEquals(1, kv.calls("getKey"), "the current version is read once, then wrapped at exactly it");
        String rotated = kv.rotate(KEY);
        try (KmsProvider p = provider()) {
            assertEquals(rotated, p.wrap(prov.rootKey()).keyId().reference(), "a re-seal follows the rotation");
        }
    }

    /**
     * The documented rotation procedure: rotate, then add the new version to key.versions. Until it is listed a seal
     * under it is refused (the current version is one nobody listed), and every carrier sealed before keeps
     * unsealing once it is.
     */
    @Test
    void aRotatedVersionSealsOnlyOnceKeyVersionsListsItAndOlderCarriersKeepUnsealing() throws Exception {
        WrappedKey beforeRotation;
        try (KmsProvider p = provider()) {
            beforeRotation = p.generateRootKey().wrapped();
        }
        String listedBefore = kv.versions(KEY);
        String rotated = kv.rotate(KEY);
        Map<String, String> stale = settings(kv.keyUrl(KEY), BACKEND_TIMEOUT_MS);
        stale.put(Providers.P + "key.versions", listedBefore);
        int wraps = kv.calls("wrapKey");
        String msg = assertThrows(KmsUnavailableException.class,
                () -> Providers.withBearer(stale, BEARER).generateRootKey()).getMessage();
        assertTrue(msg.contains(rotated.substring(rotated.lastIndexOf('/') + 1)) && msg.contains("does not list"), msg);
        assertEquals(wraps, kv.calls("wrapKey"), "nothing is wrapped under a version nobody listed");

        try (KmsProvider p = provider()) { // key.versions now lists the rotated version too
            WrappedKey afterRotation = p.generateRootKey().wrapped();
            assertEquals(rotated, afterRotation.keyId().reference(), "new seals use the newly listed version");
            p.unwrap(beforeRotation);
            p.unwrap(afterRotation);
        }
    }

    @Test
    void aVersionedKeyIdSealsWithoutAKeyReadAndUnsealReadsOnlyThatVersion() throws Exception {
        String current = kv.rotate(KEY);
        KmsProvider.Provisioned prov;
        try (KmsProvider p = Providers.withBearer(settings(current, BACKEND_TIMEOUT_MS), BEARER)) {
            prov = p.generateRootKey();
            assertEquals(current, prov.wrapped().keyId().reference());
        }
        assertEquals(0, kv.calls("getKey"), "sealing under a versioned key id reads no key");
        try (KmsProvider p = Providers.withBearer(settings(current, BACKEND_TIMEOUT_MS), BEARER)) {
            p.unwrap(prov.wrapped());
        }
        assertEquals(1, kv.calls("getKey"), "unseal reads the sealing version's public key, once, to verify the"
                + " carrier's signature");
    }

    /**
     * Defence in depth: a getKey answer that reports the carrier's version disabled, or reports no enabled state, is
     * refused locally, before the carrier is verified against it and before any unwrapKey, whatever Key Vault would
     * have done with the unwrap.
     */
    @Test
    void aVersionKeyVaultReportsDisabledIsRefusedBeforeUnwrap() throws Exception {
        KmsProvider.Provisioned prov;
        try (KmsProvider p = provider()) {
            prov = p.generateRootKey();
        }
        String kid = prov.wrapped().keyId().reference();
        String enabled = kv.getKeyJson(KEY, kid.substring(kid.lastIndexOf('/') + 1));
        for (String body : List.of(
                enabled.replace("\"attributes\":{\"enabled\":true}", "\"attributes\":{\"enabled\":false}"),
                enabled.replace(",\"attributes\":{\"enabled\":true}", ""))) {
            assertFalse(body.equals(enabled), "harness: the scripted answer differs from the genuine one");
            kv.script("getKey", new FakeKeyVault.Scripted(200, body, Map.of()));
            int unwraps = kv.calls("unwrapKey:any");
            String msg = assertThrows(KmsUnavailableException.class, () -> provider().unwrap(prov.wrapped()))
                    .getMessage();
            assertTrue(msg.contains("disabled"), msg);
            assertEquals(unwraps, kv.calls("unwrapKey:any"), "no unwrapKey under a version reported disabled");
        }
        kv.unscript("getKey");
        try (KmsProvider p = provider()) {
            p.unwrap(prov.wrapped()); // control: the genuine, enabled answer unseals
        }
    }

    @Test
    void disablingTheSealingVersionBricksUnsealUntilReSealed() throws Exception {
        KmsProvider.Provisioned prov;
        try (KmsProvider p = provider()) {
            prov = p.generateRootKey();
        }
        String sealedUnder = prov.wrapped().keyId().reference();
        kv.rotate(KEY);
        kv.disable(KEY, sealedUnder.substring(sealedUnder.lastIndexOf('/') + 1));
        String msg = assertThrows(KmsUnavailableException.class, () -> provider().unwrap(prov.wrapped())).getMessage();
        assertTrue(msg.contains("HTTP 403") && msg.contains("disabled"), msg);
        WrappedKey resealed;
        try (KmsProvider p = provider()) {
            resealed = p.wrap(prov.rootKey());
        }
        try (KmsProvider p = provider()) {
            assertEquals(resealed.keyId(), p.unwrap(resealed).keyId(), "the re-sealed carrier unwraps again");
        }
    }

    @Test
    void providerToStringCarriesNoCredential() {
        String s = provider().toString();
        assertFalse(s.contains(BEARER), s);
        assertTrue(s.contains(kv.keyUrl(KEY)), s);
    }

    /** SecureRandom that remembers what it produced, so the per-seal K can be searched for. */
    private static final class RecordingRandom extends SecureRandom {

        final List<byte[]> produced = new CopyOnWriteArrayList<>();

        @Override
        public void nextBytes(byte[] bytes) {
            super.nextBytes(bytes);
            produced.add(bytes.clone());
        }
    }

    /** A minimal HTTP CONNECT proxy that counts the tunnels it opens. */
    private static final class ConnectProxy implements AutoCloseable {

        final AtomicInteger tunnels = new AtomicInteger();
        private final ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());

        ConnectProxy() throws IOException {
            Thread.ofVirtual().start(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket c = server.accept();
                        Thread.ofVirtual().start(() -> tunnel(c));
                    } catch (IOException e) {
                        return;
                    }
                }
            });
        }

        int port() {
            return server.getLocalPort();
        }

        private void tunnel(Socket client) {
            try (client) {
                InputStream in = client.getInputStream();
                StringBuilder head = new StringBuilder();
                while (!head.toString().endsWith("\r\n\r\n")) {
                    int b = in.read();
                    if (b < 0) {
                        return;
                    }
                    head.append((char) b);
                }
                String[] target = head.toString().split(" ")[1].split(":");
                try (Socket up = new Socket(target[0], Integer.parseInt(target[1]))) {
                    tunnels.incrementAndGet();
                    OutputStream out = client.getOutputStream();
                    out.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    Thread t = Thread.ofVirtual().start(() -> pipe(in, up));
                    pipe(up.getInputStream(), out);
                    t.join();
                }
            } catch (IOException | InterruptedException ignored) {
                // the client went away
            }
        }

        private static void pipe(InputStream in, Socket to) {
            try {
                pipe(in, to.getOutputStream());
            } catch (IOException ignored) {
                // closed
            }
        }

        private static void pipe(InputStream in, OutputStream out) {
            try {
                in.transferTo(out);
            } catch (IOException ignored) {
                // closed
            }
        }

        @Override
        public void close() throws IOException {
            server.close();
        }
    }
}
