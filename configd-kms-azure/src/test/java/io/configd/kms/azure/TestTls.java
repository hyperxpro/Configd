package io.configd.kms.azure;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/**
 * One throwaway self-signed TLS identity for {@code 127.0.0.1} and {@code localhost}, made once per test JVM with the
 * JDK's own keytool. Every in-process https fixture (fake Key Vault, fake Entra ID, the TLS relay) serves it, and the
 * providers under test trust it through {@code tls.ca.file}: the Azure SDK refuses to send a bearer token over plain
 * http, so the fixtures cannot be plain http.
 */
final class TestTls {

    private static TestTls instance;

    final SSLContext server;
    final Path caPem;

    private TestTls(SSLContext server, Path caPem) {
        this.server = server;
        this.caPem = caPem;
    }

    static synchronized TestTls get() {
        if (instance == null) {
            try {
                instance = create(Files.createTempDirectory("configd-azure-tls"));
            } catch (Exception e) {
                throw new IllegalStateException("could not create the test TLS identity", e);
            }
        }
        return instance;
    }

    private static TestTls create(Path dir) throws Exception {
        return create(dir, "dns:localhost,ip:127.0.0.1");
    }

    /** A separate identity for {@code san} (keytool -ext SAN syntax), e.g. one that does not name the host. */
    static TestTls forSan(Path dir, String san) throws Exception {
        return create(dir, san);
    }

    private static TestTls create(Path dir, String san) throws Exception {
        dir.toFile().deleteOnExit();
        Path ks = dir.resolve("fixture.p12");
        Path pem = dir.resolve("fixture-ca.pem");
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        run(keytool, "-genkeypair", "-alias", "fixture", "-keyalg", "EC", "-groupname", "secp256r1",
                "-dname", "CN=fixture", "-ext", "SAN=" + san, "-validity", "2",
                "-keystore", ks.toString(), "-storetype", "PKCS12", "-storepass", "changeit");
        run(keytool, "-exportcert", "-rfc", "-alias", "fixture", "-keystore", ks.toString(),
                "-storepass", "changeit", "-file", pem.toString());
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(ks)) {
            store.load(in, "changeit".toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(store, "changeit".toCharArray());
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        ks.toFile().deleteOnExit();
        pem.toFile().deleteOnExit();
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
