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

    private VaultClientProbe() {
    }
}
