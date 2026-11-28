package io.configd.kms.azure;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.AEADBadTagException;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SealedCarrierTest {

    private static final KeyVaultKeyId KID =
            KeyVaultKeyId.parse("https://vault.example/keys/configd-root/0123456789abcdef0123456789abcdef");
    private static final SecureRandom RNG = new SecureRandom();

    private static byte[] random(int n) {
        byte[] b = new byte[n];
        RNG.nextBytes(b);
        return b;
    }

    private final byte[] k = random(32);
    private final byte[] secret = random(32);
    private final byte[] wrapped = random(384);
    private final SealedCarrier carrier = SealedCarrier.seal(KID, wrapped, k, random(12), secret, "node-A");

    @Test
    void roundTripsThroughItsEncoding() throws Exception {
        SealedCarrier back = SealedCarrier.decode(carrier.encode());
        assertEquals(KID, back.kid());
        assertArrayEquals(wrapped, back.wrappedKey());
        assertArrayEquals(secret, back.open(k, "node-A"));
    }

    @Test
    void anotherContextFailsTheTag() {
        assertThrows(AEADBadTagException.class, () -> SealedCarrier.decode(carrier.encode()).open(k, "node-B"));
    }

    @Test
    void theKidAndTheWrappedKeyAreBoundIntoTheTag() {
        KeyVaultKeyId otherVersion = KID.withVersion("fedcba9876543210fedcba9876543210");
        SealedCarrier spliced = new SealedCarrier(otherVersion, carrier.wrappedKey(), carrier.nonce(),
                carrier.sealedSecret());
        assertThrows(AEADBadTagException.class, () -> spliced.open(k, "node-A"));
        byte[] w = carrier.wrappedKey().clone();
        w[7] ^= 1;
        SealedCarrier edited = new SealedCarrier(KID, w, carrier.nonce(), carrier.sealedSecret());
        assertThrows(AEADBadTagException.class, () -> edited.open(k, "node-A"));
    }

    @Test
    void everyByteOfTheBlobIsCovered() {
        byte[] blob = carrier.encode();
        for (int i = 0; i < blob.length; i++) {
            byte[] t = blob.clone();
            t[i] ^= 1;
            SealedCarrier parsed;
            try {
                parsed = SealedCarrier.decode(t);
            } catch (IllegalArgumentException refusedByParse) {
                continue;
            }
            int at = i;
            assertThrows(AEADBadTagException.class, () -> parsed.open(k, "node-A"), "byte " + at);
        }
    }

    @Test
    void decodeIsStrict() {
        byte[] blob = carrier.encode();
        for (byte[] bad : new byte[][]{new byte[0], Arrays.copyOf(blob, 3), Arrays.copyOf(blob, blob.length - 1),
                Arrays.copyOf(blob, blob.length + 1), "vault:v1:AAAA".getBytes()}) {
            assertThrows(IllegalArgumentException.class, () -> SealedCarrier.decode(bad), bad.length + " bytes");
        }
        byte[] format2 = blob.clone();
        format2[4] = 2;
        assertTrue(assertThrows(IllegalArgumentException.class, () -> SealedCarrier.decode(format2)).getMessage()
                .contains("format 2"));
    }

    @Test
    void anUnversionedOrOddSizedPartIsRefused() {
        byte[] unversioned = SealedCarrier.seal(KeyVaultKeyId.parse("https://vault.example/keys/configd-root"),
                wrapped, k, random(12), secret, "x").encode();
        assertTrue(assertThrows(IllegalArgumentException.class, () -> SealedCarrier.decode(unversioned))
                .getMessage().contains("no key version"));
        byte[] tiny = SealedCarrier.seal(KID, random(64), k, random(12), secret, "x").encode();
        assertTrue(assertThrows(IllegalArgumentException.class, () -> SealedCarrier.decode(tiny)).getMessage()
                .contains("RSA-OAEP output"));
    }

    @Test
    void layoutIsTheDocumentedOne() {
        ByteBuffer b = ByteBuffer.wrap(carrier.encode());
        byte[] magic = new byte[4];
        b.get(magic);
        assertArrayEquals(new byte[]{'C', 'D', 'A', 'Z'}, magic);
        assertEquals(1, b.get());
        int kidLen = Short.toUnsignedInt(b.getShort());
        assertEquals(KID.toString().length(), kidLen);
        b.position(b.position() + kidLen);
        assertEquals(384, Short.toUnsignedInt(b.getShort()));
        b.position(b.position() + 384 + 12);
        assertEquals(48, b.remaining(), "32-byte secret plus a 16-byte GCM tag");
    }
}
