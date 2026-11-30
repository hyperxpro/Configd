package io.configd.kms.azure;

import io.configd.common.kms.KeyId;
import io.configd.common.kms.KmsProvider;
import io.configd.common.kms.KmsUnavailableException;
import io.configd.common.kms.WrappedKey;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.MGF1ParameterSpec;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * Independent review PoCs (round 2). Unseal checks that the carrier names the configured vault and key NAME
 * ({@code KeyVaultKeyId.sameKey}), but never the version. So:
 * <ol>
 *   <li>a versioned {@code key.id} is not a pin: a carrier under any other version of that key unseals;</li>
 *   <li>the documented trust boundary ("only a principal allowed keys/sign on the custody key can mint a carrier")
 *       is wider than stated: a principal that can add a version with key material it holds (Key Vault
 *       {@code keys/import}, BYOK) never needs {@code keys/sign}. It signs locally, and Key Vault vouches for the public
 *       half and unwraps with the private half it was given.</li>
 * </ol>
 * Both tests assert the secure behaviour, so they FAIL on 69ee9f2.
 */
class AzureKeyVaultVersionPinningTest {

    private static final String KEY = "custody";
    private static final String NODE = "pinning-node-bearer";

    private FakeKeyVault kv;
    private String v1;

    @BeforeEach
    void start() throws IOException {
        kv = new FakeKeyVault();
        v1 = kv.createKey(KEY);
        kv.accept(NODE);
    }

    @AfterEach
    void stop() {
        kv.close();
    }

    private AzureKeyVaultProvider node(String keyId) {
        Map<String, String> m = Providers.settings(keyId, "node-A", Duration.ofSeconds(300));
        if (!KeyVaultKeyId.parse(keyId).versioned()) {
            // An unversioned key.id needs the versions a carrier may name; the operator listed the one it created.
            m.put(Providers.P + "key.versions", KeyVaultKeyId.parse(v1).version());
        }
        return Providers.withBearer(m, NODE);
    }

    /**
     * Unseals and classifies the outcome, so a deadline or transport failure on a loaded box can never pass for a
     * refusal: returns only when the provider refused on its own judgement; fails when it adopted the carrier's
     * secret; aborts (inconclusive) on a deadline or transport failure.
     */
    private static void assertRefused(KmsProvider node, WrappedKey carrier, byte[] chosen, String why) {
        byte[] adopted;
        try {
            adopted = node.unwrap(carrier).withMaterial(byte[]::clone);
        } catch (KmsUnavailableException e) {
            String msg = String.valueOf(e.getMessage());
            System.out.println("REFUSED: " + msg);
            assumeFalse(msg.contains("did not complete within") || msg.contains("timed out")
                    || msg.contains("transport failure") || msg.contains("connection refused"),
                    "inconclusive (deadline/transport, not a judgement): " + msg);
            return;
        }
        System.out.println("ADOPTED: chosen secret == adopted: " + Arrays.equals(adopted, chosen));
        fail(why + " (adopted the carrier's secret; equals the chosen one: " + Arrays.equals(adopted, chosen) + ")");
    }

    /** A carrier sealed under {@code kid} by whoever holds that version's key pair, with no Key Vault call. */
    private static WrappedKey mintedLocally(String kid, KeyPair pair, byte[] secret) throws Exception {
        byte[] k = new byte[32];
        Arrays.fill(k, (byte) 0x4b);
        Cipher rsa = Cipher.getInstance("RSA/ECB/OAEPPadding");
        rsa.init(Cipher.ENCRYPT_MODE, pair.getPublic(), new OAEPParameterSpec("SHA-256", "MGF1",
                MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT));
        SealedCarrier unsigned = SealedCarrier.seal(KeyVaultKeyId.parse(kid), rsa.doFinal(k), k, new byte[12], secret,
                "node-A");
        SealedCarrier signed = unsigned.withSignature(SealedCarrierTest.ps256(pair, unsigned.signedMessage("node-A")));
        return new WrappedKey(new KeyId(AzureKeyVaultProvider.TYPE, kid, 1), signed.encode(), Map.of());
    }

    private static KeyPair rsa() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        return g.generateKeyPair();
    }

    @Test
    void aVersionedKeyIdPinsTheVersionACarrierMayNameAtUnseal() throws Exception {
        // The node is configured with an exact version, v1. A later version v2 appears on the key (here an import).
        KeyPair imported = rsa();
        String v2 = kv.importVersion(KEY, imported);
        byte[] chosen = "carrier under a non-pinned version".getBytes(StandardCharsets.US_ASCII);
        WrappedKey underV2 = mintedLocally(v2, imported, Arrays.copyOf(chosen, 32));

        try (KmsProvider pinned = node(v1)) {
            assertRefused(pinned, underV2, Arrays.copyOf(chosen, 32),
                    "key.id pins version " + v1 + ", yet a carrier naming another version (" + v2 + ") unsealed");
        }
    }

    @Test
    void mintingACarrierRequiresKeysSignNotMerelyTheAbilityToImportAVersion() throws Exception {
        // Attacker: may import a version into the custody key (keys/import), and holds no keys/sign.
        KeyPair attacker = rsa();
        String attackerVersion = kv.importVersion(KEY, attacker);
        byte[] chosen = "attacker-chosen custody secret!!".getBytes(StandardCharsets.US_ASCII);
        WrappedKey forged = mintedLocally(attackerVersion, attacker, chosen);

        int signsBefore = kv.calls("sign");
        // Victim: the documented default, an unversioned key.id (with key.versions listing the version it created).
        try (KmsProvider victim = node(kv.keyUrl(KEY))) {
            assertRefused(victim, forged, chosen, "a carrier minted by a principal that only imported a key"
                    + " version (no keys/sign) unsealed, and the node adopted the attacker's chosen custody secret");
        }
        assertEquals(signsBefore, kv.calls("sign"), "the attacker never called Key Vault sign");
    }
}
