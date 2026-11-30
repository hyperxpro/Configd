package io.configd.kms.azure;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.time.Duration;
import java.util.Base64;
import java.util.Collections;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/**
 * A pinned Lowkey Vault container plus the in-process {@link FakeEntra} its workload-identity token comes from,
 * for the container ITs.
 *
 * <p>What Lowkey Vault is and is not (7.4.30, README at github.com/nagyesta/lowkey-vault): it implements the keys
 * API including RSA-OAEP-256 wrap and unwrap, versions and rotation, and answers the bearer challenge, but it accepts
 * ANY bearer token and has no RBAC, so it cannot judge credentials or permissions; and it maps wrap/unwrap onto its
 * encrypt/decrypt operations, so its keys need those key_ops too. It serves https only, with a self-signed
 * certificate for {@code localhost} that it publishes on its metadata port; with relaxed port matching the vault is
 * {@code https://localhost:<mapped port>}.
 */
final class LowkeyVaultFixture implements AutoCloseable {

    static final String IMAGE = "nagyesta/lowkey-vault:7.4.30";
    static final String TENANT = FakeKeyVault.TENANT;
    static final String CLIENT = "66666666-7777-8888-9999-000000000000";
    private static final String API = "?api-version=7.6";
    private static final Pattern KID = Pattern.compile("\"kid\"\\s*:\\s*\"([^\"]+)\"");

    private final GenericContainer<?> container;
    private final Forward forward;
    private final URI vault;
    private final Path caPem;
    private final HttpClient admin;
    private final FakeEntra entra;
    private final String assertion;
    private final java.util.Map<String, java.util.List<String>> versions = new java.util.HashMap<>();

    private LowkeyVaultFixture(GenericContainer<?> container, Forward forward, URI vault, Path caPem, HttpClient admin,
                               FakeEntra entra, String assertion) {
        this.container = container;
        this.forward = forward;
        this.vault = vault;
        this.caPem = caPem;
        this.admin = admin;
        this.entra = entra;
        this.assertion = assertion;
    }

    static LowkeyVaultFixture start(Path dir) throws Exception {
        GenericContainer<?> c = new GenericContainer<>(DockerImageName.parse(IMAGE))
                .withExposedPorts(8443, 8080)
                .withEnv("LOWKEY_ARGS", "--LOWKEY_VAULT_RELAXED_PORTS=true")
                .waitingFor(Wait.forHttp("/ping").forPort(8080).forStatusCode(200))
                .withStartupTimeout(Duration.ofMinutes(3));
        c.start();
        Forward forward = null;
        try {
            String host = c.getHost();
            int port = c.getMappedPort(8443);
            if (!AmbientIdentity.isLoopbackHost(host)) {
                // A remote Docker host: the certificate and the vault name are both "localhost", so tunnel there.
                forward = new Forward(host, port);
                port = forward.port();
            }
            HttpClient plain = HttpClient.newHttpClient();
            URI meta = URI.create("http://" + host + ":" + c.getMappedPort(8080) + "/metadata/default-cert/");
            byte[] p12 = plain.send(HttpRequest.newBuilder(meta.resolve("lowkey-vault.p12")).build(),
                    HttpResponse.BodyHandlers.ofByteArray()).body();
            String password = plain.send(HttpRequest.newBuilder(meta.resolve("password")).build(),
                    HttpResponse.BodyHandlers.ofString()).body().trim();
            KeyStore ks = KeyStore.getInstance("PKCS12");
            ks.load(new ByteArrayInputStream(p12), password.toCharArray());
            StringBuilder pem = new StringBuilder();
            KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
            trust.load(null, null);
            int i = 0;
            for (String alias : Collections.list(ks.aliases())) {
                Certificate cert = ks.getCertificate(alias);
                if (cert != null) {
                    trust.setCertificateEntry("lowkey-" + i++, cert);
                    pem.append("-----BEGIN CERTIFICATE-----\n")
                            .append(Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                                    .encodeToString(cert.getEncoded()))
                            .append("\n-----END CERTIFICATE-----\n");
                }
            }
            // One bundle for the provider's tls.ca.file: Lowkey's certificate and the fake Entra endpoint's.
            pem.append(Files.readString(TestTls.get().caPem));
            Path bundle = dir.resolve("lowkey-and-entra-ca.pem");
            Files.writeString(bundle, pem);
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(trust);
            SSLContext ssl = SSLContext.getInstance("TLS");
            ssl.init(null, tmf.getTrustManagers(), null);
            HttpClient admin = HttpClient.newBuilder().sslContext(ssl).proxy(HttpClient.Builder.NO_PROXY).build();
            String assertion = FakeEntra.fakeJwt("system:serviceaccount:configd:configd-node");
            FakeEntra entra = new FakeEntra(TENANT, CLIENT, assertion, "lowkey-ignores-this-bearer-0001");
            return new LowkeyVaultFixture(c, forward, URI.create("https://localhost:" + port), bundle, admin, entra,
                    assertion);
        } catch (Exception e) {
            if (forward != null) {
                forward.close();
            }
            c.stop();
            throw e;
        }
    }

    /** Creates an RSA key and returns its unversioned identifier. */
    String createKey(String name) throws IOException, InterruptedException {
        record(name, post("/keys/" + name + "/create", "{\"kty\":\"RSA\",\"key_size\":2048,"
                + "\"key_ops\":[\"wrapKey\",\"unwrapKey\",\"sign\",\"verify\",\"encrypt\",\"decrypt\"]}"));
        return vault + "/keys/" + name;
    }

    /** Adds a version; returns its kid. */
    String rotate(String name) throws IOException, InterruptedException {
        return record(name, post("/keys/" + name + "/rotate", ""));
    }

    /** Every version this fixture created for {@code name}, comma-separated: what an operator lists in key.versions. */
    synchronized String versions(String name) {
        return String.join(",", versions.getOrDefault(name, java.util.List.of()));
    }

    private synchronized String record(String name, String kid) {
        if (kid == null) {
            throw new IllegalStateException("Lowkey Vault reported no kid for " + name);
        }
        versions.computeIfAbsent(name, n -> new java.util.ArrayList<>()).add(kid.substring(kid.lastIndexOf('/') + 1));
        return kid;
    }

    private String post(String path, String json) throws IOException, InterruptedException {
        HttpResponse<String> r = admin.send(HttpRequest.newBuilder(URI.create(vault + path + API))
                .header("Authorization", "Bearer fixture").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) {
            throw new IllegalStateException("Lowkey Vault " + path + " answered " + r.statusCode() + ": " + r.body());
        }
        Matcher m = KID.matcher(r.body());
        return m.find() ? m.group(1) : null;
    }

    Path caPem() {
        return caPem;
    }

    URI entraAuthorityHost() {
        return entra.authorityHost();
    }

    FakeEntra entra() {
        return entra;
    }

    /** Writes the projected service-account token Entra accepts; returns its path. */
    Path writeAssertion(Path dir) throws IOException {
        Path f = dir.resolve("azure-identity-token");
        Files.writeString(f, assertion);
        return f;
    }

    /** Writes a token Entra rejects, as a federated credential for another subject would be. */
    Path writeForeignAssertion(Path dir) throws IOException {
        Path f = dir.resolve("foreign-azure-identity-token");
        Files.writeString(f, FakeEntra.fakeJwt("system:serviceaccount:other:intruder"));
        return f;
    }

    @Override
    public void close() {
        entra.close();
        if (forward != null) {
            forward.close();
        }
        container.stop();
    }

    /** A plain loopback TCP forward to a remote Docker host's mapped port. */
    private static final class Forward implements AutoCloseable {

        private final ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());

        Forward(String host, int port) throws IOException {
            Thread.ofVirtual().start(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket in = server.accept();
                        Socket out = new Socket(host, port);
                        Thread.ofVirtual().start(() -> pipe(in, out));
                        Thread.ofVirtual().start(() -> pipe(out, in));
                    } catch (IOException e) {
                        return;
                    }
                }
            });
        }

        int port() {
            return server.getLocalPort();
        }

        private static void pipe(Socket from, Socket to) {
            try (InputStream i = from.getInputStream(); OutputStream o = to.getOutputStream()) {
                i.transferTo(o);
            } catch (IOException ignored) {
                // closed
            }
        }

        @Override
        public void close() {
            try {
                server.close();
            } catch (IOException ignored) {
                // best effort
            }
        }
    }
}
