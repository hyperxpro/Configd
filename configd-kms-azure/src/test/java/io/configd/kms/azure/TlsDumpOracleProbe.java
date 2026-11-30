package io.configd.kms.azure;

import io.configd.common.kms.JdkHttpClientSwitches;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/**
 * Child-JVM half of {@link JavaxNetDebugOracleTest}, launched with one {@code -Djavax.net.debug=...} value.
 * {@code <url> <caPem> <bearer>}: one plain JDK HttpClient request over TLS carrying {@code Authorization: Bearer
 * <bearer>}, then {@code DETECTED=<true|false>}: whether the providers' shared guard
 * ({@link JdkHttpClientSwitches#tlsPlaintextDumpEnabled}) reads this JVM as dumping TLS plaintext.
 */
public final class TlsDumpOracleProbe {

    private TlsDumpOracleProbe() {
    }

    public static void main(String[] args) throws Exception {
        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null, null);
        try (InputStream in = Files.newInputStream(Path.of(args[1]))) {
            trust.setCertificateEntry("ca", CertificateFactory.getInstance("X.509").generateCertificate(in));
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance("PKIX");
        tmf.init(trust);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        try (HttpClient c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).sslContext(ctx)
                .proxy(HttpClient.Builder.NO_PROXY).connectTimeout(Duration.ofSeconds(60)).build()) {
            c.send(HttpRequest.newBuilder(URI.create(args[0])).header("Authorization", "Bearer " + args[2]).GET()
                    .timeout(Duration.ofSeconds(120)).build(), HttpResponse.BodyHandlers.discarding());
        }
        System.out.println("SENT");
        System.out.println("DETECTED=" + JdkHttpClientSwitches.tlsPlaintextDumpEnabled(JdkHttpClientSwitches.process()));
    }
}
