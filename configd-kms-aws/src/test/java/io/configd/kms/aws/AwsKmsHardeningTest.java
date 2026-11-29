package io.configd.kms.aws;

import com.sun.net.httpserver.HttpServer;

import io.configd.common.kms.HostileHttpEndpoint;
import io.configd.common.kms.KeyId;
import io.configd.common.kms.KmsBootContext;
import io.configd.common.kms.KmsProvider;
import io.configd.common.kms.KmsUnavailableException;
import io.configd.common.kms.RootKey;
import io.configd.common.kms.WrappedKey;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkClientException;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for the AWS KMS provider against hostile or broken endpoints: the hard end-to-end deadline
 * (credential resolution and retries included), secret-free failure messages when an endpoint echoes the request,
 * the allowlisted error-code mapping, and fail-closed handling of every malformed response (no unchecked exception
 * may escape to the boot path).
 */
class AwsKmsHardeningTest {

    private static final String REGION = AwsKmsProviderContractTest.REGION;
    private static final String ALIAS = AwsKmsProviderContractTest.ALIAS;
    private static final String AKID = AwsKmsProviderContractTest.ACCESS_KEY_ID;
    private static final String SECRET = AwsKmsProviderContractTest.SECRET_KEY;
    /** The timeout under test, used only where the deadline is the subject. */
    private static final long TIMEOUT_MS = 2000;
    /** Everywhere else: a cold first SDK call on a contended 2-vCPU box can exceed a tight timeout. */
    private static final long BACKEND_TIMEOUT_MS = 30_000;
    private static final long SLACK_MS = 1000;

    private FakeAwsKms kms;
    private String keyArn;
    private String otherKeyArn;

    @BeforeEach
    void start() throws IOException {
        kms = new FakeAwsKms(REGION);
        keyArn = kms.createKey();
        otherKeyArn = kms.createKey();
        kms.alias(ALIAS, keyArn);
        kms.credentials(AKID, SECRET);
    }

    @AfterEach
    void stop() {
        kms.close();
    }

    private static AwsKmsProvider provider(URI endpoint, String keyId, long timeoutMs, Long attemptMs,
                                           AwsKmsClient.Credentials creds) {
        Map<String, String> m = new HashMap<>();
        m.put("configd.kms.aws.key.id", keyId);
        m.put("configd.kms.aws.region", REGION);
        m.put("configd.kms.aws.endpoint", endpoint.toString());
        m.put("configd.kms.aws.timeout.ms", Long.toString(timeoutMs));
        if (attemptMs != null) {
            m.put("configd.kms.aws.attempt.timeout.ms", Long.toString(attemptMs));
        }
        return new AwsKmsProvider(AwsKmsConfig.parse(new MapConfig(m), new KmsBootContext("node-A")), creds,
                new SecureRandom());
    }

    private static AwsKmsClient.Credentials staticCreds() {
        return http -> StaticCredentialsProvider.create(AwsBasicCredentials.create(AKID, SECRET));
    }

    private AwsKmsProvider provider() {
        return provider(kms.endpoint(), ALIAS, BACKEND_TIMEOUT_MS, null, staticCreds());
    }

    /**
     * One successful round-trip before a timing case: the SDK's one-time construction and class initialisation
     * deliberately run outside the operation deadline, so a timing case measures the deadline, not a cold JVM.
     */
    private void warm() throws Exception {
        AwsKmsProvider p = provider();
        p.unwrap(p.generateRootKey().wrapped());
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

    private static RootKey randomRoot(byte[] material) {
        new SecureRandom().nextBytes(material);
        return new RootKey(material, new KeyId("aws-kms", "x", 1));
    }

    // ---------------------------------------------------------------- the end-to-end deadline

    @Test
    void dripBodyIsCutAtTheDeadlineAndTheAbandonedExchangeIsAborted() throws Exception {
        warm();
        kms.drip("Encrypt");
        AwsKmsProvider p = provider(kms.endpoint(), ALIAS, TIMEOUT_MS, null, staticCreds());
        long t0 = System.nanoTime();
        KmsUnavailableException e = assertThrows(KmsUnavailableException.class, p::generateRootKey);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(ms <= TIMEOUT_MS + SLACK_MS, "a dripping Encrypt took " + ms + " ms");
        assertTrue(e.getMessage().contains("did not complete within the " + TIMEOUT_MS + " ms"), e.getMessage());
        // The fake would drip for ~400 s; it only sees a hang-up if the provider closed the abandoned socket.
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (kms.cutDrips() == 0 && System.nanoTime() < until) {
            Thread.sleep(50);
        }
        assertTrue(kms.cutDrips() >= 1, "the abandoned dripping exchange must be aborted, not left reading");
    }

    @Test
    void retriesShareOneDeadline() throws Exception {
        // Every attempt is answered slowly with a retryable 500. Without an operation-wide deadline the three
        // standard-mode attempts take at least 3 x delayMs; the bound below excludes that, while the budget
        // leaves the second attempt over two seconds of headroom even on a starved box.
        long timeoutMs = 4000;
        long delayMs = 1800;
        warm();
        assertTrue(timeoutMs + SLACK_MS < 3 * delayMs, "the bound must separate the two models");
        kms.delay("Encrypt", delayMs);
        kms.script("Encrypt", 500, "{\"__type\":\"KMSInternalException\",\"message\":\"boom\"}");
        AwsKmsProvider p = provider(kms.endpoint(), ALIAS, timeoutMs, 3000L, staticCreds());
        long ms = elapsedMs(p::generateRootKey);
        assertTrue(ms <= timeoutMs + SLACK_MS, "retried Encrypt took " + ms + " ms");
        assertTrue(kms.calls("Encrypt") >= 2, "the SDK retried within the budget (" + kms.calls("Encrypt") + ")");
    }

    @Test
    void credentialResolutionThatNeverReturnsIsBoundedToo() throws Exception {
        // Deliberately deaf to interrupts, like a socket read in an STS or IMDS exchange: only a deadline the
        // caller enforces itself can end it.
        CountDownLatch release = new CountDownLatch(1);
        AwsCredentialsProvider stuck = () -> {
            boolean released = false;
            while (!released) {
                try {
                    released = release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    // swallowed on purpose
                }
            }
            return (AwsCredentials) AwsBasicCredentials.create(AKID, SECRET);
        };
        warm();
        int before = kms.requestCount();
        try {
            AwsKmsProvider p = provider(kms.endpoint(), ALIAS, TIMEOUT_MS, null, http -> stuck);
            long t0 = System.nanoTime();
            KmsUnavailableException e = assertThrows(KmsUnavailableException.class, p::generateRootKey);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertTrue(ms <= TIMEOUT_MS + SLACK_MS, "stuck credential resolution took " + ms + " ms");
            assertTrue(e.getMessage().contains("credential resolution and retries included"), e.getMessage());
            assertEquals(before, kms.requestCount(), "no KMS request without credentials");
        } finally {
            release.countDown();
        }
    }

    // ---------------------------------------------------------------- credentials

    @Test
    void credentialChainFailureSaysSoWithoutQuotingTheSdk() {
        String leaky = "token=very-secret-web-identity-token-0005";
        AwsKmsProvider p = provider(kms.endpoint(), ALIAS, BACKEND_TIMEOUT_MS, null,
                http -> () -> {
                    throw SdkClientException.create("Unable to load credentials from any of the providers in the"
                            + " chain: " + leaky);
                });
        for (Executable op : new Executable[]{p::generateRootKey, () -> p.wrap(randomRoot(new byte[32]))}) {
            KmsUnavailableException e = assertThrows(KmsUnavailableException.class, op);
            assertTrue(e.getMessage().contains("could not resolve AWS credentials"), e.getMessage());
            assertTrue(e.getMessage().contains("AWS_WEB_IDENTITY_TOKEN_FILE"), "the chain is spelled out");
            assertFalse(render(e).contains(leaky), render(e));
        }
        assertEquals(0, kms.requestCount());
    }

    @Test
    void wrongSecretKeyIsACredentialFailure() {
        AwsKmsProvider p = provider(kms.endpoint(), ALIAS, BACKEND_TIMEOUT_MS, null,
                http -> StaticCredentialsProvider.create(AwsBasicCredentials.create(AKID, "not-the-registered-secret")));
        KmsUnavailableException e = assertThrows(KmsUnavailableException.class, p::generateRootKey);
        assertTrue(e.getMessage().contains("InvalidSignatureException"), e.getMessage());
        assertTrue(e.getMessage().contains("credential"), e.getMessage());
        assertFalse(render(e).contains("not-the-registered-secret"), render(e));
    }

    // ---------------------------------------------------------------- error-code mapping

    @Test
    void everyKnownErrorCodeIsNamedWithAnActionableExplanation() throws Exception {
        WrappedKey carrier = provider().generateRootKey().wrapped();
        Map<String, String> expectations = new LinkedHashMap<>();
        expectations.put("IncorrectKeyException", "different key");
        expectations.put("InvalidCiphertextException", "configd.kms.aws.aad.context");
        expectations.put("AccessDeniedException", "IAM policy or the key policy");
        expectations.put("NotFoundException", "configd.kms.aws.region");
        expectations.put("DisabledException", "disabled");
        expectations.put("KMSInvalidStateException", "pending deletion");
        expectations.put("InvalidKeyUsageException", "SYMMETRIC_DEFAULT");
        expectations.put("ThrottlingException", "throttling");
        expectations.put("KMSInternalException", "internal");
        expectations.put("UnrecognizedClientException", "credential");
        expectations.put("ExpiredTokenException", "credential");
        for (Map.Entry<String, String> c : expectations.entrySet()) {
            int status = c.getKey().equals("KMSInternalException") ? 500 : 400;
            kms.script("Decrypt", status, "{\"__type\":\"" + c.getKey() + "\",\"message\":\"service text\"}");
            KmsUnavailableException e = assertThrows(KmsUnavailableException.class, () -> provider().unwrap(carrier));
            assertTrue(e.getMessage().contains(c.getKey()) && e.getMessage().contains(c.getValue()),
                    c.getKey() + ": " + e.getMessage());
            assertFalse(e.getMessage().contains("service text"), "the service message is withheld");
            assertTrue(e.getMessage().matches(".*request id [0-9a-f-]{36}.*"), "a real request id is kept");
        }
    }

    @Test
    void anErrorCodeOrRequestIdThatEchoesThePlaintextIsWithheld() throws Exception {
        // A hostile endpoint reflecting the Plaintext it was sent into __type and into x-amzn-RequestId.
        Pattern plaintextField = Pattern.compile("\"Plaintext\"\\s*:\\s*\"([^\"]+)\"");
        HttpServer echo = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        echo.createContext("/", ex -> {
            String req = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Matcher m = plaintextField.matcher(req);
            String reflected = m.find() ? m.group(1) : "none";
            byte[] body = ("{\"__type\":\"" + reflected + "\",\"message\":\"" + reflected + "\"}")
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/x-amz-json-1.1");
            ex.getResponseHeaders().set("x-amzn-RequestId", reflected);
            ex.getResponseHeaders().set("x-amzn-ErrorType", reflected);
            ex.sendResponseHeaders(400, body.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
        });
        echo.start();
        try {
            byte[] material = new byte[32];
            RootKey root = randomRoot(material);
            AwsKmsProvider p = provider(URI.create("http://127.0.0.1:" + echo.getAddress().getPort()), ALIAS,
                    BACKEND_TIMEOUT_MS, null, staticCreds());
            KmsUnavailableException e = assertThrows(KmsUnavailableException.class, () -> p.wrap(root));
            String all = render(e);
            assertFalse(all.contains(Base64.getEncoder().encodeToString(material)), "echoed plaintext leaked:\n" + all);
            assertTrue(e.getMessage().contains("unrecognised error code (withheld)"), e.getMessage());
            assertFalse(e.getMessage().contains("request id"), "a non-UUID request id is dropped: " + e.getMessage());
        } finally {
            echo.stop(0);
        }
    }

    @Test
    void echoedPlaintextAndSecretKeyNeverReachAMessageOrCause() throws Exception {
        byte[] material = new byte[32];
        RootKey root = randomRoot(material);
        String b64 = Base64.getEncoder().encodeToString(material);
        for (HostileHttpEndpoint.Behavior b : HostileHttpEndpoint.Behavior.values()) {
            if (b == HostileHttpEndpoint.Behavior.SILENT || b == HostileHttpEndpoint.Behavior.DRIP_BODY) {
                continue;
            }
            try (HostileHttpEndpoint echo = new HostileHttpEndpoint(b)) {
                AwsKmsProvider p = provider(echo.uri(), ALIAS, TIMEOUT_MS, null, staticCreds());
                String all = render(assertThrows(KmsUnavailableException.class, () -> p.wrap(root)));
                assertFalse(all.contains(b64), b + ": echoed plaintext leaked:\n" + all);
                assertFalse(all.contains(SECRET), b + ": secret key leaked:\n" + all);
            }
        }
    }

    @Test
    void authenticatedBackendEchoingTheKeyMaterialRequestLeaksNothing() throws Exception {
        // The signature is accepted, then the error reflects the whole Encrypt body (Plaintext included).
        kms.echoAfterAuth("Encrypt");
        byte[] material = new byte[32];
        RootKey root = randomRoot(material);
        KmsUnavailableException e = assertThrows(KmsUnavailableException.class, () -> provider().wrap(root));
        String all = render(e);
        assertTrue(e.getMessage().contains("ValidationException"), "the request did authenticate: " + e.getMessage());
        assertFalse(all.contains(Base64.getEncoder().encodeToString(material)), "echoed plaintext leaked:\n" + all);
        assertFalse(all.contains(SECRET), all);
        assertFalse(all.contains("Plaintext"), "no fragment of the request body survives:\n" + all);
    }

    // ---------------------------------------------------------------- no ambient proxy

    @Test
    void jvmProxySettingsAreNeverPickedUp() throws Exception {
        ProxySelector saved = ProxySelector.getDefault();
        Map<String, String> savedProps = new HashMap<>();
        for (String k : new String[]{"http.proxyHost", "http.proxyPort", "https.proxyHost", "https.proxyPort",
                "http.nonProxyHosts"}) {
            savedProps.put(k, System.getProperty(k));
        }
        try (HostileHttpEndpoint trap = new HostileHttpEndpoint(HostileHttpEndpoint.Behavior.SILENT)) {
            // Both the system properties and the default ProxySelector point every request at the trap.
            System.setProperty("http.proxyHost", "127.0.0.1");
            System.setProperty("http.proxyPort", Integer.toString(trap.uri().getPort()));
            System.setProperty("https.proxyHost", "127.0.0.1");
            System.setProperty("https.proxyPort", Integer.toString(trap.uri().getPort()));
            System.setProperty("http.nonProxyHosts", "");
            Proxy trapProxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", trap.uri().getPort()));
            ProxySelector.setDefault(new ProxySelector() {
                @Override
                public List<Proxy> select(URI uri) {
                    return List.of(trapProxy);
                }

                @Override
                public void connectFailed(URI uri, java.net.SocketAddress sa, IOException ioe) {
                }
            });
            KmsProvider.Provisioned prov = provider().generateRootKey();
            assertEquals(32, prov.rootKey().length(), "the call went straight to the endpoint and succeeded");
            assertEquals(0, trap.connections(), "an ambient JVM proxy must never carry the custody secret");
        } finally {
            ProxySelector.setDefault(saved);
            savedProps.forEach((k, v) -> {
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
        try (HostileHttpEndpoint proxy = new HostileHttpEndpoint(HostileHttpEndpoint.Behavior.SILENT)) {
            Map<String, String> m = new HashMap<>();
            m.put("configd.kms.aws.key.id", ALIAS);
            m.put("configd.kms.aws.region", REGION);
            m.put("configd.kms.aws.endpoint", kms.endpoint().toString());
            m.put("configd.kms.aws.proxy.url", "http://127.0.0.1:" + proxy.uri().getPort());
            m.put("configd.kms.aws.timeout.ms", Long.toString(TIMEOUT_MS));
            AwsKmsProvider p = new AwsKmsProvider(AwsKmsConfig.parse(new MapConfig(m), new KmsBootContext("node-A")),
                    staticCreds(), new SecureRandom());
            assertThrows(KmsUnavailableException.class, p::generateRootKey);
            assertTrue(proxy.connections() >= 1, "proxy.url must route the request through the named proxy");
            assertEquals(0, kms.requestCount(), "and not around it");
        }
    }

    // ---------------------------------------------------------------- hostile responses fail closed

    @Test
    void malformedEncryptResponsesAreNeverPersisted() {
        String blob = Base64.getEncoder().encodeToString(new byte[64]);
        Map<String, String> cases = new LinkedHashMap<>();
        cases.put("KeyId not an ARN", "{\"KeyId\":\"alias/configd-root\",\"CiphertextBlob\":\"" + blob + "\"}");
        cases.put("KeyId in another region", "{\"KeyId\":\"" + keyArn.replace(REGION, "us-east-1")
                + "\",\"CiphertextBlob\":\"" + blob + "\"}");
        cases.put("KeyId with CRLF", "{\"KeyId\":\"" + keyArn + "\\r\\nX: 1\",\"CiphertextBlob\":\"" + blob + "\"}");
        cases.put("no KeyId", "{\"CiphertextBlob\":\"" + blob + "\"}");
        cases.put("no CiphertextBlob", "{\"KeyId\":\"" + keyArn + "\"}");
        cases.put("empty CiphertextBlob", "{\"KeyId\":\"" + keyArn + "\",\"CiphertextBlob\":\"\"}");
        cases.put("oversized CiphertextBlob", "{\"KeyId\":\"" + keyArn + "\",\"CiphertextBlob\":\""
                + Base64.getEncoder().encodeToString(new byte[AwsKmsClient.MAX_CIPHERTEXT_BYTES + 1]) + "\"}");
        cases.put("CiphertextBlob not base64", "{\"KeyId\":\"" + keyArn + "\",\"CiphertextBlob\":\"!!!\"}");
        cases.put("non-JSON 200", "<html>captive portal</html>");
        cases.put("deeply nested JSON", "[".repeat(5000) + "]".repeat(5000));
        for (Map.Entry<String, String> c : cases.entrySet()) {
            kms.script("Encrypt", 200, c.getValue());
            assertThrows(KmsUnavailableException.class, provider()::generateRootKey, c.getKey());
        }
    }

    @Test
    void encryptReportingAnotherKeyThanTheConfiguredArnIsRefused() {
        AwsKmsProvider byArn = provider(kms.endpoint(), keyArn, BACKEND_TIMEOUT_MS, null, staticCreds());
        kms.script("Encrypt", 200, "{\"KeyId\":\"" + otherKeyArn + "\",\"CiphertextBlob\":\""
                + Base64.getEncoder().encodeToString(new byte[64]) + "\"}");
        KmsUnavailableException e = assertThrows(KmsUnavailableException.class, byArn::generateRootKey);
        assertTrue(e.getMessage().contains("not an ARN of the configured key"), e.getMessage());
    }

    @Test
    void malformedDecryptResponsesFailClosed() throws Exception {
        WrappedKey carrier = provider().generateRootKey().wrapped();
        String pt32 = Base64.getEncoder().encodeToString(new byte[32]);
        Map<String, String> cases = new LinkedHashMap<>();
        cases.put("16-byte plaintext", "{\"KeyId\":\"" + keyArn + "\",\"Plaintext\":\""
                + Base64.getEncoder().encodeToString(new byte[16]) + "\"}");
        cases.put("empty plaintext", "{\"KeyId\":\"" + keyArn + "\",\"Plaintext\":\"\"}");
        cases.put("no plaintext", "{\"KeyId\":\"" + keyArn + "\"}");
        cases.put("plaintext from another key", "{\"KeyId\":\"" + otherKeyArn + "\",\"Plaintext\":\"" + pt32 + "\"}");
        cases.put("no KeyId", "{\"Plaintext\":\"" + pt32 + "\"}");
        cases.put("non-JSON 200", "proxy says hi");
        for (Map.Entry<String, String> c : cases.entrySet()) {
            kms.script("Decrypt", 200, c.getValue());
            assertThrows(KmsUnavailableException.class, () -> provider().unwrap(carrier), c.getKey());
        }
    }

    @Test
    void foreignOrMalformedCarrierIsRefusedWithoutAnyKmsRequest() throws Exception {
        WrappedKey good = provider().generateRootKey().wrapped();
        int before = kms.requestCount();
        AwsKmsProvider p = provider();
        Map<String, WrappedKey> carriers = new LinkedHashMap<>();
        carriers.put("vault carrier", new WrappedKey(new KeyId("vault-transit", "transit/k", 1),
                "vault:v1:AAAA".getBytes(StandardCharsets.UTF_8), Map.of()));
        carriers.put("alias as reference", new WrappedKey(new KeyId("aws-kms", ALIAS, 1), good.ciphertext(),
                good.context()));
        carriers.put("empty ciphertext", new WrappedKey(good.keyId(), new byte[0], good.context()));
        carriers.put("oversized ciphertext", new WrappedKey(good.keyId(),
                new byte[AwsKmsClient.MAX_CIPHERTEXT_BYTES + 1], good.context()));
        for (Map.Entry<String, WrappedKey> c : carriers.entrySet()) {
            KmsUnavailableException e = assertThrows(KmsUnavailableException.class, () -> p.unwrap(c.getValue()),
                    c.getKey());
            assertTrue(e.getMessage().contains("no KMS request was made"), e.getMessage());
        }
        assertEquals(before, kms.requestCount(), "no refusal may touch KMS");
    }

    // ---------------------------------------------------------------- key identity

    @Test
    void carrierRecordsTheKeyArnNotTheAlias() throws Exception {
        KmsProvider.Provisioned prov = provider().generateRootKey();
        assertEquals("aws-kms", prov.wrapped().keyId().providerType());
        assertEquals(keyArn, prov.wrapped().keyId().reference(), "the ARN Encrypt reported, never the alias");
        assertEquals(keyArn, prov.rootKey().keyId().reference());
        assertEquals(Map.of("awsRegion", REGION, "awsKeyId", ALIAS, "encryptionContext", "configd:node=node-A"),
                prov.wrapped().context());
        assertEquals("aws-kms:" + ALIAS + "#1", provider().currentKeyId().toString());
    }

    @Test
    void aliasRepointedToAnotherKeyRefusesTheOldCarrier() throws Exception {
        WrappedKey carrier = provider().generateRootKey().wrapped();
        kms.alias(ALIAS, otherKeyArn);
        KmsUnavailableException e = assertThrows(KmsUnavailableException.class, () -> provider().unwrap(carrier));
        assertTrue(e.getMessage().contains("IncorrectKeyException"), "Decrypt names the configured key: "
                + e.getMessage());
    }

    @Test
    void providerToStringCarriesNoCredential() {
        String s = provider().toString();
        assertFalse(s.contains(SECRET), s);
        assertTrue(s.contains("keyId=" + ALIAS), s);
    }

    /**
     * {@code HttpsURLConnection.setDefaultHostnameVerifier} and {@code setDefaultSSLSocketFactory} are JVM-wide; a
     * permissive verifier is consulted whenever a certificate does not match the host. Neither may weaken a KMS
     * connection: a trusted certificate for another name is refused before any request is sent, and a trust-all
     * default socket factory is not used.
     */
    @Test
    void jvmWideHostnameVerifierAndSocketFactoryCannotWeakenTls(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        javax.net.ssl.HostnameVerifier defaultVerifier = javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier();
        javax.net.ssl.SSLSocketFactory defaultFactory = javax.net.ssl.HttpsURLConnection.getDefaultSSLSocketFactory();
        try (HttpsFixture matching = new HttpsFixture(dir, "matching", "ip:127.0.0.1");
             HttpsFixture otherName = new HttpsFixture(dir, "other-name", "dns:not-kms.example")) {
            // Both fixture certificates are trusted, through tls.ca.file: only the hostname check can tell them apart.
            java.nio.file.Path ca = HttpsFixture.pemBundle(dir.resolve("fixtures-ca.pem"), matching.certificate,
                    otherName.certificate);
            javax.net.ssl.HttpsURLConnection.setDefaultHostnameVerifier((host, session) -> true);

            // Control: with the fixtures trusted, a matching certificate reaches the server.
            assertThrows(KmsUnavailableException.class, () -> AwsKmsProviderContractTest.provider(matching.uri(),
                    ALIAS, "node-A", AKID, SECRET, Duration.ofMillis(BACKEND_TIMEOUT_MS), ca).generateRootKey());
            assertTrue(matching.requests() >= 1, "control: TLS to a matching, trusted certificate succeeds");

            String msg = assertThrows(KmsUnavailableException.class, () -> AwsKmsProviderContractTest.provider(
                    otherName.uri(), ALIAS, "node-A", AKID, SECRET, Duration.ofMillis(BACKEND_TIMEOUT_MS), ca)
                    .generateRootKey()).getMessage();
            assertEquals(0, otherName.requests(), "a certificate for another host must be refused, whatever the"
                    + " JVM-wide default HostnameVerifier says: " + msg);

            // A JVM-wide default socket factory that trusts the fixture: without tls.ca.file the provider uses its
            // own JDK-default trust instead, which does not.
            javax.net.ssl.HttpsURLConnection.setDefaultSSLSocketFactory(
                    HttpsFixture.trusting(matching.certificate).getSocketFactory());
            int before = matching.requests();
            assertThrows(KmsUnavailableException.class, () -> AwsKmsProviderContractTest.provider(matching.uri(),
                    ALIAS, "node-A", AKID, SECRET, Duration.ofMillis(BACKEND_TIMEOUT_MS)).generateRootKey());
            assertEquals(before, matching.requests(), "the JVM-wide default socket factory must not be used");
        } finally {
            javax.net.ssl.HttpsURLConnection.setDefaultHostnameVerifier(defaultVerifier);
            javax.net.ssl.HttpsURLConnection.setDefaultSSLSocketFactory(defaultFactory);
        }
    }
}
