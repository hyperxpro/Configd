package io.configd.kms.azure;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The opaque blob a {@code WrappedKey} carries for this provider. RSA key wrap has no associated data, so the
 * custody secret is sealed locally with AES-256-GCM under a fresh 256-bit key K, and only K is wrapped by Key Vault
 * with RSA-OAEP-256. The GCM associated data binds everything else: the format, the versioned key id, the wrapped K
 * and the configured {@code aad.context}, so a carrier copied to a node with another context, or any spliced or
 * edited part, fails the tag check.
 *
 * <pre>
 *   "CDAZ" | 0x01 | u16 kidLen | kid (ASCII) | u16 wrapLen | wrapped K | 12-byte nonce | 48-byte GCM(secret)
 * </pre>
 *
 * Parsing is strict (exact lengths, nothing trailing), so local bytes are vetted before any request is made.
 */
record SealedCarrier(KeyVaultKeyId kid, byte[] wrappedKey, byte[] nonce, byte[] sealedSecret) {

    static final int SECRET_BYTES = 32;
    static final int KEY_BYTES = 32;
    static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    static final int SEALED_BYTES = SECRET_BYTES + TAG_BITS / 8;
    /** RSA-OAEP output is the modulus size: 2048 to 4096 bits are the RSA sizes Key Vault offers. */
    static final int MIN_WRAPPED_BYTES = 256;
    static final int MAX_WRAPPED_BYTES = 512;
    private static final byte[] MAGIC = {'C', 'D', 'A', 'Z'};
    private static final byte FORMAT_V1 = 1;

    /** Seals {@code secret} under {@code k}; the caller owns and wipes both arrays. */
    static SealedCarrier seal(KeyVaultKeyId kid, byte[] wrappedKey, byte[] k, byte[] nonce, byte[] secret,
                              String aadContext) {
        if (secret.length != SECRET_BYTES || k.length != KEY_BYTES || nonce.length != NONCE_BYTES) {
            throw new IllegalArgumentException("unexpected secret, key or nonce length");
        }
        SealedCarrier header = new SealedCarrier(kid, wrappedKey, nonce, new byte[0]);
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(k, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
            c.updateAAD(header.aad(aadContext));
            return new SealedCarrier(kid, wrappedKey, nonce, c.doFinal(secret));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-256-GCM is unavailable in this JVM [" + e.getClass().getName() + "]");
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

    byte[] encode() {
        ByteBuffer b = ByteBuffer.allocate(headerLength() + NONCE_BYTES + sealedSecret.length);
        writeHeader(b);
        b.put(nonce).put(sealedSecret);
        return b.array();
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
            if (format != FORMAT_V1) {
                throw new IllegalArgumentException("it has carrier format " + format + ", this provider reads "
                        + FORMAT_V1);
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
            int wrapLen = Short.toUnsignedInt(b.getShort());
            if (wrapLen < MIN_WRAPPED_BYTES || wrapLen > MAX_WRAPPED_BYTES) {
                throw new IllegalArgumentException("its wrapped key is " + wrapLen + " bytes, not an RSA-OAEP output of "
                        + MIN_WRAPPED_BYTES + ".." + MAX_WRAPPED_BYTES);
            }
            byte[] wrapped = new byte[wrapLen];
            b.get(wrapped);
            byte[] nonce = new byte[NONCE_BYTES];
            b.get(nonce);
            byte[] sealed = new byte[SEALED_BYTES];
            b.get(sealed);
            if (b.hasRemaining()) {
                throw new IllegalArgumentException("it has " + b.remaining() + " trailing bytes");
            }
            return new SealedCarrier(kid, wrapped, nonce, sealed);
        } catch (java.nio.BufferUnderflowException e) {
            throw new IllegalArgumentException("it is truncated (" + blob.length + " bytes)");
        }
    }

    private int headerLength() {
        return MAGIC.length + 1 + 2 + kidBytes().length + 2 + wrappedKey.length;
    }

    private byte[] kidBytes() {
        return kid.toString().getBytes(StandardCharsets.US_ASCII);
    }

    private void writeHeader(ByteBuffer b) {
        byte[] kidBytes = kidBytes();
        b.put(MAGIC).put(FORMAT_V1).putShort((short) kidBytes.length).put(kidBytes)
                .putShort((short) wrappedKey.length).put(wrappedKey);
    }

    private byte[] aad(String aadContext) {
        ByteBuffer header = ByteBuffer.allocate(headerLength());
        writeHeader(header);
        byte[] ctx = aadContext.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream(header.capacity() + 4 + ctx.length);
        out.writeBytes(header.array());
        out.writeBytes(ByteBuffer.allocate(4).putInt(ctx.length).array());
        out.writeBytes(ctx);
        return out.toByteArray();
    }

    @Override
    public String toString() {
        return "SealedCarrier[kid=" + kid + ", wrappedLen=" + wrappedKey.length + "]";
    }
}
