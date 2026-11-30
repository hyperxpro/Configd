package io.configd.kms.azure;

import io.configd.common.kms.KeyId;
import io.configd.common.kms.KmsProvider;
import io.configd.common.kms.KmsUnavailableException;
import io.configd.common.kms.RootKey;
import io.configd.common.kms.WrappedKey;

import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;

import javax.crypto.AEADBadTagException;

/**
 * An Azure Key Vault RSA key as seal custodian for the per-node keyring-custody secret. A Key Vault outage, a
 * credential failure or any SDK failure is a {@link KmsUnavailableException}: fail closed.
 *
 * <h2>Why a local AES-GCM layer</h2>
 * Key Vault's RSA {@code wrapKey} takes no associated data, so on its own it could not bind a carrier to the node
 * the way the Vault and AWS providers do. Each seal therefore draws a fresh 256-bit K, has Key Vault wrap K with
 * RSA-OAEP-256, and seals the custody secret locally with AES-256-GCM under K, with {@code aad.context} (and the
 * rest of the carrier) as associated data ({@link SealedCarrier}). Unseal is the reverse. The custody secret itself
 * never leaves the process. This provider's own arrays holding K are wiped after each seal or unseal, but copies it
 * cannot reach outlive them until garbage collection: the Azure SDK's JSON request and response bodies (K in base64url)
 * and the JCA's {@code SecretKeySpec}.
 *
 * <h2>Why the carrier is signed</h2>
 * RSA-OAEP wrap is a public-key operation, so a carrier wrapped and sealed by anyone holding the public key would
 * otherwise unseal to a custody secret of their choosing. Each seal therefore has Key Vault sign the carrier (PS256,
 * the same key version's private half), and each unseal verifies that signature against the version's public key
 * before anything is unwrapped. Signing with the custody key itself, not a second key, keeps "can forge a carrier"
 * equal to "holds keys/sign on the custody key": one Key Vault object gates sealing, signing and unwrapping, and one
 * version rotation moves all three. RSA-OAEP decryption and RSA-PSS signing with Key Vault applying the padding are
 * not oracles for each other, so sharing the key costs no known security, at the price of the single-purpose-key
 * guidance in NIST SP 800-57.
 *
 * <h2>Why the versions are pinned</h2>
 * The signature proves that a holder of the private half of the version the carrier names sealed it. Key Vault
 * signs only for principals allowed keys/sign, but a principal allowed to import a version (keys/import, BYOK)
 * chose that version's key pair and holds its private half, so it can sign locally without ever calling Key Vault.
 * Key Vault reports nothing that tells an imported version from a generated one. A carrier may therefore name only a
 * version the configuration lists ({@code key.id}'s version and {@code key.versions}), checked before any request,
 * and sealing refuses a current version the list does not name. The list lives in configuration, outside the data
 * directory a planted carrier is written to.
 *
 * <h2>Carrier</h2>
 * {@link KeyId#reference()} is the versioned key identifier ({@code kid}) Key Vault reports for the wrap, also
 * recorded inside the blob. Unseal names exactly that version. A rotation adds a version, which an unversioned
 * {@code key.id} seals under only once {@code key.versions} lists it. Disabling or purging an old version, or
 * dropping it from the list, makes every carrier sealed under it unopenable until that version is enabled and listed
 * again: the server never re-seals a carrier on its own.
 * The keyring term stays {@value #CUSTODY_TERM}: a Key Vault version is a 32-hex-digit string, not an integer.
 *
 * <h2>healthCheck</h2>
 * A no-op. Key Vault has no unauthenticated reachability probe; an authenticated one would cost a token exchange and
 * a request to learn what the unseal that follows reports anyway, with the same fail-closed mapping.
 */
public final class AzureKeyVaultProvider implements KmsProvider {

    static final String TYPE = "azure-key-vault";
    private static final int CUSTODY_TERM = 1;

    private final AzureKeyVaultConfig cfg;
    private final AzureKeyVaultClient.Credentials credentials;
    private final SecureRandom rng;

    /** Production wiring: a fresh credential chain per operation, nothing held between calls. */
    public AzureKeyVaultProvider(AzureKeyVaultConfig cfg) {
        this(cfg, http -> AzureCredentialChain.create(http, cfg, AmbientIdentity.process()), new SecureRandom());
    }

    AzureKeyVaultProvider(AzureKeyVaultConfig cfg, AzureKeyVaultClient.Credentials credentials, SecureRandom rng) {
        this.cfg = Objects.requireNonNull(cfg, "cfg");
        this.credentials = Objects.requireNonNull(credentials, "credentials");
        this.rng = Objects.requireNonNull(rng, "rng");
    }

    @Override
    public String type() {
        return TYPE;
    }

    /** The configured key (possibly without a version); a carrier records the exact version instead. */
    @Override
    public KeyId currentKeyId() {
        return new KeyId(TYPE, cfg.keyId().toString(), CUSTODY_TERM);
    }

    @Override
    public Provisioned generateRootKey() throws KmsUnavailableException {
        byte[] secret = new byte[SealedCarrier.SECRET_BYTES];
        rng.nextBytes(secret);
        try {
            WrappedKey wrapped = seal(secret, "provision (wrapKey)");
            return new Provisioned(new RootKey(secret, wrapped.keyId()), wrapped);
        } finally {
            Arrays.fill(secret, (byte) 0);
        }
    }

    @Override
    public WrappedKey wrap(RootKey rootKey) throws KmsUnavailableException {
        byte[] secret = rootKey.withMaterial(byte[]::clone);
        try {
            if (secret.length != SealedCarrier.SECRET_BYTES) {
                throw new KmsUnavailableException("this provider seals " + SealedCarrier.SECRET_BYTES
                        + "-byte custody secrets, not " + secret.length + " bytes (no Key Vault request was made)");
            }
            return seal(secret, "re-seal (wrapKey)");
        } finally {
            Arrays.fill(secret, (byte) 0);
        }
    }

    private WrappedKey seal(byte[] secret, String op) throws KmsUnavailableException {
        byte[] k = new byte[SealedCarrier.KEY_BYTES];
        byte[] nonce = new byte[SealedCarrier.NONCE_BYTES];
        rng.nextBytes(k);
        rng.nextBytes(nonce);
        try (AzureKeyVaultClient client = new AzureKeyVaultClient(cfg, credentials)) {
            AzureKeyVaultClient.Wrapped w = client.wrap(k);
            SealedCarrier unsigned = SealedCarrier.seal(w.kid(), w.wrappedKey(), k, nonce, secret, cfg.aadContext());
            SealedCarrier carrier = unsigned.withSignature(
                    client.sign(w.kid(), unsigned.signingDigest(cfg.aadContext())));
            KeyId keyId = new KeyId(TYPE, w.kid().toString(), CUSTODY_TERM);
            return new WrappedKey(keyId, carrier.encode(), sealContext(w.kid()));
        } catch (AzureKeyVaultException e) {
            throw unavailable(op, e);
        } finally {
            Arrays.fill(k, (byte) 0);
        }
    }

    @Override
    public RootKey unwrap(WrappedKey wrapped) throws KmsUnavailableException {
        String sealedBy = wrapped.keyId().providerType();
        if (!TYPE.equals(sealedBy)) {
            throw new KmsUnavailableException("refusing to unseal a carrier sealed by KMS provider '" + sealedBy
                    + "' with provider '" + TYPE + "': only the provider that sealed a carrier can unseal it"
                    + " (no Key Vault request was made)");
        }
        // Local file bytes are vetted here, before any I/O: Key Vault should never be the first line of defence.
        KeyVaultKeyId reference;
        try {
            reference = KeyVaultKeyId.parse(wrapped.keyId().reference());
        } catch (IllegalArgumentException e) {
            throw refused("the sealed carrier's key reference is not a Key Vault key identifier, so it was not"
                    + " written by this provider");
        }
        SealedCarrier carrier;
        try {
            carrier = SealedCarrier.decode(wrapped.ciphertext());
        } catch (IllegalArgumentException e) {
            throw refused("the sealed carrier is not this provider's format: " + e.getMessage());
        }
        if (!carrier.kid().sameVersion(reference)) {
            throw refused("the sealed carrier's blob names another key version than its key reference");
        }
        if (!carrier.kid().sameKey(cfg.keyId())) {
            throw refused("the carrier was sealed under " + carrier.kid() + ", but " + AzureKeyVaultConfig.PREFIX
                    + AzureKeyVaultConfig.KEY_ID + " is " + cfg.keyId() + ": a carrier only unseals with the key that"
                    + " sealed it (re-seal it to move custody to another key or vault)");
        }
        if (!cfg.accepts(carrier.kid())) {
            // Before any request: the signature proves only that a holder of this version's private half sealed the
            // carrier, and whoever imported a version holds its private half without ever calling Key Vault.
            throw refused("the carrier names version " + carrier.kid().version() + " of " + cfg.keyId() + ", which is"
                    + " not one this node accepts (" + AzureKeyVaultConfig.PREFIX + AzureKeyVaultConfig.KEY_ID + " and "
                    + AzureKeyVaultConfig.PREFIX + AzureKeyVaultConfig.KEY_VERSIONS + "): list it only if that version"
                    + " was created in Key Vault for this key's custody");
        }
        byte[] k = null;
        byte[] secret = null;
        try (AzureKeyVaultClient client = new AzureKeyVaultClient(cfg, credentials)) {
            // Before anything is unwrapped: RSA-OAEP wrap is a public-key operation, so without this check anyone
            // who can read the public key could mint a carrier holding a custody secret of their own choosing.
            if (!carrier.signatureVerifies(client.publicKey(carrier.kid()), cfg.aadContext())) {
                throw new KmsUnavailableException("the sealed carrier's signature does not verify under "
                        + carrier.kid() + " for this node's " + AzureKeyVaultConfig.PREFIX + AzureKeyVaultConfig.AAD_CONTEXT
                        + ": it was not sealed by a holder of that key version's private half (forged), it was altered,"
                        + " or it was sealed for another context (copied from another node). Nothing was unwrapped");
            }
            k = client.unwrap(carrier.kid(), carrier.wrappedKey());
            secret = carrier.open(k, cfg.aadContext());
            if (secret.length != SealedCarrier.SECRET_BYTES) {
                throw new KmsUnavailableException("the unsealed custody secret is " + secret.length + " bytes, not "
                        + SealedCarrier.SECRET_BYTES);
            }
            return new RootKey(secret, wrapped.keyId());
        } catch (AEADBadTagException e) {
            throw new KmsUnavailableException("Azure Key Vault provider could not unseal the carrier: the key"
                    + " unwrapped, but the sealed secret failed its integrity check - " + AzureKeyVaultConfig.PREFIX
                    + AzureKeyVaultConfig.AAD_CONTEXT + " differs from the one it was sealed with (a carrier copied"
                    + " from another node?), or the carrier was altered");
        } catch (AzureKeyVaultException e) {
            throw unavailable("unseal (unwrapKey)", e);
        } finally {
            if (k != null) {
                Arrays.fill(k, (byte) 0);
            }
            if (secret != null) {
                Arrays.fill(secret, (byte) 0);
            }
        }
    }

    private Map<String, String> sealContext(KeyVaultKeyId kid) {
        // Non-secret, self-describing metadata persisted beside the carrier. The context actually enforced at unseal
        // is the CONFIGURED aad.context, so a relocated node with another identity fails.
        return Map.of("azureKeyId", kid.toString(), "keyWrapAlgorithm", AzureKeyVaultClient.ALGORITHM.toString(),
                "sealAlgorithm", "A256GCM", "signatureAlgorithm", "PS256",
                "carrierFormat", Byte.toString(SealedCarrier.FORMAT), "aadContext", cfg.aadContext());
    }

    @Override
    public String toString() {
        return "AzureKeyVaultProvider[" + cfg + "]";
    }

    private static KmsUnavailableException refused(String why) {
        return new KmsUnavailableException(why + " (no Key Vault request was made)");
    }

    private KmsUnavailableException unavailable(String op, AzureKeyVaultException cause) {
        // Safe to chain: an AzureKeyVaultException is built from fixed text and never has a cause of its own.
        return new KmsUnavailableException("Azure Key Vault provider could not " + op + " (key=" + cfg.keyId()
                + "): " + cause.getMessage(), cause);
    }
}
