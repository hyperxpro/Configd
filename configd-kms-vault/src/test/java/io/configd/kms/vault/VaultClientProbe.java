package io.configd.kms.vault;

import io.configd.common.kms.KmsBootContext;
import io.configd.common.kms.KmsProvider;

import java.util.HashMap;
import java.util.Map;

/**
 * Child-JVM probe for {@link VaultTransportAndSecretHygieneTest}: runs ONLY the client side of a Vault
 * provider against an address served by the parent JVM, so whatever this process logs is the client's alone.
 * It exists because the JDK reads {@code jdk.httpclient.HttpClient.log} once, at class initialisation, so a
 * test that needs it set must run in a fresh JVM.
 *
 * <pre>
 *   args: token address
 *   token auth, provision once; stderr carries the provider's warnings and any JDK HttpClient logging
 * </pre>
 */
public final class VaultClientProbe {

    static final String TOKEN = "hvs.probe-static-token-SENTINEL-0005";

    public static void main(String[] args) throws Exception {
        if (args.length == 3 && args[0].equals("guard")) {
            guard(args[1], args[2]);
            return;
        }
        if (args.length == 3 && args[0].equals("pin")) {
            pin(args[1], args[2]);
            return;
        }
        if (args.length != 2 || !args[0].equals("token")) {
            throw new IllegalArgumentException("usage: VaultClientProbe token <address>");
        }
        Map<String, String> m = new HashMap<>();
        m.put("configd.kms.vault.address", args[1]);
        m.put("configd.kms.vault.transit.mount", "transit");
        m.put("configd.kms.vault.transit.key.name", "configd-root-kek");
        m.put("configd.kms.vault.timeout.ms", "60000");
        m.put("configd.kms.vault.auth.method", "token");
        m.put("configd.kms.vault.auth.token", TOKEN);
        VaultConfig cfg = VaultConfig.parse(new MapConfig(m), new KmsBootContext("node-A"));
        try (KmsProvider p = new VaultTransitKmsProvider(cfg)) {
            p.generateRootKey().rootKey().destroy();
        }
    }

    private static Map<String, String> tokenConfig(String address) {
        Map<String, String> m = new HashMap<>();
        m.put("configd.kms.vault.address", address);
        m.put("configd.kms.vault.transit.mount", "transit");
        m.put("configd.kms.vault.transit.key.name", "configd-root-kek");
        m.put("configd.kms.vault.timeout.ms", "60000");
        m.put("configd.kms.vault.auth.method", "token");
        m.put("configd.kms.vault.auth.token", TOKEN);
        return m;
    }

    /**
     * {@code guard <property> <address>}: launched with {@code -D<property>=...}; clears the live property and parses
     * a config. The JDK read the switch once, so it is still in force: GUARD-REFUSED if the provider still refuses.
     */
    private static void guard(String property, String address) {
        System.clearProperty(property);
        try {
            VaultConfig.parse(new MapConfig(tokenConfig(address)), new KmsBootContext("node-A"));
            System.out.println("GUARD-ACCEPTED");
        } catch (io.configd.common.config.ConfigException e) {
            System.out.println("GUARD-REFUSED " + e.getMessage());
        }
    }

    /**
     * {@code pin <https url> <caPem>}: launched with {@code -Djdk.internal.httpclient.disableHostnameVerification}; the
     * server's certificate is trusted but names another host. A plain JDK client connects (CONTROL-CONNECTED); the
     * provider's client must refuse (PIN-REFUSED).
     */
    private static void pin(String url, String caPem) throws Exception {
        java.security.KeyStore ks = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType());
        ks.load(null, null);
        try (java.io.InputStream in = java.nio.file.Files.newInputStream(java.nio.file.Path.of(caPem))) {
            ks.setCertificateEntry("ca", java.security.cert.CertificateFactory.getInstance("X.509")
                    .generateCertificate(in));
        }
        javax.net.ssl.TrustManagerFactory tmf = javax.net.ssl.TrustManagerFactory.getInstance("PKIX");
        tmf.init(ks);
        javax.net.ssl.SSLContext ctx = javax.net.ssl.SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        try (java.net.http.HttpClient plain = java.net.http.HttpClient.newBuilder().sslContext(ctx)
                .proxy(java.net.http.HttpClient.Builder.NO_PROXY).build()) {
            plain.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(url)).build(),
                    java.net.http.HttpResponse.BodyHandlers.discarding());
            System.out.println("CONTROL-CONNECTED");
        } catch (java.io.IOException e) {
            System.out.println("CONTROL-REFUSED " + e.getClass().getName());
        }
        Map<String, String> m = tokenConfig(url);
        m.put("configd.kms.vault.tls.ca.file", caPem);
        // A loopback address, which the refusal exempts: this mode tests the client's pin, not the refusal.
        try (VaultTransitClient client = new VaultTransitClient(VaultConfig.parse(new MapConfig(m),
                new KmsBootContext("node-A")))) {
            client.encrypt(client.login(), new byte[32]);
            System.out.println("PIN-CONNECTED");
        } catch (RuntimeException e) {
            System.out.println("PIN-REFUSED " + e.getMessage());
        }
    }

    private VaultClientProbe() {
    }
}
