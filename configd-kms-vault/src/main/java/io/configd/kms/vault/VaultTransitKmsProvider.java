package io.configd.kms.vault;

import io.configd.common.kms.KeyId;
import io.configd.common.kms.KmsProvider;
import io.configd.common.kms.KmsUnavailableException;
import io.configd.common.kms.RootKey;
import io.configd.common.kms.WrappedKey;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Vault Transit engine as KMS seal custodian for per-node keyring-custody secret. Vault holds KEK;
 * provider seals/unseals single 32-byte secret. Boot unwraps once, caches, drops provider.
 * Vault outage = KmsUnavailableException, fail-closed (never fallback). Node AAD binding.
 */
public final class VaultTransitKmsProvider implements KmsProvider {

    static final String TYPE = "vault-transit";
    private static final int CUSTODY_TERM = 1;
    static final String JDK_HTTP_LOG_PROPERTY = "jdk.httpclient.HttpClient.log";

    private static final Logger LOG = Logger.getLogger(VaultTransitKmsProvider.class.getName());

    private final VaultConfig cfg;
    private final SecureRandom rng;

    public VaultTransitKmsProvider(VaultConfig cfg) {
        this(cfg, new SecureRandom());
    }

    VaultTransitKmsProvider(VaultConfig cfg, SecureRandom rng) {
        this.cfg = cfg;
        this.rng = rng;
        if (cfg.cleartextToNonLoopback()) {
            LOG.warning("INSECURE: Vault KMS custody runs over plain http:// to a non-loopback host because "
                    + VaultConfig.PREFIX + VaultConfig.ALLOW_INSECURE_HTTP + "=true. Anyone who can observe that"
                    + " network path reads the AppRole secret id, the Vault token, and the node's custody secret"
                    + " on every seal and unseal - and with the custody secret and a copy of the data volume,"
                    + " every at-rest key. Use https:// in production.");
        }
        String jdkLog = System.getProperty(JDK_HTTP_LOG_PROPERTY);
        if (jdkHttpLogExposesSecrets(jdkLog)) {
            LOG.warning("INSECURE: " + JDK_HTTP_LOG_PROPERTY + "=" + jdkLog + " makes the JDK HTTP client log"
                    + " request headers and/or bodies unredacted, which prints the X-Vault-Token (and can print"
                    + " the AppRole secret id) for every Vault call this node makes. Remove the property, or"
                    + " restrict it to 'errors,requests', and treat logs already written as holding a credential.");
        }
    }

    /**
     * The JDK categories that can print header values or body content: {@code headers} (verified to print
     * {@code X-Vault-Token}), {@code all}, and - conservatively - {@code content} and {@code frames}, whose
     * output is JDK-internal and not ours to vouch for. {@code errors} and {@code requests} print the request
     * line, not header values.
     */
    static boolean jdkHttpLogExposesSecrets(String value) {
        if (value == null) {
            return false;
        }
        for (String token : value.split(",")) {
            String category = token.trim().toLowerCase(java.util.Locale.ROOT);
            int colon = category.indexOf(':');
            if (colon >= 0) {
                category = category.substring(0, colon);
            }
            if (category.equals("headers") || category.equals("content") || category.equals("frames")
                    || category.equals("all")) {
                return true;
            }
        }
        return false;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public KeyId currentKeyId() {
        return keyId();
    }

    private KeyId keyId() {
        return new KeyId(TYPE, cfg.transitMount() + "/" + cfg.keyName(), CUSTODY_TERM);
    }

    @Override
    public Provisioned generateRootKey() throws KmsUnavailableException {
        byte[] secret = new byte[cfg.bits() / 8];
        rng.nextBytes(secret);
        try (VaultTransitClient client = new VaultTransitClient(cfg)) {
            String token = client.login();
            String ciphertext = client.encrypt(token, secret);
            RootKey root = new RootKey(secret, keyId());
            WrappedKey wrapped = new WrappedKey(keyId(),
                    ciphertext.getBytes(StandardCharsets.UTF_8), sealContext());
            return new Provisioned(root, wrapped);
        } catch (VaultException e) {
            throw unavailable("provision (transit/encrypt)", e);
        } finally {
            Arrays.fill(secret, (byte) 0);
        }
    }

    @Override
    public WrappedKey wrap(RootKey rootKey) throws KmsUnavailableException {
        try (VaultTransitClient client = new VaultTransitClient(cfg)) {
            String token = client.login();
            String ciphertext = rootKey.withMaterial(m -> client.encrypt(token, m));
            return new WrappedKey(keyId(), ciphertext.getBytes(StandardCharsets.UTF_8), sealContext());
        } catch (VaultException e) {
            throw unavailable("re-seal (transit/encrypt)", e);
        }
    }

    @Override
    public RootKey unwrap(WrappedKey wrapped) throws KmsUnavailableException {
        String sealedBy = wrapped.keyId().providerType();
        if (!TYPE.equals(sealedBy)) {
            throw new KmsUnavailableException("refusing to unseal a carrier sealed by KMS provider '" + sealedBy
                    + "' with provider '" + TYPE + "': only the provider that sealed a carrier can unseal it"
                    + " (no Vault request was made)");
        }
        String ciphertext = new String(wrapped.ciphertext(), StandardCharsets.UTF_8);
        try (VaultTransitClient client = new VaultTransitClient(cfg)) {
            VaultTransitClient.requireCarrierShape(ciphertext);
            String token = client.login();
            byte[] secret = client.decrypt(token, ciphertext);
            try {
                return new RootKey(secret, wrapped.keyId());
            } finally {
                Arrays.fill(secret, (byte) 0);
            }
        } catch (VaultException e) {
            throw unavailable("unseal (transit/decrypt)", e);
        }
    }

    @Override
    public void healthCheck() throws KmsUnavailableException {
        try (VaultTransitClient client = new VaultTransitClient(cfg)) {
            client.health();
        } catch (VaultException e) {
            throw unavailable("health probe (sys/health)", e);
        }
    }

    /** Rotates the Vault Transit KEK - a new version is added and old carriers still decrypt. (admin/tests) */
    void rotateKek() throws KmsUnavailableException {
        try (VaultTransitClient client = new VaultTransitClient(cfg)) {
            client.rotateKey(client.login());
        } catch (VaultException e) {
            throw unavailable("rotate (transit/keys/rotate)", e);
        }
    }

    private Map<String, String> sealContext() {
        // Non-secret, self-describing metadata persisted beside the carrier. The AAD actually enforced at
        // unseal is the CONFIGURED aadContext (so a relocated node with a different identity fails), not this.
        return Map.of("vaultMount", cfg.transitMount(), "vaultKey", cfg.keyName(), "aad", cfg.aadContext());
    }

    @Override
    public String toString() {
        return "VaultTransitKmsProvider[" + cfg + "]";
    }

    private KmsUnavailableException unavailable(String op, VaultException cause) {
        return new KmsUnavailableException(
                "Vault Transit provider could not " + op + " at " + cfg.address() + " (mount="
                        + cfg.transitMount() + ", key=" + cfg.keyName() + "): " + cause.getMessage(), cause);
    }
}
