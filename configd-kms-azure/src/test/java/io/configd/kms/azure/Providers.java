package io.configd.kms.azure;

import com.azure.core.credential.AccessToken;
import com.azure.core.credential.TokenCredential;
import com.azure.core.credential.TokenRequestContext;

import io.configd.common.kms.KmsBootContext;

import reactor.core.publisher.Mono;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;

/** Builds providers for the tests: test TLS trust, an injected bearer, everything else production. */
final class Providers {

    static final String P = AzureKeyVaultConfig.PREFIX;

    private Providers() {
    }

    /** The settings a loopback fixture needs: its key, the test CA, and no challenge-resource check. */
    static Map<String, String> settings(String keyId, String aad, Duration timeout) {
        return settings(keyId, aad, timeout, TestTls.get().caPem);
    }

    static Map<String, String> settings(String keyId, String aad, Duration timeout, Path caPem) {
        Map<String, String> m = new HashMap<>();
        m.put(P + "key.id", keyId);
        m.put(P + "aad.context", aad);
        m.put(P + "timeout.ms", Long.toString(timeout.toMillis()));
        m.put(P + "tls.ca.file", caPem.toString());
        m.put(P + "challenge.resource.verification", "false");
        return m;
    }

    static AzureKeyVaultConfig config(Map<String, String> settings) {
        return AzureKeyVaultConfig.parse(new MapConfig(settings), new KmsBootContext("node-default"));
    }

    static AzureKeyVaultProvider withBearer(Map<String, String> settings, String bearer) {
        return new AzureKeyVaultProvider(config(settings), http -> new StaticBearer(bearer), new SecureRandom());
    }

    static AzureKeyVaultProvider withCredential(Map<String, String> settings, TokenCredential credential) {
        return new AzureKeyVaultProvider(config(settings), http -> credential, new SecureRandom());
    }

    /** A credential that always issues the same bearer, like a token cache that never expires. */
    record StaticBearer(String bearer) implements TokenCredential {

        @Override
        public Mono<AccessToken> getToken(TokenRequestContext request) {
            return Mono.just(getTokenSync(request));
        }

        @Override
        public AccessToken getTokenSync(TokenRequestContext request) {
            return new AccessToken(bearer, OffsetDateTime.now().plusHours(1));
        }

        @Override
        public String toString() {
            return "StaticBearer[redacted]";
        }
    }
}
