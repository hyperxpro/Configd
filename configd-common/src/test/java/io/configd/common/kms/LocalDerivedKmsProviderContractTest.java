package io.configd.common.kms;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * {@link KmsProviderContract} for the built-in {@code local} provider. It has no network and its carrier is
 * a non-secret re-derivation descriptor rather than a seal, so it declares no capabilities: the
 * network, rotation and authenticated-carrier cases report as skipped, and round-trip, foreign-carrier
 * refusal and secret hygiene run.
 */
class LocalDerivedKmsProviderContractTest extends KmsProviderContract {

    private static final byte[] SIGNING_KEY = new byte[64];
    private static final byte[] SALT = "signing-key-id-0001".getBytes(StandardCharsets.UTF_8);

    static {
        new SecureRandom().nextBytes(SIGNING_KEY);
    }

    @Override
    protected Set<Capability> capabilities() {
        return Set.of();
    }

    @Override
    protected KmsProvider provider() {
        return new LocalDerivedKmsProvider(SIGNING_KEY, SALT, "kid", 1);
    }

    @Override
    protected Collection<byte[]> knownSecretBytes() {
        return List.of(SIGNING_KEY);
    }

    @Override
    protected Class<? extends Exception> foreignCarrierRejection() {
        return IllegalArgumentException.class;
    }
}
