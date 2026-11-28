package io.configd.common.kms;

import java.util.Objects;

/**
 * The non-secret, boot-time context a {@link KmsProviderFactory} needs to construct a provider that
 * is not derivable from {@link io.configd.common.config.ConfigSource} alone.
 *
 * <p>Today that is exactly one thing: the identity an external custodian binds the seal to as AEAD
 * associated data. The server passes the cluster signing key's id, which every node of a cluster
 * shares, so by default the binding is per cluster: a carrier moved to another cluster fails to
 * unseal, but one moved between nodes of the same cluster unseals (and is then refused by that
 * node's keyring MAC, because each node seals its own custody secret). A provider lets the operator
 * set a per-node value through its own config key (e.g. {@code configd.kms.vault.aad.context}); this
 * is the default when they do not. It is never key material.
 *
 * <p>The built-in {@code local} provider needs no context (its custody secret is the already-loaded
 * signing key), so it does not go through a factory at all - this carrier exists for the external
 * providers the SPI is genuinely wired for.
 *
 * @param nodeId the non-secret identity to bind the seal to: the cluster signing key's id unless a
 *               provider's {@code aad.context} overrides it
 */
public record KmsBootContext(String nodeId) {

    public KmsBootContext {
        Objects.requireNonNull(nodeId, "nodeId");
        if (nodeId.isBlank()) {
            throw new IllegalArgumentException("nodeId must not be blank");
        }
    }
}
