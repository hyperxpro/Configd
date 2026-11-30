package io.configd.kms.azure;

import com.azure.core.util.Context;

import io.configd.common.kms.KmsBootContext;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

/**
 * Child-JVM probe for {@link AzureKeyVaultJvmTlsDebugTest}. Launched with {@code -Djavax.net.debug=...}.
 * {@code <kid> <caPem> <bearer>}: one provider-built wrapKey with a static bearer (the parent's fake vault accepts it),
 * then a config parse for a NON-loopback vault, printing GUARD-ACCEPTED or GUARD-REFUSED.
 */
public final class TlsDebugProbe {

    public static void main(String[] args) throws Exception {
        Map<String, String> settings = Providers.settings(args[0], "node-tls", Duration.ofSeconds(300), Path.of(args[1]));
        AzureKeyVaultConfig cfg = AzureKeyVaultConfig.parse(new MapConfig(settings), new KmsBootContext("n"));
        try (ProviderHttpClient http = ProviderHttpClient.create(cfg)) {
            AzureKeyVaultClient.builder(args[0], new Providers.StaticBearer(args[2]), http, false).buildClient()
                    .wrapKey(AzureKeyVaultClient.ALGORITHM, new byte[32], Context.NONE);
        }
        System.out.println("WRAP-DONE");
        try {
            AzureKeyVaultConfig.parse(new MapConfig(Map.of(AzureKeyVaultConfig.PREFIX + "key.id",
                    "https://configd-review.vault.azure.net/keys/custody/" + Providers.SOME_VERSION)),
                    new KmsBootContext("n"));
            System.out.println("GUARD-ACCEPTED");
        } catch (io.configd.common.config.ConfigException e) {
            System.out.println("GUARD-REFUSED");
        }
    }
}
