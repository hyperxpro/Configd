package io.configd.kms.azure;

import io.configd.common.kms.KeyId;
import io.configd.common.kms.KmsProvider;
import io.configd.common.kms.KmsUnavailableException;
import io.configd.common.kms.WrappedKey;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Tampering with a GENUINE carrier, at the provider, against the in-process Key Vault. The claims under test
 * (Configuration.md "Carrier authenticity" and "Key versions", {@link AzureKeyVaultProvider}):
 * <ul>
 *   <li>parsing is strict and local bytes are vetted before any request: a truncated, extended, unknown-format or
 *       unlisted-version carrier makes no Key Vault request at all;</li>
 *   <li>the signature is verified before anything is unwrapped: no altered byte anywhere in a carrier reaches
 *       {@code unwrapKey}, and a carrier re-labelled with another LISTED version of the same key is refused too;</li>
 *   <li>Key Vault must report back exactly the version the carrier names, so a getKey answered for another version
 *       (or with a non-RSA key) is refused, and nothing is unwrapped;</li>
 *   <li>there is no downgrade: no format byte other than 2 is read.</li>
 * </ul>
 * {@link SealedCarrierTest#everyByteOfTheBlobIsCoveredBySignatureOrParse} shows the same at the codec; this shows the
 * provider's ordering (no I/O, or no unwrap) end to end.
 */
class AzureKeyVaultCarrierTamperTest {

    private static final String KEY = "custody";
    private static final String BEARER = "carrier-tamper-bearer";
    private static final String AAD = "node-A";

    private FakeKeyVault kv;
    private String v1;
    private String v2;
    private WrappedKey genuine;
    private byte[] genuineSecret;
    /** The node's settings once the operator listed v1 and v2; taken once, so a later version stays unlisted. */
    private Map<String, String> settings;

    @BeforeEach
    void start() throws IOException, KmsUnavailableException {
        kv = new FakeKeyVault();
        v1 = kv.createKey(KEY);
        kv.accept(BEARER);
        try (KmsProvider p = Providers.withBearer(Providers.settings(kv, KEY, AAD, Duration.ofSeconds(120)), BEARER)) {
            KmsProvider.Provisioned prov = p.generateRootKey();
            genuine = prov.wrapped();
            genuineSecret = prov.rootKey().withMaterial(byte[]::clone);
        }
        // A rotation the operator listed: the node accepts both versions from now on.
        v2 = kv.rotate(KEY);
        settings = Providers.settings(kv, KEY, AAD, Duration.ofSeconds(120));
    }

    @AfterEach
    void stop() {
        kv.close();
    }

    private KmsProvider node() {
        return Providers.withBearer(settings, BEARER);
    }

    private int requests() {
        return kv.calls("getKey:any") + kv.calls("wrapKey:any") + kv.calls("unwrapKey:any") + kv.calls("sign:any")
                + kv.calls("unknown:any");
    }

    private static WrappedKey carrier(String reference, byte[] blob) {
        return new WrappedKey(new KeyId(AzureKeyVaultProvider.TYPE, reference, 1), blob, Map.of());
    }

    /** Refused on the provider's own judgement (never a deadline or transport failure), with its message. */
    private String refused(WrappedKey w, String what) {
        try (KmsProvider p = node()) {
            byte[] got = p.unwrap(w).withMaterial(byte[]::clone);
            fail(what + ": the provider unsealed it (secret is the genuine one: " + Arrays.equals(got, genuineSecret)
                    + ")");
            return null;
        } catch (KmsUnavailableException e) {
            String msg = String.valueOf(e.getMessage());
            assertTrue(!msg.contains("did not complete within") && !msg.contains("timed out")
                    && !msg.contains("transport failure"), what + ": inconclusive, not a judgement: " + msg);
            return msg;
        }
    }

    @Test
    void theGenuineCarrierStillUnsealsUnderBothListedVersions() throws Exception {
        try (KmsProvider p = node()) {
            assertArrayEquals(genuineSecret, p.unwrap(genuine).withMaterial(byte[]::clone));
        }
    }

    @Test
    void everyFieldOfAGenuineCarrierIsCoveredBeforeUnwrap() {
        byte[] blob = genuine.ciphertext();
        List<Integer> positions = fieldSamples(blob);
        List<String> unwrapped = new ArrayList<>();
        for (int pos : positions) {
            byte[] t = blob.clone();
            t[pos] ^= 0x01;
            int unwrapsBefore = kv.calls("unwrapKey:any");
            refused(carrier(genuine.keyId().reference(), t), "flipped bit 0 of byte " + pos);
            if (kv.calls("unwrapKey:any") != unwrapsBefore) {
                unwrapped.add(Integer.toString(pos));
            }
        }
        assertTrue(unwrapped.isEmpty(), "a carrier with an altered byte reached unwrapKey; byte offsets " + unwrapped
                + " of " + blob.length);
    }

    @Test
    void truncatedExtendedOrUnknownFormatCarriersMakeNoRequestAtAll() {
        byte[] blob = genuine.ciphertext();
        String ref = genuine.keyId().reference();
        List<byte[]> bad = new ArrayList<>();
        for (int cut : fieldBoundaries(blob)) {
            bad.add(Arrays.copyOf(blob, cut));
        }
        bad.add(Arrays.copyOf(blob, blob.length - 1));
        bad.add(Arrays.copyOf(blob, blob.length + 1));
        bad.add(new byte[0]);
        for (byte[] b : bad) {
            int before = requests();
            String msg = refused(carrier(ref, b), b.length + "-byte carrier (genuine is " + blob.length + ")");
            assertEquals(before, requests(), "a " + b.length + "-byte carrier made a Key Vault request: " + msg);
            assertTrue(msg.contains("no Key Vault request was made"), msg);
        }
        for (int format : new int[]{0, 1, 3, 0x7f, 0x80, 0xff}) {
            byte[] t = blob.clone();
            t[4] = (byte) format;
            int before = requests();
            String msg = refused(carrier(ref, t), "format byte " + format);
            assertEquals(before, requests(), "format " + format + " made a Key Vault request");
            assertTrue(msg.contains("carrier format"), "format " + format + ": " + msg);
        }
    }

    @Test
    void aCarrierNamingAnUnlistedVersionIsRefusedBeforeAnyRequest() {
        String v3 = kv.rotate(KEY); // a version nobody listed (an import, say)
        WrappedKey relabelled = relabel(genuine, v3);
        int before = requests();
        String msg = refused(relabelled, "a carrier relabelled with the unlisted version " + v3);
        assertEquals(before, requests(), "the unlisted version was refused only after a request: " + msg);
        assertTrue(msg.contains("not one this node accepts"), msg);
    }

    @Test
    void aGenuineCarrierRelabelledWithAnotherListedVersionIsRefusedBeforeUnwrap() {
        // Sealed and signed under v1; the node lists v1 and v2. Swapping the kid in the blob and the reference to v2
        // passes every local check, so only the signature (verified under v2's public key) can stop it.
        WrappedKey relabelled = relabel(genuine, v2);
        int unwraps = kv.calls("unwrapKey:any");
        String msg = refused(relabelled, "a genuine v1 carrier relabelled as v2");
        assertTrue(msg.contains("signature does not verify"), msg);
        assertEquals(unwraps, kv.calls("unwrapKey:any"), "the relabelled carrier reached unwrapKey");

        // The reference alone, or the blob alone, disagreeing with the other: refused before any request.
        SealedCarrier c = SealedCarrier.decode(genuine.ciphertext());
        int before = requests();
        refused(carrier(v2, genuine.ciphertext()), "reference v2 over a v1 blob");
        refused(carrier(genuine.keyId().reference(), relabelled.ciphertext()), "reference v1 over a v2 blob");
        assertEquals(before, requests(), "a reference/blob version mismatch made a request");
        assertEquals(KeyVaultKeyId.parse(v1), c.kid());
    }

    @Test
    void aGetKeyAnsweredForAnotherVersionOrWithANonRsaKeyIsRefusedBeforeUnwrap() {
        // A hostile or confused Key Vault (or a path that rewrites responses) answers getKey: the provider must not
        // verify the carrier against a key that is not exactly the version the carrier names.
        String otherVersionJwk = kv.getKeyJson(KEY, KeyVaultKeyId.parse(v2).version());
        String ecJwk = "{\"key\":{\"kid\":\"" + v1 + "\",\"kty\":\"EC\",\"crv\":\"P-256\",\"x\":\"AA\",\"y\":\"AA\"},"
                + "\"attributes\":{\"enabled\":true}}";
        for (String body : List.of(otherVersionJwk, ecJwk)) {
            kv.script("getKey", new FakeKeyVault.Scripted(200, body, Map.of()));
            int unwraps = kv.calls("unwrapKey:any");
            String msg = refused(genuine, "getKey answered with " + body.substring(0, Math.min(60, body.length())));
            assertEquals(unwraps, kv.calls("unwrapKey:any"), "unwrapKey was reached after a bad getKey: " + msg);
        }
    }

    /** The genuine carrier with its kid (blob and reference alike) rewritten to {@code kid}; signature untouched. */
    private static WrappedKey relabel(WrappedKey w, String kid) {
        SealedCarrier c = SealedCarrier.decode(w.ciphertext());
        SealedCarrier swapped = new SealedCarrier(KeyVaultKeyId.parse(kid), c.wrappedKey(), c.nonce(),
                c.sealedSecret(), c.signature());
        return carrier(kid, swapped.encode());
    }

    /** Offsets where each field of the v2 layout starts, and its end. */
    private static List<Integer> fieldBoundaries(byte[] blob) {
        ByteBuffer b = ByteBuffer.wrap(blob);
        List<Integer> out = new ArrayList<>();
        out.add(0);
        out.add(4); // format
        out.add(5); // u16 kidLen
        int kidLen = Short.toUnsignedInt(b.getShort(5));
        int wrapLenAt = 7 + kidLen;
        out.add(7);
        out.add(wrapLenAt);
        int wrapLen = Short.toUnsignedInt(b.getShort(wrapLenAt));
        int nonceAt = wrapLenAt + 2 + wrapLen;
        out.add(wrapLenAt + 2);
        out.add(nonceAt);
        int sealedAt = nonceAt + SealedCarrier.NONCE_BYTES;
        out.add(sealedAt);
        int sigLenAt = sealedAt + SealedCarrier.SEALED_BYTES;
        out.add(sigLenAt);
        out.add(sigLenAt + 2);
        return out;
    }

    /** The first, middle and last byte of every field (every byte of the short ones). */
    private static List<Integer> fieldSamples(byte[] blob) {
        List<Integer> starts = fieldBoundaries(blob);
        starts.add(blob.length);
        TreeSet<Integer> out = new TreeSet<>();
        for (int i = 0; i + 1 < starts.size(); i++) {
            int from = starts.get(i);
            int to = starts.get(i + 1);
            if (to - from <= 5) {
                for (int p = from; p < to; p++) {
                    out.add(p);
                }
            } else {
                out.add(from);
                out.add(from + 1);
                out.add((from + to) / 2);
                out.add(to - 1);
            }
        }
        return new ArrayList<>(out);
    }

    @Test
    void theSamplesReallyCoverEveryField() {
        byte[] blob = genuine.ciphertext();
        List<Integer> b = fieldBoundaries(blob);
        assertEquals(10, b.size());
        assertEquals("CDAZ", new String(blob, 0, 4, StandardCharsets.US_ASCII));
        assertEquals(blob.length, b.get(b.size() - 1) + Short.toUnsignedInt(ByteBuffer.wrap(blob).getShort(
                b.get(b.size() - 2))), "the boundaries walk the whole carrier");
    }
}
