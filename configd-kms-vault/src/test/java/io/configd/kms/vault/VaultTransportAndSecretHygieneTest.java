package io.configd.kms.vault;

import io.configd.common.config.ConfigException;
import io.configd.common.kms.HostileHttpEndpoint;
import io.configd.common.kms.KmsBootContext;
import io.configd.common.kms.KmsProvider;
import io.configd.common.kms.KmsUnavailableException;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How the Vault provider protects what crosses the Configd-to-Vault hop and what it leaves behind: no
 * cleartext to a remote Vault without an explicit, loudly-logged opt-in; nothing an on-path observer of a
 * TLS hop can read; no ambient JVM proxy; a loud warning when the JDK's own HTTP log would print the token;
 * no credential quoted back from a malformed address; and every buffer of ours that held the custody secret
 * zeroed. (A rogue KMS choosing the unsealed secret is a boot-level property, proven by the server's
 * {@code KmsBootCustodyIntegrityTest}: the provider has nothing of its own to verify a plaintext against.)
 */
class VaultTransportAndSecretHygieneTest {

    private static final String MOUNT = "transit";
    private static final String KEY = "configd-root-kek";
    private static final String PW = "Zq9pw-SENTINEL";

    private static Map<String, String> appRoleMap(String address) {
        Map<String, String> m = new HashMap<>();
        m.put("configd.kms.vault.address", address);
        m.put("configd.kms.vault.transit.mount", MOUNT);
        m.put("configd.kms.vault.transit.key.name", KEY);
        // Generous: none of these cases is a latency test, and a cold TLS handshake on a contended box is slow.
        m.put("configd.kms.vault.timeout.ms", "60000");
        m.put("configd.kms.vault.auth.approle.role.id", FakeVaultTransit.ROLE_ID);
        m.put("configd.kms.vault.auth.approle.secret.id", FakeVaultTransit.SECRET_ID);
        return m;
    }

    private static VaultConfig config(Map<String, String> m) {
        return VaultConfig.parse(new MapConfig(m), new KmsBootContext("node-A"));
    }

    // ------------------------------------------------------------------ address credentials

    /**
     * A password holding '#', a second '@', or a bad port makes java.net.URI fall back to a registry-based
     * authority, so the user-info refusal never fires; the remaining error must still not quote the address.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "https://admin:" + PW + "#x@vault.internal:8200",
            "https://admin:" + PW + "@x@vault.internal:8200",
            "https://admin:" + PW + "@vault.internal:port",
            "https://vault.internal:8200/?token=" + PW})
    void addressErrorsNeverQuoteACredential(String address) {
        ConfigException e = assertThrows(ConfigException.class, () -> config(appRoleMap(address)));
        assertFalse(e.getMessage().contains(PW), "boot error quotes the credential: " + e.getMessage());
    }

    // ------------------------------------------------------------------ cleartext transport

    @ParameterizedTest
    @ValueSource(strings = {"http://vault.prod.internal:8200", "http://10.0.0.7:8200", "http://[fd00::7]:8200",
            "http://127.example.com:8200", "http://localhost.evil.example:8200"})
    void cleartextHttpToANonLoopbackVaultIsRefusedWithoutTheOptIn(String address) {
        ConfigException e = assertThrows(ConfigException.class, () -> config(appRoleMap(address)),
                "http:// to a non-loopback Vault must be refused unless explicitly acknowledged");
        assertTrue(e.getMessage().contains("configd.kms.vault.allow.insecure.http"), e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://127.0.0.1:8200", "http://127.8.9.10:8200", "http://localhost:8200",
            "http://LOCALHOST:8200", "http://[::1]:8200", "https://vault.prod.internal:8200"})
    void loopbackHttpAndAnyHttpsNeedNoOptInAndLogNoWarning(String address) throws Exception {
        try (CapturedLog log = CapturedLog.of(VaultTransitKmsProvider.class)) {
            new VaultTransitKmsProvider(config(appRoleMap(address)));
            assertTrue(log.warnings().isEmpty(), "unexpected warning: " + log.warnings());
        }
    }

    @Test
    void theInsecureHttpOptInIsAcceptedButLoggedLoudly() throws Exception {
        Map<String, String> m = appRoleMap("http://vault.prod.internal:8200");
        m.put("configd.kms.vault.allow.insecure.http", "true");
        try (CapturedLog log = CapturedLog.of(VaultTransitKmsProvider.class)) {
            new VaultTransitKmsProvider(config(m));
            assertEquals(1, log.warnings().size(), log.warnings().toString());
            String w = log.warnings().get(0);
            assertTrue(w.startsWith("INSECURE:") && w.contains("plain http://"), w);
            assertTrue(w.contains("secret id") && w.contains("Vault token") && w.contains("custody secret"),
                    "the warning must name what is exposed: " + w);
        }
        m.put("configd.kms.vault.allow.insecure.http", "yes");
        assertThrows(ConfigException.class, () -> config(m), "the opt-in is a strict boolean");
    }

    /**
     * The passive observer of the Configd-to-Vault hop. Over http:// (loopback here, where it is allowed) it
     * reads the AppRole secret id, the token and the custody secret; over https:// the same relay, recording
     * every byte in both directions, sees none of them.
     */
    @Test
    void aPassiveObserverOfAnHttpsHopLearnsNoSecret(@TempDir Path dir) throws Exception {
        TestTls tls = TestTls.selfSigned(dir);
        try (FakeVaultTransit plain = new FakeVaultTransit(MOUNT, KEY);
             RecordingRelay plainRelay = new RecordingRelay(URI.create(plain.baseUrl()), "http");
             FakeVaultTransit vault = new FakeVaultTransit(tls.server(), MOUNT, KEY);
             RecordingRelay tlsRelay = new RecordingRelay(URI.create(vault.baseUrl()), "https")) {

            List<String> overHttp = observe(plainRelay, appRoleMap(plainRelay.url()));
            assertTrue(overHttp.containsAll(List.of("custody secret", "AppRole secret_id", "X-Vault-Token")),
                    "control: the relay must see the secrets on a cleartext hop, else the TLS half proves nothing: "
                            + overHttp);

            Map<String, String> m = appRoleMap(tlsRelay.url());
            m.put("configd.kms.vault.tls.ca.file", tls.caPem().toString());
            List<String> overTls = observe(tlsRelay, m);
            assertTrue(tlsRelay.capturedBytes() > 0 && tlsRelay.firstByte() == 0x16,
                    "the relay must have carried a TLS handshake (record type 22)");
            assertTrue(overTls.isEmpty(), "a passive observer of the https:// hop captured: " + overTls);
        }
    }

    /**
     * Without {@code tls.ca.file} the provider trusts the JDK's default anchors, but not whatever context
     * {@code SSLContext.setDefault} last installed: a trust-all one set by any other code in the JVM would otherwise
     * send the AppRole secret id to a server no anchor vouches for.
     */
    @Test
    void aJvmWideTrustAllDefaultContextIsNotTrustedForVault(@TempDir Path dir) throws Exception {
        TestTls tls = TestTls.selfSigned(dir);
        SSLContext original = SSLContext.getDefault();
        try (FakeVaultTransit vault = new FakeVaultTransit(tls.server(), MOUNT, KEY)) {
            assertThrows(KmsUnavailableException.class,
                    () -> new VaultTransitKmsProvider(config(appRoleMap(vault.baseUrl()))).generateRootKey());
            assertEquals(0, vault.requestCount(), "control: the fixture certificate is in no trust store");

            SSLContext trustAll = SSLContext.getInstance("TLS");
            trustAll.init(null, new javax.net.ssl.TrustManager[]{new javax.net.ssl.X509TrustManager() {
                @Override
                public void checkClientTrusted(java.security.cert.X509Certificate[] chain, String authType) {
                }

                @Override
                public void checkServerTrusted(java.security.cert.X509Certificate[] chain, String authType) {
                }

                @Override
                public java.security.cert.X509Certificate[] getAcceptedIssuers() {
                    return new java.security.cert.X509Certificate[0];
                }
            }}, null);
            SSLContext.setDefault(trustAll);
            assertThrows(KmsUnavailableException.class,
                    () -> new VaultTransitKmsProvider(config(appRoleMap(vault.baseUrl()))).generateRootKey());
            assertEquals(0, vault.requestCount(), "with a JVM-wide trust-all default SSLContext the provider sent its"
                    + " AppRole login to a server no trust anchor vouches for");
        } finally {
            SSLContext.setDefault(original);
        }
    }

    private static List<String> observe(RecordingRelay relay, Map<String, String> cfg) throws Exception {
        byte[] secret;
        try (KmsProvider p = new VaultTransitKmsProvider(config(cfg))) {
            KmsProvider.Provisioned prov = p.generateRootKey();
            secret = prov.rootKey().withMaterial(byte[]::clone);
            p.unwrap(prov.wrapped()).destroy();
        }
        String wire = relay.captured();
        List<String> seen = new ArrayList<>();
        if (wire.contains(Base64.getEncoder().withoutPadding().encodeToString(secret))) {
            seen.add("custody secret");
        }
        if (wire.contains(FakeVaultTransit.SECRET_ID)) {
            seen.add("AppRole secret_id");
        }
        if (wire.contains(FakeVaultTransit.CLIENT_TOKEN)) {
            seen.add("X-Vault-Token");
        }
        return seen;
    }

    // ------------------------------------------------------------------ ambient proxy

    /**
     * A JVM-wide {@code http.proxyHost} must not capture custody traffic. The JDK's default selector never
     * proxies a loopback address, so the target is an unresolvable name: through a proxy it need not resolve
     * (the control call - a plain JDK HttpClient - proves the properties really route it to the proxy), while
     * a direct connection must try, and fail, to resolve it. Zero proxy connections plus a resolution failure
     * is the provider going direct.
     */
    @Test
    void ambientJvmProxySettingsAreIgnored() throws Exception {
        String[] props = {"http.proxyHost", "http.proxyPort", "https.proxyHost", "https.proxyPort"};
        Map<String, String> saved = new HashMap<>();
        for (String p : props) {
            saved.put(p, System.getProperty(p));
        }
        String address = "http://vault.configd-test.invalid:8200";
        try (HostileHttpEndpoint proxy = new HostileHttpEndpoint(HostileHttpEndpoint.Behavior.ECHO_TEXT_ERROR)) {
            System.setProperty("http.proxyHost", "127.0.0.1");
            System.setProperty("http.proxyPort", Integer.toString(proxy.uri().getPort()));
            System.setProperty("https.proxyHost", "127.0.0.1");
            System.setProperty("https.proxyPort", Integer.toString(proxy.uri().getPort()));

            try (HttpClient control = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()) {
                control.send(HttpRequest.newBuilder(URI.create(address + "/v1/sys/health"))
                        .timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.discarding());
            }
            assertTrue(proxy.connections() > 0, "control: the proxy properties must route a default client");
            int before = proxy.connections();

            Map<String, String> m = appRoleMap(address);
            m.put("configd.kms.vault.allow.insecure.http", "true");
            try (KmsProvider p = new VaultTransitKmsProvider(config(m))) {
                io.configd.common.kms.KmsUnavailableException e = assertThrows(
                        io.configd.common.kms.KmsUnavailableException.class, p::generateRootKey);
                assertTrue(e.getMessage().contains("could not be resolved"),
                        "the provider must have tried to connect directly: " + e.getMessage());
            }
            assertEquals(before, proxy.connections(), "custody traffic went through the ambient JVM proxy");
        } finally {
            for (String p : props) {
                if (saved.get(p) == null) {
                    System.clearProperty(p);
                } else {
                    System.setProperty(p, saved.get(p));
                }
            }
        }
    }

    // ------------------------------------------------------------------ JDK HttpClient logging

    @Test
    void jdkHttpLogCategoriesThatPrintHeadersOrBodiesAreRecognised() {
        for (String v : new String[]{"headers", "all", "errors,headers", " HEADERS ", "content", "frames",
                "frames:control:data", "requests,all"}) {
            assertTrue(VaultTransitKmsProvider.jdkHttpLogExposesSecrets(v), v);
        }
        for (String v : new String[]{null, "", "errors", "requests", "errors,requests", "ssl", "trace", "channel"}) {
            assertFalse(VaultTransitKmsProvider.jdkHttpLogExposesSecrets(v), String.valueOf(v));
        }
    }

    /**
     * {@code -Djdk.httpclient.HttpClient.log=headers} makes the JDK print every request header, X-Vault-Token
     * included; the provider cannot switch the JDK's logger off, so the property is that the operator is told,
     * loudly, before the first token is printed. Run in a child JVM: the JDK reads the property once, at class
     * initialisation, so it cannot be toggled in this one.
     */
    @Test
    void jdkHttpClientHeaderLoggingIsWarnedAboutBeforeTheTokenIsPrinted() throws Exception {
        try (FakeTokenVault vault = new FakeTokenVault()) {
            Process proc = childJvm(List.of("-Djdk.httpclient.HttpClient.log=headers"), "token", vault.url())
                    .redirectErrorStream(true).start();
            String out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(proc.waitFor(180, TimeUnit.SECONDS));
            assertTrue(vault.sawToken, "probe never reached the fake Vault:\n" + out);
            int warning = out.indexOf("INSECURE: jdk.httpclient.HttpClient.log=headers");
            assertTrue(warning >= 0, "no warning about the JDK header log:\n" + out);
            int firstToken = out.indexOf(VaultClientProbe.TOKEN);
            assertTrue(firstToken < 0 || warning < firstToken,
                    "the token was printed before the operator was warned");
        }
    }

    /**
     * {@code -Djdk.internal.httpclient.disableHostnameVerification} cannot weaken the provider's client: it pins
     * hostname verification in its SSL parameters, which the JDK keeps whatever the switch says. A plain JDK client
     * in the same child JVM, trusting the same certificate, connects to the impostor, so the switch is in force.
     */
    @Test
    void theHostnameVerificationSwitchCannotWeakenTheProvidersClient(@TempDir Path dir) throws Exception {
        TestTls wrongName = TestTls.selfSigned(dir, "dns:not-the-vault.invalid");
        java.util.concurrent.atomic.AtomicInteger reached = new java.util.concurrent.atomic.AtomicInteger();
        com.sun.net.httpserver.HttpsServer impostor = com.sun.net.httpserver.HttpsServer.create(
                new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
        impostor.setHttpsConfigurator(new com.sun.net.httpserver.HttpsConfigurator(wrongName.server()));
        impostor.createContext("/", ex -> {
            reached.incrementAndGet();
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        impostor.start();
        try {
            Process proc = childJvm(List.of("-Djdk.internal.httpclient.disableHostnameVerification=true"), "pin",
                    "https://127.0.0.1:" + impostor.getAddress().getPort(), wrongName.caPem().toString())
                    .redirectErrorStream(true).start();
            String out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(proc.waitFor(180, TimeUnit.SECONDS), out);
            assertTrue(out.contains("CONTROL-CONNECTED"), "control: the switch must be in force in the child:\n" + out);
            assertEquals(1, reached.get(), "the provider's client reached a server whose certificate names another"
                    + " host; only the control may:\n" + out);
        } finally {
            impostor.stop(0);
        }
    }

    /**
     * The JDK reads its HttpClient switches once: a switch given at launch and cleared from the live properties
     * afterwards is still in force, so the provider must still refuse a non-loopback Vault.
     */
    @Test
    void aSwitchClearedAfterLaunchStillRefusesTheProvider() throws Exception {
        for (String property : List.of("jdk.internal.httpclient.disableHostnameVerification=true",
                "jdk.httpclient.HttpClient.log=headers")) {
            String name = property.substring(0, property.indexOf('='));
            Process proc = childJvm(List.of("-D" + property), "guard", name, "https://vault.internal:8200")
                    .redirectErrorStream(true).start();
            String out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(proc.waitFor(180, TimeUnit.SECONDS), out);
            assertTrue(out.contains("GUARD-REFUSED"), "-D" + property + " cleared after launch fooled the guard:\n"
                    + out);
        }
    }

    // ------------------------------------------------------------------ custody secret in our buffers

    /**
     * Every array this client filled with the custody secret or its base64 - the encrypt request body, the
     * decrypt response, the lifted data.plaintext and the decode buffer - is zero once the call returns, on
     * success and on refusal alike. Only our own copies are asserted: buffers internal to the JDK HTTP client
     * (socket reads, TLS records) are outside our reach and are documented in security-heap-dump-policy.md.
     */
    @Test
    void everyBufferOfOursThatHeldTheCustodySecretIsZeroedAfterUse() throws Exception {
        byte[] secret = new byte[32];
        new SecureRandom().nextBytes(secret);
        try (FakeVaultTransit vault = new FakeVaultTransit(MOUNT, KEY);
             VaultTransitClient client = new VaultTransitClient(config(appRoleMap(vault.baseUrl())))) {
            String token = client.login();
            String carrier = client.encrypt(token, secret);
            int afterEncrypt = client.secretBuffers().size();
            assertTrue(afterEncrypt >= 2, "the plaintext base64 and the request body are ours: " + afterEncrypt);

            byte[] back = client.decrypt(token, carrier);
            assertArrayEquals(secret, back, "the caller's copy is returned intact");
            int afterDecrypt = client.secretBuffers().size();
            assertTrue(afterDecrypt - afterEncrypt >= 3,
                    "the response, the lifted plaintext and the decode buffer are ours: " + (afterDecrypt - afterEncrypt));
            assertAllZero(client.secretBuffers());

            vault.echoErrorsOn("/encrypt/");
            assertThrows(VaultException.class, () -> client.encrypt(token, secret));
            assertAllZero(client.secretBuffers());
        }
    }

    @Test
    void aMalformedDecryptResponseLeavesNoUnzeroedBufferOfOurs() throws Exception {
        String b64 = Base64.getEncoder().encodeToString(new byte[32]).replace('A', 'Q');
        for (String body : new String[]{"{\"data\":{\"plaintext\":\"" + b64 + "\"", // truncated JSON
                "{\"data\":{\"plaintext\":\"" + b64 + "!!\"}}", // not base64
                "{\"data\":{\"plaintext\":\"" + b64.substring(0, 8) + "\"}}"}) { // wrong length
            HttpServer scripted = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            scripted.createContext("/", ex -> {
                ex.getRequestBody().readAllBytes();
                byte[] b = body.getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, b.length);
                ex.getResponseBody().write(b);
                ex.close();
            });
            scripted.start();
            try (VaultTransitClient client = new VaultTransitClient(config(
                    appRoleMap("http://127.0.0.1:" + scripted.getAddress().getPort())))) {
                assertThrows(VaultException.class, () -> client.decrypt("hvs.t", "vault:v1:AAAA"));
                assertFalse(client.secretBuffers().isEmpty());
                assertAllZero(client.secretBuffers());
            } finally {
                scripted.stop(0);
            }
        }
    }

    private static void assertAllZero(List<byte[]> buffers) {
        for (int i = 0; i < buffers.size(); i++) {
            for (byte b : buffers.get(i)) {
                if (b != 0) {
                    throw new AssertionError("secret buffer #" + i + " (" + buffers.get(i).length
                            + " bytes) was not zeroed");
                }
            }
        }
    }

    // ------------------------------------------------------------------ helpers

    private static ProcessBuilder childJvm(List<String> jvmArgs, String... args) {
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        cmd.add("--enable-preview");
        cmd.addAll(jvmArgs);
        cmd.add("-cp");
        cmd.add(System.getProperty("java.class.path"));
        cmd.add(VaultClientProbe.class.getName());
        cmd.addAll(List.of(args));
        return new ProcessBuilder(cmd);
    }

    /** Captures the WARNING-and-above records of one class's JUL logger. */
    private static final class CapturedLog implements AutoCloseable {
        private final Logger logger;
        private final List<String> warnings = new CopyOnWriteArrayList<>();
        private final Handler handler = new Handler() {
            @Override
            public void publish(LogRecord r) {
                if (r.getLevel().intValue() >= Level.WARNING.intValue()) {
                    warnings.add(r.getMessage());
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };

        private CapturedLog(Logger logger) {
            this.logger = logger;
            logger.addHandler(handler);
        }

        static CapturedLog of(Class<?> c) {
            return new CapturedLog(Logger.getLogger(c.getName()));
        }

        List<String> warnings() {
            return warnings;
        }

        @Override
        public void close() {
            logger.removeHandler(handler);
        }
    }

    /** A throwaway self-signed certificate for 127.0.0.1, made with the JDK's own keytool. */
    private record TestTls(SSLContext server, Path caPem) {

        static TestTls selfSigned(Path dir) throws Exception {
            return selfSigned(dir, "ip:127.0.0.1");
        }

        /** A certificate for {@code san} (keytool -ext SAN syntax), e.g. one that does not name the host. */
        static TestTls selfSigned(Path dir, String san) throws Exception {
            Path ks = dir.resolve("vault.p12");
            Path pem = dir.resolve("vault-ca.pem");
            String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
            run(keytool, "-genkeypair", "-alias", "vault", "-keyalg", "EC", "-groupname", "secp256r1",
                    "-dname", "CN=vault", "-ext", "SAN=" + san, "-validity", "2",
                    "-keystore", ks.toString(), "-storetype", "PKCS12", "-storepass", "changeit");
            run(keytool, "-exportcert", "-rfc", "-alias", "vault", "-keystore", ks.toString(),
                    "-storepass", "changeit", "-file", pem.toString());
            KeyStore store = KeyStore.getInstance("PKCS12");
            try (InputStream in = java.nio.file.Files.newInputStream(ks)) {
                store.load(in, "changeit".toCharArray());
            }
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(store, "changeit".toCharArray());
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(kmf.getKeyManagers(), null, null);
            return new TestTls(ctx, pem);
        }

        private static void run(String... cmd) throws Exception {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!p.waitFor(180, TimeUnit.SECONDS) || p.exitValue() != 0) {
                throw new IllegalStateException("keytool failed: " + out);
            }
        }
    }

    /** Minimal token-auth Vault: accepts encrypt for any token and returns a well-formed ciphertext. */
    private static final class FakeTokenVault implements AutoCloseable {
        private final HttpServer server;
        volatile boolean sawToken;

        FakeTokenVault() throws IOException {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/", ex -> {
                ex.getRequestBody().readAllBytes();
                sawToken |= VaultClientProbe.TOKEN.equals(ex.getRequestHeaders().getFirst("X-Vault-Token"));
                byte[] b = "{\"data\":{\"ciphertext\":\"vault:v1:AAAA\"}}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, b.length);
                ex.getResponseBody().write(b);
                ex.close();
            });
            server.start();
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    /** A loopback TCP relay that records both directions: the passive observer of the Configd-to-Vault hop. */
    private static final class RecordingRelay implements AutoCloseable {
        private final ServerSocket server;
        private final URI target;
        private final String scheme;
        private final ByteArrayOutputStream captured = new ByteArrayOutputStream();
        private final List<Socket> sockets = new CopyOnWriteArrayList<>();

        RecordingRelay(URI target, String scheme) throws IOException {
            this.target = target;
            this.scheme = scheme;
            this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            Thread.ofVirtual().start(this::acceptLoop);
        }

        String url() {
            return scheme + "://127.0.0.1:" + server.getLocalPort();
        }

        String captured() {
            synchronized (captured) {
                return captured.toString(StandardCharsets.ISO_8859_1);
            }
        }

        int capturedBytes() {
            synchronized (captured) {
                return captured.size();
            }
        }

        int firstByte() {
            synchronized (captured) {
                byte[] b = captured.toByteArray();
                return b.length == 0 ? -1 : b[0] & 0xFF;
            }
        }

        private void acceptLoop() {
            while (true) {
                try {
                    Socket c = server.accept();
                    Socket s = new Socket(target.getHost(), target.getPort());
                    sockets.add(c);
                    sockets.add(s);
                    Thread.ofVirtual().start(() -> pump(c, s));
                    Thread.ofVirtual().start(() -> pump(s, c));
                } catch (IOException e) {
                    return;
                }
            }
        }

        private void pump(Socket from, Socket to) {
            try (InputStream in = from.getInputStream(); OutputStream out = to.getOutputStream()) {
                byte[] buf = new byte[8192];
                for (int n; (n = in.read(buf)) > 0; ) {
                    synchronized (captured) {
                        captured.write(buf, 0, n);
                    }
                    out.write(buf, 0, n);
                    out.flush();
                }
            } catch (IOException ignored) {
                // either side closed
            } finally {
                try {
                    to.shutdownOutput();
                } catch (IOException ignored) {
                    // already closed
                }
            }
        }

        @Override
        public void close() throws IOException {
            server.close();
            for (Socket s : sockets) {
                s.close();
            }
        }
    }
}
