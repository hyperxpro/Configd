package io.configd.kms.aws;

import io.configd.common.kms.KeyId;
import io.configd.common.kms.KmsProvider;
import io.configd.common.kms.KmsUnavailableException;
import io.configd.common.kms.RootKey;
import io.configd.common.kms.WrappedKey;

import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;

/**
 * AWS KMS as seal custodian for the per-node keyring-custody secret. A symmetric KMS key holds the KEK; the
 * provider seals and unseals one 32-byte secret with {@code Encrypt} / {@code Decrypt}, bound to the node by the
 * EncryptionContext {@code {"configd:node": <aad.context>}}. Boot unwraps once, caches, drops the provider. A KMS
 * outage, a credential failure or any SDK failure is a {@link KmsUnavailableException}: fail closed.
 *
 * <h2>Why SecureRandom + Encrypt rather than GenerateDataKey</h2>
 * {@link #wrap(RootKey)} must re-seal a secret that already exists, which only {@code Encrypt} can do, so
 * provisioning uses the same call: one code path, and the IAM policy needs only {@code kms:Encrypt} and
 * {@code kms:Decrypt}. The plaintext crosses the same TLS channel either way.
 *
 * <h2>Carrier</h2>
 * The carrier's {@link KeyId#reference()} is the key ARN that {@code Encrypt} reports, never the configured
 * alias: an alias can be re-pointed, and the ARN is what identifies the key the blob was sealed under. KMS
 * rotation keeps the ARN and decrypts old blobs with the old backing key, so the keyring term stays
 * {@value #CUSTODY_TERM} and rotation needs no action here; a {@link #wrap} after rotation re-seals under the
 * current backing key.
 *
 * <h2>healthCheck</h2>
 * A no-op. KMS has no unauthenticated reachability probe; the only meaningful one is an authenticated call such
 * as {@code DescribeKey}, which would need a third IAM permission and a second boot round trip to learn what the
 * {@code Decrypt} that follows reports anyway, with the same fail-closed mapping.
 */
public final class AwsKmsProvider implements KmsProvider {

    static final String TYPE = "aws-kms";
    /** The single EncryptionContext key; an IAM policy pins it as {@code kms:EncryptionContext:configd:node}. */
    static final String CONTEXT_KEY = "configd:node";
    static final int SECRET_BYTES = 32;
    private static final int CUSTODY_TERM = 1;

    private final AwsKmsConfig cfg;
    private final AwsKmsClient.Credentials credentials;
    private final SecureRandom rng;

    /** Production wiring: a fresh default credential chain per operation, nothing held between calls. */
    public AwsKmsProvider(AwsKmsConfig cfg) {
        this(cfg, http -> AwsCredentialsChain.create(http, cfg), new SecureRandom());
    }

    AwsKmsProvider(AwsKmsConfig cfg, AwsKmsClient.Credentials credentials, SecureRandom rng) {
        this.cfg = Objects.requireNonNull(cfg, "cfg");
        this.credentials = Objects.requireNonNull(credentials, "credentials");
        this.rng = Objects.requireNonNull(rng, "rng");
    }

    @Override
    public String type() {
        return TYPE;
    }

    /** The configured key (possibly an alias); a carrier records the resolved key ARN instead. */
    @Override
    public KeyId currentKeyId() {
        return new KeyId(TYPE, cfg.keyId(), CUSTODY_TERM);
    }

    @Override
    public Provisioned generateRootKey() throws KmsUnavailableException {
        byte[] secret = new byte[SECRET_BYTES];
        rng.nextBytes(secret);
        try (AwsKmsClient client = new AwsKmsClient(cfg, credentials)) {
            AwsKmsClient.Sealed sealed = client.encrypt(secret);
            KeyId keyId = new KeyId(TYPE, sealed.keyArn(), CUSTODY_TERM);
            return new Provisioned(new RootKey(secret, keyId), new WrappedKey(keyId, sealed.ciphertext(), sealContext()));
        } catch (AwsKmsException e) {
            throw unavailable("provision (Encrypt)", e);
        } finally {
            Arrays.fill(secret, (byte) 0);
        }
    }

    @Override
    public WrappedKey wrap(RootKey rootKey) throws KmsUnavailableException {
        try (AwsKmsClient client = new AwsKmsClient(cfg, credentials)) {
            AwsKmsClient.Sealed sealed = rootKey.withMaterial(client::encrypt);
            return new WrappedKey(new KeyId(TYPE, sealed.keyArn(), CUSTODY_TERM), sealed.ciphertext(), sealContext());
        } catch (AwsKmsException e) {
            throw unavailable("re-seal (Encrypt)", e);
        }
    }

    @Override
    public RootKey unwrap(WrappedKey wrapped) throws KmsUnavailableException {
        String sealedBy = wrapped.keyId().providerType();
        if (!TYPE.equals(sealedBy)) {
            throw new KmsUnavailableException("refusing to unseal a carrier sealed by KMS provider '" + sealedBy
                    + "' with provider '" + TYPE + "': only the provider that sealed a carrier can unseal it"
                    + " (no KMS request was made)");
        }
        String carrierArn = wrapped.keyId().reference();
        byte[] ciphertext = wrapped.ciphertext();
        // Local file bytes are checked here, before any I/O: KMS should never be the first line of defence.
        if (!AwsKmsConfig.isKeyArn(carrierArn)) {
            throw new KmsUnavailableException("the sealed carrier's key reference is not a KMS key ARN, so it was"
                    + " not written by this provider (no KMS request was made)");
        }
        if (ciphertext.length == 0 || ciphertext.length > AwsKmsClient.MAX_CIPHERTEXT_BYTES) {
            throw new KmsUnavailableException("the sealed carrier holds a " + ciphertext.length + "-byte ciphertext;"
                    + " a KMS CiphertextBlob is 1.." + AwsKmsClient.MAX_CIPHERTEXT_BYTES + " bytes (no KMS request"
                    + " was made)");
        }
        try (AwsKmsClient client = new AwsKmsClient(cfg, credentials)) {
            byte[] secret = client.decrypt(ciphertext, carrierArn, SECRET_BYTES);
            try {
                return new RootKey(secret, wrapped.keyId());
            } finally {
                Arrays.fill(secret, (byte) 0);
            }
        } catch (AwsKmsException e) {
            throw unavailable("unseal (Decrypt)", e);
        }
    }

    private Map<String, String> sealContext() {
        // Non-secret, self-describing metadata persisted beside the carrier. The EncryptionContext actually
        // enforced at unseal is the CONFIGURED aad.context (so a relocated node with another identity fails).
        return Map.of("awsRegion", cfg.region(), "awsKeyId", cfg.keyId(), "encryptionContext",
                CONTEXT_KEY + "=" + cfg.aadContext());
    }

    @Override
    public String toString() {
        return "AwsKmsProvider[" + cfg + "]";
    }

    private KmsUnavailableException unavailable(String op, AwsKmsException cause) {
        // Safe to chain: an AwsKmsException is built from fixed text and never has a cause of its own.
        return new KmsUnavailableException("AWS KMS provider could not " + op + " (key=" + cfg.keyId() + ", region="
                + cfg.region() + "): " + cause.getMessage(), cause);
    }
}
