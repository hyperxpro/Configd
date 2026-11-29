package io.configd.kms.azure;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PSSParameterSpec;
import java.util.Arrays;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The opaque blob a {@code WrappedKey} carries for this provider. RSA key wrap has no associated data, so the
 * custody secret is sealed locally with AES-256-GCM under a fresh 256-bit key K, and only K is wrapped by Key Vault
 * with RSA-OAEP-256. The GCM associated data binds the format, the versioned key id, the wrapped K and the
 * configured {@code aad.context}.
 *
 * <h2>Why the carrier is signed</h2>
 * RSA-OAEP wrap is a PUBLIC-key operation: anyone who can read the key's public half could choose K, wrap it, and
 * GCM-seal a custody secret of their own choosing under the (non-secret) context, and an unsigned carrier would
 * unseal to that attacker-chosen secret. So every carrier also carries a Key Vault PS256 signature, made at seal with
 * the private half of the same key version, over a domain-separated SHA-256 digest of everything before the
 * signature and of {@code aad.context}. Unseal verifies it against that version's public key, fetched from Key Vault
 * over the authenticated channel, before anything is unwrapped. Only a principal allowed {@code keys/sign} on the
 * custody key can produce a carrier a node accepts.
 *
 * <pre>
 *   v2: "CDAZ" | 0x02 | u16 kidLen | kid (ASCII) | u16 wrapLen | wrapped K | 12-byte nonce | 48-byte GCM(secret)
 *       | u16 sigLen | PS256 signature
 * </pre>
 *
 * Format 1 (unsigned) was never released and is refused. Parsing is strict (exact lengths, nothing trailing), so
 * local bytes are vetted before any request is made.
 */
record SealedCarrier(KeyVaultKeyId kid, byte[] wrappedKey, byte[] nonce, byte[] sealedSecret, byte[] signature) {

    static final int SECRET_BYTES = 32;
    static final int KEY_BYTES = 32;
    static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    static final int SEALED_BYTES = SECRET_BYTES + TAG_BITS / 8;
    /** RSA-OAEP output and RSA-PSS signatures are the modulus size: 2048 to 4096 bits for Key Vault RSA keys. */
    static final int MIN_RSA_BYTES = 256;
    static final int MAX_RSA_BYTES = 512;
    static final int MIN_WRAPPED_BYTES = MIN_RSA_BYTES;
    static final int MAX_WRAPPED_BYTES = MAX_RSA_BYTES;
    private static final byte[] MAGIC = {'C', 'D', 'A', 'Z'};
    static final byte FORMAT = 2;
    private static final byte[] SIGNATURE_DOMAIN =
            "configd-kms-azure/carrier/v2/PS256\0".getBytes(StandardCharsets.US_ASCII);
    /** RFC 7518 PS256: RSASSA-PSS, SHA-256, MGF1 with SHA-256, a salt as long as the hash. */
    private static final PSSParameterSpec PS256 =
            new PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1);

    /** Seals {@code secret} under {@code k}, unsigned; the caller owns and wipes both arrays. */
    static SealedCarrier seal(KeyVaultKeyId kid, byte[] wrappedKey, byte[] k, byte[] nonce, byte[] secret,
                              String aadContext) {
        if (secret.length != SECRET_BYTES || k.length != KEY_BYTES || nonce.length != NONCE_BYTES) {
            throw new IllegalArgumentException("unexpected secret, key or nonce length");
        }
        SealedCarrier header = new SealedCarrier(kid, wrappedKey, nonce, new byte[0], new byte[0]);
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(k, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
            c.updateAAD(header.aad(aadContext));
            return new SealedCarrier(kid, wrappedKey, nonce, c.doFinal(secret), new byte[0]);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-256-GCM is unavailable in this JVM [" + e.getClass().getName() + "]");
        }
    }

    SealedCarrier withSignature(byte[] sig) {
        return new SealedCarrier(kid, wrappedKey, nonce, sealedSecret, sig.clone());
    }

    /**
     * The message the signature covers: a domain tag, every byte of the carrier before the signature, and the
     * context, each length-prefixed. Key Vault signs its SHA-256 ({@link #signingDigest}); JCA verifies the message.
     */
    byte[] signedMessage(String aadContext) {
        byte[] unsigned = unsignedBytes();
        byte[] ctx = aadContext.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream(SIGNATURE_DOMAIN.length + 8 + unsigned.length + ctx.length);
        out.writeBytes(SIGNATURE_DOMAIN);
        out.writeBytes(ByteBuffer.allocate(4).putInt(unsigned.length).array());
        out.writeBytes(unsigned);
        out.writeBytes(ByteBuffer.allocate(4).putInt(ctx.length).array());
        out.writeBytes(ctx);
        return out.toByteArray();
    }

    byte[] signingDigest(String aadContext) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(signedMessage(aadContext));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 is unavailable in this JVM");
        }
    }

    /** Whether the signature is a PS256 signature by {@code key} over this carrier and {@code aadContext}. */
    boolean signatureVerifies(RSAPublicKey key, String aadContext) {
        if (signature.length != (key.getModulus().bitLength() + 7) / 8) {
            return false;
        }
        try {
            Signature v = Signature.getInstance("RSASSA-PSS");
            v.setParameter(PS256);
            v.initVerify(key);
            v.update(signedMessage(aadContext));
            return v.verify(signature);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    /**
     * Opens the sealed secret with the unwrapped {@code k}.
     *
     * @throws AEADBadTagException if the context differs or any part of the carrier was altered
     */
    byte[] open(byte[] k, String aadContext) throws AEADBadTagException {
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(k, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
            c.updateAAD(aad(aadContext));
            return c.doFinal(sealedSecret);
        } catch (AEADBadTagException e) {
            throw e;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-256-GCM is unavailable in this JVM [" + e.getClass().getName() + "]");
        }
    }

    /** The persisted form; only a signed carrier has one. */
    byte[] encode() {
        if (signature.length < MIN_RSA_BYTES || signature.length > MAX_RSA_BYTES) {
            throw new IllegalStateException("a carrier is persisted only once Key Vault has signed it");
        }
        byte[] unsigned = unsignedBytes();
        return ByteBuffer.allocate(unsigned.length + 2 + signature.length).put(unsigned)
                .putShort((short) signature.length).put(signature).array();
    }

    /**
     * Strict decode.
     *
     * @throws IllegalArgumentException naming what is wrong, never quoting the bytes
     */
    static SealedCarrier decode(byte[] blob) {
        ByteBuffer b = ByteBuffer.wrap(blob);
        try {
            byte[] magic = new byte[MAGIC.length];
            b.get(magic);
            if (!Arrays.equals(magic, MAGIC)) {
                throw new IllegalArgumentException("it does not start with this provider's carrier magic");
            }
            byte format = b.get();
            if (format != FORMAT) {
                throw new IllegalArgumentException("it has carrier format " + format + ", this provider reads only the"
                        + " signed format " + FORMAT);
            }
            int kidLen = Short.toUnsignedInt(b.getShort());
            if (kidLen == 0 || kidLen > KeyVaultKeyId.MAX_CHARS) {
                throw new IllegalArgumentException("its key id length " + kidLen + " is out of range");
            }
            byte[] kidBytes = new byte[kidLen];
            b.get(kidBytes);
            KeyVaultKeyId kid;
            try {
                kid = KeyVaultKeyId.parse(new String(kidBytes, StandardCharsets.US_ASCII));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("its key id is not a Key Vault key identifier");
            }
            if (!kid.versioned()) {
                throw new IllegalArgumentException("its key id names no key version");
            }
            byte[] wrapped = rsaSized(b, "wrapped key");
            byte[] nonce = new byte[NONCE_BYTES];
            b.get(nonce);
            byte[] sealed = new byte[SEALED_BYTES];
            b.get(sealed);
            byte[] sig = rsaSized(b, "signature");
            if (b.hasRemaining()) {
                throw new IllegalArgumentException("it has " + b.remaining() + " trailing bytes");
            }
            return new SealedCarrier(kid, wrapped, nonce, sealed, sig);
        } catch (java.nio.BufferUnderflowException e) {
            throw new IllegalArgumentException("it is truncated (" + blob.length + " bytes)");
        }
    }

    private static byte[] rsaSized(ByteBuffer b, String what) {
        int len = Short.toUnsignedInt(b.getShort());
        if (len < MIN_RSA_BYTES || len > MAX_RSA_BYTES) {
            throw new IllegalArgumentException("its " + what + " is " + len + " bytes, not an RSA output of "
                    + MIN_RSA_BYTES + ".." + MAX_RSA_BYTES);
        }
        byte[] out = new byte[len];
        b.get(out);
        return out;
    }

    private byte[] kidBytes() {
        return kid.toString().getBytes(StandardCharsets.US_ASCII);
    }

    private byte[] header() {
        byte[] kidBytes = kidBytes();
        return ByteBuffer.allocate(MAGIC.length + 1 + 2 + kidBytes.length + 2 + wrappedKey.length).put(MAGIC)
                .put(FORMAT).putShort((short) kidBytes.length).put(kidBytes).putShort((short) wrappedKey.length)
                .put(wrappedKey).array();
    }

    private byte[] unsignedBytes() {
        byte[] header = header();
        return ByteBuffer.allocate(header.length + nonce.length + sealedSecret.length).put(header).put(nonce)
                .put(sealedSecret).array();
    }

    private byte[] aad(String aadContext) {
        byte[] header = header();
        byte[] ctx = aadContext.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream(header.length + 4 + ctx.length);
        out.writeBytes(header);
        out.writeBytes(ByteBuffer.allocate(4).putInt(ctx.length).array());
        out.writeBytes(ctx);
        return out.toByteArray();
    }

    @Override
    public String toString() {
        return "SealedCarrier[kid=" + kid + ", wrappedLen=" + wrappedKey.length + ", signatureLen=" + signature.length
                + "]";
    }
}
