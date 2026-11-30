package io.configd.kms.azure;

import io.configd.common.kms.KmsProvider;
import io.configd.common.kms.KmsProviderContract;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@link KmsProviderContract} for {@code azure-key-vault} against the in-process {@link FakeKeyVault}: real https,
 * the real bearer-challenge handshake, real RSA-OAEP-256 and versioned key identifiers, no Docker, so it runs on
 * every PR. {@code AzureKeyVaultContractIT} runs the same cases against Lowkey Vault.
 */
class AzureKeyVaultProviderContractTest extends KmsProviderContract {

    static final String KEY = "configd-root";
    static final String OTHER_KEY = "configd-other";
    static final String BEARER = "contract-bearer-for-the-fake-vault-0001";
    static final String UNKNOWN_BEARER = "contract-bearer-the-vault-never-issued-02";
    /** The bounded-timeout subject: only {@link #providerAt} endpoints run under it. */
    private static final Duration TIMEOUT = Duration.ofMillis(1000);
    /** Functional cases are not latency tests; a cold first SDK call on a contended box can exceed 1 s. */
    private static final Duration BACKEND_TIMEOUT = Duration.ofSeconds(30);

    private FakeKeyVault kv;
    private final List<TlsRelay> relays = new ArrayList<>();

    @BeforeEach
    void startVault() throws IOException {
        kv = new FakeKeyVault();
        kv.createKey(KEY);
        kv.createKey(OTHER_KEY);
        kv.accept(BEARER);
    }

    @AfterEach
    void stopVault() throws IOException {
        kv.close();
        for (TlsRelay r : relays) {
            r.close();
        }
    }

    /** {@code versions}: the key versions a carrier may name, as the operator lists them in key.versions. */
    private KmsProvider provider(String keyId, String versions, String aad, String bearer, Duration timeout) {
        Map<String, String> m = Providers.settings(keyId, aad, timeout);
        m.put(Providers.P + "key.versions", versions);
        return Providers.withBearer(m, bearer);
    }

    @Override
    protected Set<Capability> capabilities() {
        return EnumSet.allOf(Capability.class);
    }

    @Override
    protected KmsProvider provider() {
        return provider(kv.keyUrl(KEY), kv.versions(KEY), "node-A", BEARER, BACKEND_TIMEOUT);
    }

    @Override
    protected KmsProvider wrongContextProvider() {
        return provider(kv.keyUrl(KEY), kv.versions(KEY), "node-B", BEARER, BACKEND_TIMEOUT);
    }

    @Override
    protected KmsProvider wrongKeyProvider() {
        return provider(kv.keyUrl(OTHER_KEY), kv.versions(OTHER_KEY), "node-A", BEARER, BACKEND_TIMEOUT);
    }

    @Override
    protected KmsProvider badCredentialProvider() {
        return provider(kv.keyUrl(KEY), kv.versions(KEY), "node-A", UNKNOWN_BEARER, BACKEND_TIMEOUT);
    }

    @Override
    protected KmsProvider providerAt(URI endpoint) throws IOException {
        TlsRelay relay = new TlsRelay(endpoint);
        relays.add(relay);
        return provider(relay.uri() + "/keys/" + KEY, Providers.SOME_VERSION, "node-A", BEARER, TIMEOUT);
    }

    @Override
    protected KmsProvider materialEchoingProvider() {
        // The bearer is accepted; only the calls that carry key material echo, token header included.
        kv.echoAfterAuth("wrapKey");
        kv.echoAfterAuth("unwrapKey");
        return provider();
    }

    @Override
    protected Duration configuredTimeout() {
        return TIMEOUT;
    }

    @Override
    protected void rotateBackend() {
        kv.rotate(KEY);
    }

    @Override
    protected Collection<String> knownSecrets() {
        return List.of(BEARER, UNKNOWN_BEARER);
    }
}
