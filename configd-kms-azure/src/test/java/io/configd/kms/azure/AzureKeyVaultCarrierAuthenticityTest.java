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
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.RSAPublicKeySpec;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A carrier unseals only if a holder of the custody key's private half signed it: the forgeries a principal with
 * only {@code keys/read} (the public key) can build are refused, and none of them reaches {@code unwrapKey}.
 */
class AzureKeyVaultCarrierAuthenticityTest {

    private static final String KEY = "custody";
    private static final String BEARER = "carrier-authenticity-bearer";

    private FakeKeyVault kv;
    private String kid;

    @BeforeEach
    void start() throws IOException {
        kv = new FakeKeyVault();
        kid = kv.createKey(KEY);
        kv.accept(BEARER);
    }

    @AfterEach
    void stop() {
        kv.close();
    }

    private AzureKeyVaultProvider node(String aad) {
        return Providers.withBearer(Providers.settings(kv, KEY, aad, Duration.ofSeconds(60)), BEARER);
    }

    /** Everything a keys/read principal can do: wrap a K of its choice with the public key, seal its own secret. */
    private SealedCarrier mintedFromThePublicKey(byte[] chosenSecret, String aad) throws Exception {
        PublicKey pub = publicKey();
        byte[] k = new byte[32];
        Arrays.fill(k, (byte) 0x4b);
        Cipher rsa = Cipher.getInstance("RSA/ECB/OAEPPadding");
        rsa.init(Cipher.ENCRYPT_MODE, pub, new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256,
                PSource.PSpecified.DEFAULT));
        return SealedCarrier.seal(KeyVaultKeyId.parse(kid), rsa.doFinal(k), k, new byte[12], chosenSecret, aad);
    }

    private PublicKey publicKey() throws Exception {
        // The fake serves the same JWK a reader gets; go through the provider's own client to fetch it.
        try (AzureKeyVaultClient client = new AzureKeyVaultClient(
                Providers.config(Providers.settings(kv, KEY, "node-A", Duration.ofSeconds(60))),
                http -> new Providers.StaticBearer(BEARER))) {
            java.security.interfaces.RSAPublicKey p = client.publicKey(KeyVaultKeyId.parse(kid));
            return KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(p.getModulus(),
                    p.getPublicExponent()));
        }
    }

    private static WrappedKey carrier(String kid, SealedCarrier c) {
        return new WrappedKey(new KeyId(AzureKeyVaultProvider.TYPE, kid, 1), c.encode(), Map.of());
    }

    private void assertRefusedBeforeUnwrap(WrappedKey forged, String aad) {
        int unwraps = kv.calls("unwrapKey:any");
        String msg = assertThrows(KmsUnavailableException.class, () -> node(aad).unwrap(forged)).getMessage();
        assertTrue(msg.contains("signature does not verify"), msg);
        assertEquals(unwraps, kv.calls("unwrapKey:any"), "a carrier that fails its signature is never unwrapped");
    }

    @Test
    void aCarrierSignedWithTheAttackersOwnKeyIsRefused() throws Exception {
        byte[] chosen = "attacker-chosen custody secret!!".getBytes(StandardCharsets.US_ASCII);
        SealedCarrier unsigned = mintedFromThePublicKey(chosen, "node-A");
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        KeyPair attacker = g.generateKeyPair();
        SealedCarrier forged = unsigned.withSignature(SealedCarrierTest.ps256(attacker, unsigned.signedMessage("node-A")));
        assertRefusedBeforeUnwrap(carrier(kid, forged), "node-A");
        assertEquals(0, kv.calls("sign"), "the attacker never signed through Key Vault");
    }

    @Test
    void aGenuineSignatureSplicedOntoAttackerContentIsRefused() throws Exception {
        WrappedKey genuine;
        try (KmsProvider p = node("node-A")) {
            genuine = p.generateRootKey().wrapped();
        }
        byte[] chosen = "attacker-chosen custody secret!!".getBytes(StandardCharsets.US_ASCII);
        SealedCarrier spliced = mintedFromThePublicKey(chosen, "node-A")
                .withSignature(SealedCarrier.decode(genuine.ciphertext()).signature());
        assertRefusedBeforeUnwrap(carrier(kid, spliced), "node-A");
    }

    @Test
    void aGenuineCarrierCopiedToAnotherNodeIsRefusedBeforeUnwrap() throws Exception {
        WrappedKey genuine;
        try (KmsProvider p = node("node-A")) {
            genuine = p.generateRootKey().wrapped();
        }
        assertRefusedBeforeUnwrap(genuine, "node-B");
    }

    @Test
    void theTrustBoundaryIsKeysSign() throws Exception {
        // A principal Key Vault lets sign with a listed version of the custody key can mint a carrier: this is the
        // documented boundary, so keys/sign on that key belongs to the custody identities only. (A principal that can
        // only import a version cannot: its version is not listed. AzureKeyVaultVersionPinningTest.)
        byte[] chosen = "a signer-chosen custody secret!!".getBytes(StandardCharsets.US_ASCII);
        SealedCarrier unsigned = mintedFromThePublicKey(chosen, "node-A");
        byte[] sig;
        try (AzureKeyVaultClient signer = new AzureKeyVaultClient(
                Providers.config(Providers.settings(kv, KEY, "node-A", Duration.ofSeconds(60))),
                http -> new Providers.StaticBearer(BEARER))) {
            sig = signer.sign(KeyVaultKeyId.parse(kid), unsigned.signingDigest("node-A"));
        }
        byte[] adopted = node("node-A").unwrap(carrier(kid, unsigned.withSignature(sig))).withMaterial(byte[]::clone);
        assertArrayEquals(chosen, adopted);
    }
}
