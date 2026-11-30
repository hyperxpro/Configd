package io.configd.kms.azure;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.interfaces.RSAPublicKey;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The documented claim (Configuration.md "Carrier authenticity", {@link SealedCarrier}): the PS256 signature covers a
 * DOMAIN-SEPARATED SHA-256 digest of every carrier byte before the signature and of {@code aad.context}. Domain
 * separation is what keeps any other signature the custody key ever makes (a generic sign over the same bytes, a
 * signature from a future carrier format) from standing in for a carrier signature. These pin the exact signed
 * message, and that signatures over the undomained or otherwise-domained bytes, by the right key, do not verify.
 */
class SealedCarrierDomainSeparationTest {

    private static final byte[] DOMAIN = "configd-kms-azure/carrier/v2/PS256\0".getBytes(StandardCharsets.US_ASCII);
    private static final KeyVaultKeyId KID =
            KeyVaultKeyId.parse("https://vault.example/keys/configd-root/0123456789abcdef0123456789abcdef");
    private static final SecureRandom RNG = new SecureRandom();
    private static KeyPair custodyKey;

    @BeforeAll
    static void keys() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        custodyKey = g.generateKeyPair();
    }

    private static byte[] random(int n) {
        byte[] b = new byte[n];
        RNG.nextBytes(b);
        return b;
    }

    private static SealedCarrier unsigned(String ctx) {
        return SealedCarrier.seal(KID, random(256), random(32), random(12), random(32), ctx);
    }

    private static byte[] lengthPrefixed(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) {
            n += 4 + p.length;
        }
        ByteBuffer b = ByteBuffer.allocate(n);
        for (byte[] p : parts) {
            b.putInt(p.length).put(p);
        }
        return b.array();
    }

    private static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) {
            n += p.length;
        }
        ByteBuffer b = ByteBuffer.allocate(n);
        for (byte[] p : parts) {
            b.put(p);
        }
        return b.array();
    }

    @Test
    void theSignedMessageIsTheDomainTagThenEveryCarrierByteBeforeTheSignatureThenTheContext() throws Exception {
        SealedCarrier u = unsigned("node-A");
        SealedCarrier signed = u.withSignature(SealedCarrierTest.ps256(custodyKey, u.signedMessage("node-A")));
        byte[] encoded = signed.encode();
        // Everything the carrier persists before u16 sigLen | signature.
        byte[] beforeSignature = Arrays.copyOf(encoded, encoded.length - 2 - signed.signature().length);
        byte[] expected = concat(DOMAIN, lengthPrefixed(beforeSignature, "node-A".getBytes(StandardCharsets.UTF_8)));
        assertArrayEquals(expected, u.signedMessage("node-A"),
                "the signed message is not domain tag | u32 len | carrier-before-signature | u32 len | context");
        assertArrayEquals(expected, SealedCarrier.decode(encoded).signedMessage("node-A"),
                "a decoded carrier signs over the same bytes it was sealed with");
    }

    @Test
    void aSignatureByTheCustodyKeyOverTheUndomainedBytesDoesNotVerify() throws Exception {
        SealedCarrier u = unsigned("node-A");
        byte[] domained = u.signedMessage("node-A");
        byte[] undomained = Arrays.copyOfRange(domained, DOMAIN.length, domained.length);
        RSAPublicKey pub = (RSAPublicKey) custodyKey.getPublic();

        // Control: the right message verifies.
        assertTrue(u.withSignature(SealedCarrierTest.ps256(custodyKey, domained)).signatureVerifies(pub, "node-A"));

        // The same key's signature over the carrier bytes without the tag, over the bare carrier bytes (what a
        // generic "sign this blob" use of the key would produce), and over another domain tag: none is a carrier
        // signature.
        byte[] encodedUnsigned = Arrays.copyOfRange(undomained, 4,
                4 + ByteBuffer.wrap(undomained, 0, 4).getInt());
        byte[] otherDomain = concat("configd-kms-azure/carrier/v3/PS256\0".getBytes(StandardCharsets.US_ASCII),
                undomained);
        byte[] v1Domain = concat("configd-kms-azure/carrier/v1\0".getBytes(StandardCharsets.US_ASCII), undomained);
        for (byte[] wrongMessage : new byte[][]{undomained, encodedUnsigned, otherDomain, v1Domain}) {
            SealedCarrier forged = u.withSignature(SealedCarrierTest.ps256(custodyKey, wrongMessage));
            assertFalse(forged.signatureVerifies(pub, "node-A"),
                    "a custody-key signature over a message that is not the domain-tagged carrier verified");
        }
    }

    @Test
    void theContextIsLengthPrefixedSoNoCarrierContextPairSharesAMessageWithAnother() {
        SealedCarrier u = unsigned("node-A");
        byte[] a = u.signedMessage("node-A");
        byte[] b = u.signedMessage("node-AB");
        byte[] c = u.signedMessage("");
        assertFalse(Arrays.equals(a, b));
        assertFalse(Arrays.equals(a, c));
        // The context length is the u32 right after the carrier bytes.
        int carrierLen = ByteBuffer.wrap(a, DOMAIN.length, 4).getInt();
        assertEquals("node-A".length(), ByteBuffer.wrap(a, DOMAIN.length + 4 + carrierLen, 4).getInt());
        assertEquals(a.length, DOMAIN.length + 4 + carrierLen + 4 + "node-A".length(), "nothing follows the context");
    }
}
