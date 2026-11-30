package io.configd.kms.azure;

import io.configd.common.kms.KmsProvider;
import io.configd.common.kms.KmsUnavailableException;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The claim (Configuration.md, {@code jdk.internal.httpclient.hpack.log.level}; {@link ProviderHttpClient}): the
 * provider's client is pinned to HTTP/1.1, so the JDK's HPACK trace never sees its headers.
 * {@code AzureKeyVaultConfigTest#theProvidersClientIsPinnedToHttp11SoTheHpackHeaderTraceNeverSeesItsHeaders} reads the
 * client's configured version; this checks the wire. A TLS server records the ALPN protocols each ClientHello offers:
 * a client that offers {@code h2} speaks HTTP/2 to any server that accepts it, whatever its configuration says.
 */
class AzureKeyVaultHttp11WireTest {

    @Test
    void theProvidersClientHelloNeverOffersH2() throws Exception {
        List<List<String>> offered = new CopyOnWriteArrayList<>();
        AtomicBoolean running = new AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicInteger handshakes = new java.util.concurrent.atomic.AtomicInteger();
        try (SSLServerSocket server = (SSLServerSocket) TestTls.get().server.getServerSocketFactory()
                .createServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread acceptor = Thread.ofVirtual().start(() -> {
                while (running.get()) {
                    try (SSLSocket s = (SSLSocket) server.accept()) {
                        s.setHandshakeApplicationProtocolSelector((sock, protocols) -> {
                            offered.add(List.copyOf(protocols));
                            return protocols.contains("http/1.1") ? "http/1.1" : "";
                        });
                        s.setSoTimeout(5_000);
                        s.startHandshake();
                        handshakes.incrementAndGet();
                        // No HTTP answer: the client fails its request, which is all this needs.
                    } catch (IOException ignored) {
                        // a handshake the client abandoned, or the socket closed at the end of the test
                    }
                }
            });
            String vault = "https://127.0.0.1:" + server.getLocalPort();

            // Control: a default JDK HttpClient (HTTP/2 preferred) offers h2 to this server, so the capture works.
            try (HttpClient plain = HttpClient.newBuilder().sslContext(trustingTestCa())
                    .proxy(HttpClient.Builder.NO_PROXY).connectTimeout(Duration.ofSeconds(30)).build()) {
                plain.send(HttpRequest.newBuilder(URI.create(vault + "/")).timeout(Duration.ofSeconds(10)).build(),
                        HttpResponse.BodyHandlers.discarding());
            } catch (IOException expected) {
                // the server never answers
            }
            assertTrue(offered.stream().anyMatch(p -> p.contains("h2")),
                    "harness: a default JDK HttpClient did not offer h2, so the check below proves nothing: " + offered);
            offered.clear();
            handshakes.set(0);

            // The provider, against the same server.
            AzureKeyVaultProvider node = Providers.withBearer(Providers.settings(vault + "/keys/custody/"
                    + Providers.SOME_VERSION, "node-A", Duration.ofSeconds(20)), "http11-wire-bearer");
            assertThrows(KmsUnavailableException.class, () -> {
                try (KmsProvider p = node) {
                    p.generateRootKey();
                }
            });
            running.set(false);
            server.close();
            acceptor.join(10_000);
        }
        // A client pinned to HTTP/1.1 may send no ALPN extension at all, so count handshakes rather than offers.
        assertTrue(handshakes.get() > 0, "harness: the provider never completed a TLS handshake with the server");
        assertTrue(offered.stream().noneMatch(p -> p.contains("h2")),
                "the provider's ClientHello offered h2 (ALPN lists seen: " + offered + "): its requests can run over"
                        + " HTTP/2, where -Djdk.internal.httpclient.hpack.log.level prints every header");
    }

    private static SSLContext trustingTestCa() throws Exception {
        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null, null);
        try (InputStream in = Files.newInputStream(TestTls.get().caPem)) {
            trust.setCertificateEntry("ca", CertificateFactory.getInstance("X.509").generateCertificate(in));
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance("PKIX");
        tmf.init(trust);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }
}
