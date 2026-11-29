package io.configd.kms.azure;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PSSParameterSpec;
import java.util.Arrays;

import javax.crypto.AEADBadTagException;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SealedCarrierTest {

    private static final KeyVaultKeyId KID =
            KeyVaultKeyId.parse("https://vault.example/keys/configd-root/0123456789abcdef0123456789abcdef");
    private static final SecureRandom RNG = new SecureRandom();
    private static KeyPair custodyKey;
    private static KeyPair otherKey;

    @BeforeAll
    static void keys() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        custodyKey = g.generateKeyPair();
        otherKey = g.generateKeyPair();
    }

    private static byte[] random(int n) {
        byte[] b = new byte[n];
        RNG.nextBytes(b);
        return b;
    }

    /** What Key Vault's PS256 sign produces over the carrier's signing digest, made locally with JCA. */
    static byte[] ps256(KeyPair key, byte[] message) throws Exception {
        Signature s = Signature.getInstance("RSASSA-PSS");
        s.setParameter(new PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1));
        s.initSign(key.getPrivate());
        s.update(message);
        return s.sign();
    }

    private static RSAPublicKey pub(KeyPair key) {
        return (RSAPublicKey) key.getPublic();
    }

    private final byte[] k = random(32);
    private final byte[] secret = random(32);
    private final byte[] wrapped = random(384);

    private SealedCarrier signed(String ctx) throws Exception {
        SealedCarrier unsigned = SealedCarrier.seal(KID, wrapped, k, random(12), secret, ctx);
        return unsigned.withSignature(ps256(custodyKey, unsigned.signedMessage(ctx)));
    }

    @Test
    void roundTripsThroughItsEncodingAndVerifies() throws Exception {
        SealedCarrier back = SealedCarrier.decode(signed("node-A").encode());
        assertEquals(KID, back.kid());
        assertArrayEquals(wrapped, back.wrappedKey());
        assertTrue(back.signatureVerifies(pub(custodyKey), "node-A"));
        assertArrayEquals(secret, back.open(k, "node-A"));
    }

    @Test
    void theSigningDigestIsTheSha256OfTheSignedMessage() throws Exception {
        SealedCarrier c = signed("node-A");
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(c.signedMessage("node-A")),
                c.signingDigest("node-A"), "Key Vault signs this digest; JCA verifies the message it hashes");
    }

    @Test
    void anotherContextFailsBothTheSignatureAndTheTag() throws Exception {
        SealedCarrier c = SealedCarrier.decode(signed("node-A").encode());
        assertFalse(c.signatureVerifies(pub(custodyKey), "node-B"));
        assertThrows(AEADBadTagException.class, () -> c.open(k, "node-B"));
    }

    @Test
    void aSignatureByAnyOtherKeyDoesNotVerify() throws Exception {
        SealedCarrier unsigned = SealedCarrier.seal(KID, wrapped, k, random(12), secret, "node-A");
        SealedCarrier forged = unsigned.withSignature(ps256(otherKey, unsigned.signedMessage("node-A")));
        assertFalse(SealedCarrier.decode(forged.encode()).signatureVerifies(pub(custodyKey), "node-A"),
                "only the custody key's private half can sign a carrier this provider accepts");
    }

    @Test
    void everyByteOfTheBlobIsCoveredBySignatureOrParse() throws Exception {
        byte[] blob = signed("node-A").encode();
        for (int i = 0; i < blob.length; i++) {
            byte[] t = blob.clone();
            t[i] ^= 1;
            SealedCarrier parsed;
            try {
                parsed = SealedCarrier.decode(t);
            } catch (IllegalArgumentException refusedByParse) {
                continue;
            }
            assertFalse(parsed.signatureVerifies(pub(custodyKey), "node-A"), "byte " + i);
        }
    }

    @Test
    void decodeIsStrictAndRefusesTheUnsignedFormat() throws Exception {
        byte[] blob = signed("node-A").encode();
        for (byte[] bad : new byte[][]{new byte[0], Arrays.copyOf(blob, 3), Arrays.copyOf(blob, blob.length - 1),
                Arrays.copyOf(blob, blob.length + 1), "vault:v1:AAAA".getBytes()}) {
            assertThrows(IllegalArgumentException.class, () -> SealedCarrier.decode(bad), bad.length + " bytes");
        }
        byte[] format1 = blob.clone();
        format1[4] = 1;
        assertTrue(assertThrows(IllegalArgumentException.class, () -> SealedCarrier.decode(format1)).getMessage()
                .contains("only the signed format 2"));
    }

    @Test
    void anUnsignedCarrierIsNeverEncoded() {
        SealedCarrier unsigned = SealedCarrier.seal(KID, wrapped, k, random(12), secret, "node-A");
        assertThrows(IllegalStateException.class, unsigned::encode);
    }

    @Test
    void anUnversionedOrOddSizedPartIsRefused() throws Exception {
        SealedCarrier unversioned = SealedCarrier.seal(KeyVaultKeyId.parse("https://vault.example/keys/configd-root"),
                wrapped, k, random(12), secret, "x");
        byte[] u = unversioned.withSignature(random(256)).encode();
        assertTrue(assertThrows(IllegalArgumentException.class, () -> SealedCarrier.decode(u))
                .getMessage().contains("no key version"));
        byte[] tiny = SealedCarrier.seal(KID, random(64), k, random(12), secret, "x").withSignature(random(256))
                .encode();
        assertTrue(assertThrows(IllegalArgumentException.class, () -> SealedCarrier.decode(tiny)).getMessage()
                .contains("RSA output"));
    }

    @Test
    void layoutIsTheDocumentedOne() throws Exception {
        ByteBuffer b = ByteBuffer.wrap(signed("node-A").encode());
        byte[] magic = new byte[4];
        b.get(magic);
        assertArrayEquals(new byte[]{'C', 'D', 'A', 'Z'}, magic);
        assertEquals(2, b.get());
        int kidLen = Short.toUnsignedInt(b.getShort());
        assertEquals(KID.toString().length(), kidLen);
        b.position(b.position() + kidLen);
        assertEquals(384, Short.toUnsignedInt(b.getShort()));
        b.position(b.position() + 384 + 12 + 48);
        assertEquals(256, Short.toUnsignedInt(b.getShort()), "a PS256 signature under the 2048-bit custody key");
        assertEquals(256, b.remaining());
    }
}
