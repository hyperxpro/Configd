package io.configd.kms.azure;

import io.configd.common.kms.KeyId;
import io.configd.common.kms.KmsUnavailableException;
import io.configd.common.kms.RootKey;
import io.configd.common.kms.WrappedKey;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PublicKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.RSAPublicKeySpec;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The independent review's proofs against the Azure Key Vault provider, kept as regressions: a carrier minted with
 * nothing but the key's public half does not unseal, and a trust-all context installed JVM-wide is not trusted.
 * {@code AzureKeyVaultCarrierAuthenticityTest} covers the signed format's forgeries in depth.
 */
class AzureKeyVaultForgeryAndTrustTest {

    private static final String KEY = "custody";
    private static final String NODE_BEARER = "node-bearer";
    /** Models a principal holding only {@code keys/read} (Key Vault Reader): it may read the key's public JWK. */
    private static final String READER_BEARER = "reader-bearer";
    private static final Pattern JSON_FIELD = Pattern.compile("\"(kid|n|e)\"\\s*:\\s*\"([^\"]*)\"");

    /**
     * RSA-OAEP wrap is a PUBLIC-key operation, so an attacker who can read the key's public JWK (keys/read) can
     * choose K, wrap it locally, and GCM-seal a custody secret of its own choosing under K with the (non-secret)
     * aad.context, with no wrapKey permission, no private key and no Key Vault write. Were such a carrier unsealed,
     * K_keyringMac and KEK_wrap would be HKDF-derived from the attacker's secret on any node whose keyring is minted
     * afterwards. It is refused: only a carrier signed with the custody key's private half unseals.
     */
    @Test
    void aCarrierMintedFromThePublicKeyAloneDoesNotUnseal() throws Exception {
        try (FakeKeyVault kv = new FakeKeyVault()) {
            kv.createKey(KEY);
            kv.accept(NODE_BEARER);
            kv.accept(READER_BEARER);

            // 1. Attacker: read the public JWK (GET /keys/custody), nothing else.
            HttpClient http = HttpClient.newBuilder().sslContext(trustingFixtureCa()).build();
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(kv.keyUrl(KEY) + "?api-version=7.6"))
                    .header("Authorization", "Bearer " + READER_BEARER).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, r.statusCode(), r.body());
            Map<String, String> jwk = fields(r.body());
            String kid = jwk.get("kid");
            PublicKey pub = KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(
                    new BigInteger(1, Base64.getUrlDecoder().decode(jwk.get("n"))),
                    new BigInteger(1, Base64.getUrlDecoder().decode(jwk.get("e")))));

            // 2. Attacker's choices: K and the custody secret the victim will adopt.
            byte[] k = new byte[32];
            Arrays.fill(k, (byte) 0x4b);
            byte[] chosenSecret = "attacker-chosen custody secret!!".getBytes(StandardCharsets.US_ASCII);
            assertEquals(32, chosenSecret.length);
            byte[] nonce = new byte[12];

            // 3. RSA-OAEP-256 locally, with the public key only.
            Cipher rsa = Cipher.getInstance("RSA/ECB/OAEPPadding");
            rsa.init(Cipher.ENCRYPT_MODE, pub, new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256,
                    PSource.PSpecified.DEFAULT));
            byte[] wrappedK = rsa.doFinal(k);

            // 4. The documented carrier layout, built by hand (not with SealedCarrier.seal).
            byte[] kidBytes = kid.getBytes(StandardCharsets.US_ASCII);
            ByteBuffer header = ByteBuffer.allocate(4 + 1 + 2 + kidBytes.length + 2 + wrappedK.length);
            header.put(new byte[] {'C', 'D', 'A', 'Z'}).put((byte) 1).putShort((short) kidBytes.length).put(kidBytes)
                    .putShort((short) wrappedK.length).put(wrappedK);
            byte[] ctx = "node-A".getBytes(StandardCharsets.UTF_8); // aad.context: non-secret (the signing-key id)
            byte[] aad = ByteBuffer.allocate(header.capacity() + 4 + ctx.length).put(header.array())
                    .putInt(ctx.length).put(ctx).array();
            Cipher gcm = Cipher.getInstance("AES/GCM/NoPadding");
            gcm.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(k, "AES"), new GCMParameterSpec(128, nonce));
            gcm.updateAAD(aad);
            byte[] sealed = gcm.doFinal(chosenSecret);
            byte[] blob = ByteBuffer.allocate(header.capacity() + nonce.length + sealed.length).put(header.array())
                    .put(nonce).put(sealed).array();
            WrappedKey forged = new WrappedKey(new KeyId(AzureKeyVaultProvider.TYPE, kid, 1), blob, Map.of());
            int wrapsBefore = kv.calls("wrapKey");

            // 5. Victim node boots with its own identity and configuration.
            AzureKeyVaultProvider victim = Providers.withBearer(
                    Providers.settings(kv, KEY, "node-A", Duration.ofSeconds(60)), NODE_BEARER);
            RootKey root;
            try {
                root = victim.unwrap(forged);
            } catch (KmsUnavailableException refused) {
                return; // the carrier's authenticity was checked: the property holds
            }
            byte[] adopted = root.withMaterial(byte[]::clone);
            assertEquals(wrapsBefore, kv.calls("wrapKey"), "the attacker never called wrapKey");
            fail("a carrier minted with nothing but the key's PUBLIC JWK unsealed, and the node adopted the attacker's"
                    + " chosen custody secret (adopted == chosen: " + Arrays.equals(adopted, chosenSecret) + ")");
        }
    }

    /**
     * The same forgery in the signed format, so that it reaches the signature check rather than the format check: the
     * carrier names the genuine, listed key version, and the attacker, holding no private half of it, signs with a key
     * of its own. Without the signature check this carrier unseals to the attacker's secret.
     */
    @Test
    void aSignedFormatCarrierMintedFromThePublicKeyAloneDoesNotUnseal() throws Exception {
        try (FakeKeyVault kv = new FakeKeyVault()) {
            kv.createKey(KEY);
            kv.accept(NODE_BEARER);
            kv.accept(READER_BEARER);
            HttpClient http = HttpClient.newBuilder().sslContext(trustingFixtureCa()).build();
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(kv.keyUrl(KEY) + "?api-version=7.6"))
                    .header("Authorization", "Bearer " + READER_BEARER).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, r.statusCode(), r.body());
            Map<String, String> jwk = fields(r.body());
            String kid = jwk.get("kid");
            PublicKey pub = KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(
                    new BigInteger(1, Base64.getUrlDecoder().decode(jwk.get("n"))),
                    new BigInteger(1, Base64.getUrlDecoder().decode(jwk.get("e")))));
            byte[] k = new byte[32];
            Arrays.fill(k, (byte) 0x4b);
            byte[] chosenSecret = "attacker-chosen custody secret!!".getBytes(StandardCharsets.US_ASCII);
            Cipher rsa = Cipher.getInstance("RSA/ECB/OAEPPadding");
            rsa.init(Cipher.ENCRYPT_MODE, pub, new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256,
                    PSource.PSpecified.DEFAULT));
            SealedCarrier unsigned = SealedCarrier.seal(KeyVaultKeyId.parse(kid), rsa.doFinal(k), k, new byte[12],
                    chosenSecret, "node-A");
            java.security.KeyPairGenerator g = java.security.KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            SealedCarrier forged = unsigned.withSignature(SealedCarrierTest.ps256(g.generateKeyPair(),
                    unsigned.signedMessage("node-A")));
            int unwrapsBefore = kv.calls("unwrapKey:any");

            AzureKeyVaultProvider victim = Providers.withBearer(
                    Providers.settings(kv, KEY, "node-A", Duration.ofSeconds(60)), NODE_BEARER);
            RootKey root;
            try {
                root = victim.unwrap(new WrappedKey(new KeyId(AzureKeyVaultProvider.TYPE, kid, 1), forged.encode(),
                        Map.of()));
            } catch (KmsUnavailableException refused) {
                assertTrue(refused.getMessage().contains("signature does not verify"), refused.getMessage());
                assertEquals(unwrapsBefore, kv.calls("unwrapKey:any"), "refused before anything was unwrapped");
                return;
            }
            fail("a signed-format carrier minted with nothing but the key's PUBLIC JWK unsealed, and the node adopted"
                    + " the attacker's chosen custody secret (adopted == chosen: "
                    + Arrays.equals(root.withMaterial(byte[]::clone), chosenSecret) + ")");
        }
    }

    /**
     * Any code in the JVM can call {@code SSLContext.setDefault(trustAll)}. That must not make the provider send its
     * bearer token and K to a server no trust anchor vouches for: without tls.ca.file the provider builds its own
     * context from the JDK's default anchors (ProviderHttpClient.sslContext), never the installed default.
     */
    @Test
    void aJvmWideTrustAllDefaultContextIsNotTrustedForKeyVault() throws Exception {
        SSLContext original = SSLContext.getDefault();
        try (FakeKeyVault kv = new FakeKeyVault()) {
            kv.createKey(KEY);
            kv.accept(NODE_BEARER);
            Map<String, String> settings = Providers.settings(kv, KEY, "node-A", Duration.ofSeconds(60));
            settings.remove(Providers.P + "tls.ca.file"); // production default: JDK trust

            // Control: the fixture's self-signed certificate is not in the JDK trust store, so this must fail at TLS.
            KmsUnavailableException control = org.junit.jupiter.api.Assertions.assertThrows(
                    KmsUnavailableException.class, () -> Providers.withBearer(settings, NODE_BEARER).generateRootKey());
            assertTrue(control.getMessage().contains("TLS failure"), control.getMessage());
            assertEquals(0, kv.calls("wrapKey"), "control: no authenticated request reaches an untrusted server");

            SSLContext trustAll = SSLContext.getInstance("TLS");
            trustAll.init(null, new TrustManager[] {new TrustAll()}, null);
            SSLContext.setDefault(trustAll);
            try {
                Providers.withBearer(settings, NODE_BEARER).generateRootKey();
            } catch (KmsUnavailableException e) {
                // fall through to the request count
            }
            assertEquals(0, kv.calls("wrapKey"), "with a JVM-wide trust-all default SSLContext the provider sent its"
                    + " bearer token and K (wrapKey) to a server whose certificate no trust anchor vouches for");
        } finally {
            SSLContext.setDefault(original);
        }
    }

    // ------------------------------------------------------------------ helpers

    static final class TrustAll implements X509TrustManager {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }

    private static SSLContext trustingFixtureCa() throws Exception {
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        try (InputStream in = Files.newInputStream(TestTls.get().caPem)) {
            ks.setCertificateEntry("fixture", CertificateFactory.getInstance("X.509").generateCertificate(in));
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    private static Map<String, String> fields(String json) {
        Map<String, String> out = new java.util.HashMap<>();
        Matcher m = JSON_FIELD.matcher(json);
        while (m.find()) {
            out.putIfAbsent(m.group(1), m.group(2));
        }
        return out;
    }
}
