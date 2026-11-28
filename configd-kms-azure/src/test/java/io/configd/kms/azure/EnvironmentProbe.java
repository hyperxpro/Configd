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

    /** Forces every SDK logger on, so only the pipeline's own log level decides what is logged. */
    private static void unsilence() {
        for (String name : AzureSdkLogging.silencedLoggerNames()) {
            Logger.getLogger(name).setLevel(Level.ALL);
        }
    }
}
