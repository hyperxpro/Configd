package io.configd.kms.azure;

import com.azure.core.http.policy.HttpLogOptions;
import com.azure.core.util.Context;
import com.azure.security.keyvault.keys.cryptography.CryptographyClientBuilder;

import io.configd.common.kms.KmsBootContext;
import io.configd.common.kms.KmsProvider;

import java.util.Base64;
import java.util.Map;
import java.util.logging.ConsoleHandler;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * Runs in a child JVM that {@link AzureKeyVaultEnvironmentTest} starts with Azure environment variables set, because
 * azure-core and msal4j read them from the real process environment.
 *
 * <ul>
 *   <li>{@code logging <kid> <caPem> <bearer> <marker-b64url>}: wraps the marker once through a pipeline built the
 *       SDK's default way and once through the provider's builder, with every SDK logger forced to ALL. Each line
 *       the SDK logs is printed with its pipeline's label, so the parent sees whether the marker was logged.</li>
 *   <li>{@code roundtrip <kid> <caPem>}: the production provider with the production credential chain (managed
 *       identity from the environment), generate then unwrap; prints ROUNDTRIP-OK.</li>
 * </ul>
 */
public final class EnvironmentProbe {

    private static volatile String label = "none";

    public static void main(String[] args) throws Exception {
        Logger root = Logger.getLogger("");
        for (Handler h : root.getHandlers()) {
            root.removeHandler(h);
        }
        Handler print = new ConsoleHandler() {
            @Override
            public synchronized void publish(LogRecord r) {
                System.out.println("LOG[" + label + "] " + r.getLoggerName() + " " + r.getMessage() + " "
                        + java.util.Arrays.toString(r.getParameters()));
            }
        };
        print.setLevel(Level.ALL);
        root.addHandler(print);
        root.setLevel(Level.ALL);
        if (args[0].equals("guard")) {
            guard(args[1], args[2]);
            return;
        }
        if (args[0].equals("pin")) {
            pin(args[1], args[2]);
            return;
        }
        Map<String, String> settings = Providers.settings(args[1], "node-env", java.time.Duration.ofSeconds(60),
                java.nio.file.Path.of(args[2]));
        AzureKeyVaultConfig cfg = AzureKeyVaultConfig.parse(new MapConfig(settings), new KmsBootContext("n"));
        if (args[0].equals("logging")) {
            byte[] marker = Base64.getUrlDecoder().decode(args[4]);
            try (ProviderHttpClient http = ProviderHttpClient.create(cfg)) {
                Providers.StaticBearer bearer = new Providers.StaticBearer(args[3]);
                label = "sdk-default";
                CryptographyClientBuilder sdkDefault = new CryptographyClientBuilder().keyIdentifier(args[1])
                        .credential(bearer).httpClient(http).disableKeyCaching().disableChallengeResourceVerification()
                        .httpLogOptions(new HttpLogOptions());
                unsilence();
                sdkDefault.buildClient().wrapKey(AzureKeyVaultClient.ALGORITHM, marker, Context.NONE);
                label = "provider";
                CryptographyClientBuilder provider = AzureKeyVaultClient.builder(args[1], bearer, http, false);
                unsilence();
                provider.buildClient().wrapKey(AzureKeyVaultClient.ALGORITHM, marker, Context.NONE);
            }
            System.out.println("LOGGING-DONE");
        } else {
            try (KmsProvider p = new AzureKeyVaultProvider(cfg)) {
                KmsProvider.Provisioned prov = p.generateRootKey();
                p.unwrap(prov.wrapped());
            }
            System.out.println("ROUNDTRIP-OK");
        }
    }

    /**
     * {@code guard <property> <keyId>}: launched with {@code -D<property>=...}; clears the live property, as code that
     * set and used it and then tidied up would, and parses a config. The JDK read the switch once, so it is still in
     * force: prints GUARD-REFUSED if the provider still refuses, GUARD-ACCEPTED if the cleared property fooled it.
     */
    private static void guard(String property, String keyId) {
        System.clearProperty(property);
        try {
            AzureKeyVaultConfig.parse(new MapConfig(Map.of(AzureKeyVaultConfig.PREFIX + "key.id", keyId,
                    AzureKeyVaultConfig.PREFIX + "key.versions", Providers.SOME_VERSION)), new KmsBootContext("n"));
            System.out.println("GUARD-ACCEPTED");
        } catch (io.configd.common.config.ConfigException e) {
            System.out.println("GUARD-REFUSED " + e.getMessage());
        }
    }

    /**
     * {@code pin <https url> <caPem>}: launched with {@code -Djdk.internal.httpclient.disableHostnameVerification};
     * the server's certificate is trusted but names another host. A plain JDK client connects (CONTROL-CONNECTED: the
     * switch is in force); the provider's client must refuse (PIN-REFUSED) because it pins verification itself.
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
        Map<String, String> settings = Providers.settings(url + "/keys/k/" + Providers.SOME_VERSION, "n",
                java.time.Duration.ofSeconds(30),
                java.nio.file.Path.of(caPem));
        // A loopback vault, which the refusal exempts: this mode tests the client's pin, not the refusal.
        AzureKeyVaultConfig cfg = AzureKeyVaultConfig.parse(new MapConfig(settings), new KmsBootContext("n"));
        try (ProviderHttpClient http = ProviderHttpClient.create(cfg)) {
            http.sendSync(new com.azure.core.http.HttpRequest(com.azure.core.http.HttpMethod.GET, url), Context.NONE)
                    .close();
            System.out.println("PIN-CONNECTED");
        } catch (RuntimeException e) {
            System.out.println("PIN-REFUSED " + e.getClass().getName());
        }
    }

    /** Forces every SDK logger on, so only the pipeline's own log level decides what is logged. */
    private static void unsilence() {
        for (String name : AzureSdkLogging.silencedLoggerNames()) {
            Logger.getLogger(name).setLevel(Level.ALL);
        }
    }
}
