package io.configd.kms.azure;

import com.azure.security.keyvault.keys.implementation.KeyVaultCredentialPolicy;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.MGF1ParameterSpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;

/**
 * An in-process Key Vault for the keys API subset the provider uses: getKey, wrapkey and unwrapkey, with real
 * RSA-OAEP-256 under real RSA keys, versioned key identifiers, rotation (a new version), disabled versions and the
 * bearer-challenge handshake (401 with {@code WWW-Authenticate} until a known token is presented). It speaks https
 * with the {@link TestTls} identity, because the SDK never sends a token over plain http.
 *
 * <p>Hostile modes: {@link #echoAfterAuth} answers an authenticated wrap or unwrap with an error that echoes the
 * whole request, token header included; {@link #script} answers one operation with any status, body and headers.
 */
final class FakeKeyVault implements AutoCloseable {

    static final String TENANT = "11111111-2222-3333-4444-555555555555";
    private static final Pattern PATH = Pattern.compile("/keys/([0-9A-Za-z-]+)/?([0-9a-f]{32})?(?:/(wrapkey|unwrapkey|sign))?");
    private static final Pattern FIELD = Pattern.compile("\"(alg|value)\"\\s*:\\s*\"([^\"]*)\"");

    record Scripted(int status, String body, Map<String, String> headers) {
    }

    private record Version(String id, KeyPair pair, boolean enabled) {
    }

    private final HttpsServer server;
    private final Map<String, List<Version>> keys = new ConcurrentHashMap<>();
    private final Set<String> tokens = ConcurrentHashMap.newKeySet();
    private final Set<String> echoing = ConcurrentHashMap.newKeySet();
    private final Map<String, Scripted> scripted = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();
    private final List<String> apiVersions = new CopyOnWriteArrayList<>();
    private final AtomicInteger bodiesWithoutToken = new AtomicInteger();
    private volatile String challengeResource = "https://vault.azure.net";

    FakeKeyVault() throws IOException {
        // The SDK caches each vault's challenge in a static map keyed by host:port, and skips the challenge (and its
        // resource verification) for a cached authority. A fake that reuses an earlier fake's ephemeral port in the
        // same JVM would inherit that challenge, so a test of challenge handling could pass or fail by port reuse.
        KeyVaultCredentialPolicy.clearCache();
        server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(TestTls.get().server));
        server.createContext("/", this::handle);
        server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        server.start();
    }

    URI vaultUrl() {
        return URI.create("https://127.0.0.1:" + server.getAddress().getPort());
    }

    /** {@code https://127.0.0.1:<port>/keys/<name>}: the unversioned identifier a deployment configures. */
    String keyUrl(String name) {
        return vaultUrl() + "/keys/" + name;
    }

    /**
     * Every version the key has now, comma-separated: what an operator who created (or rotated to) each of them lists
     * in {@code key.versions}. A version added later, by an import say, is not in a list taken before it.
     */
    synchronized boolean holds(String name) {
        return keys.containsKey(name);
    }

    synchronized String versions(String name) {
        return String.join(",", keys.get(name).stream().map(Version::id).toList());
    }

    /** Creates the key with one version; returns that version's kid. */
    synchronized String createKey(String name) {
        keys.put(name, new ArrayList<>());
        return rotate(name);
    }

    /** Adds a new current version; returns its kid. */
    synchronized String rotate(String name) {
        String v = HexFormat.of().formatHex(java.security.SecureRandom.getSeed(16));
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            keys.get(name).add(new Version(v, g.generateKeyPair(), true));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
        return kid(name, v);
    }

    /**
     * Key Vault's importKey (keys/import): adds a new current version whose key material the CALLER supplies, so the
     * caller holds that version's private half. Returns its kid.
     */
    synchronized String importVersion(String name, KeyPair pair) {
        String v = HexFormat.of().formatHex(java.security.SecureRandom.getSeed(16));
        keys.get(name).add(new Version(v, pair, true));
        return kid(name, v);
    }

    synchronized void disable(String name, String version) {
        List<Version> vs = keys.get(name);
        for (int i = 0; i < vs.size(); i++) {
            if (vs.get(i).id().equals(version)) {
                vs.set(i, new Version(version, vs.get(i).pair(), false));
            }
        }
    }

    void accept(String token) {
        tokens.add(token);
    }

    void echoAfterAuth(String op) {
        echoing.add(op);
    }

    void script(String op, Scripted response) {
        scripted.put(op, response);
    }

    /** Back to the fake's own answers for {@code op}. */
    void unscript(String op) {
        scripted.remove(op);
    }

    void challengeResource(String resource) {
        this.challengeResource = resource;
    }

    int calls(String op) {
        AtomicInteger n = calls.get(op);
        return n == null ? 0 : n.get();
    }

    /** Requests that carried a body but no token: the SDK must strip the body until it has a challenge. */
    int bodiesWithoutToken() {
        return bodiesWithoutToken.get();
    }

    List<String> apiVersions() {
        return List.copyOf(apiVersions);
    }

    String kid(String name, String version) {
        return vaultUrl() + "/keys/" + name + "/" + version;
    }

    /** The getKey body this vault serves for one version of {@code name}, for scripting a getKey with it. */
    synchronized String getKeyJson(String name, String version) {
        for (Version v : keys.get(name)) {
            if (v.id().equals(version)) {
                RSAPublicKey pub = (RSAPublicKey) v.pair().getPublic();
                return "{\"key\":{\"kid\":\"" + kid(name, v.id()) + "\",\"kty\":\"RSA\",\"key_ops\":[\"wrapKey\","
                        + "\"unwrapKey\",\"sign\",\"verify\"],\"n\":\"" + b64(unsigned(pub.getModulus())) + "\",\"e\":\""
                        + b64(unsigned(pub.getPublicExponent())) + "\"},\"attributes\":{\"enabled\":true}}";
            }
        }
        throw new IllegalArgumentException("no such version");
    }

    private void handle(HttpExchange ex) throws IOException {
        try (ex) {
            byte[] body = ex.getRequestBody().readAllBytes();
            String query = ex.getRequestURI().getRawQuery();
            if (query != null && query.startsWith("api-version=")) {
                apiVersions.add(query.substring("api-version=".length()));
            }
            Matcher m = PATH.matcher(ex.getRequestURI().getPath());
            String op = !m.matches() ? "unknown" : m.group(3) == null ? "getKey" : switch (m.group(3)) {
                case "wrapkey" -> "wrapKey";
                case "unwrapkey" -> "unwrapKey";
                default -> "sign";
            };
            calls.computeIfAbsent(op + ":any", k -> new AtomicInteger()).incrementAndGet();
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            if (auth == null || !auth.startsWith("Bearer ") || !tokens.contains(auth.substring(7))) {
                if (auth == null && body.length > 0) {
                    bodiesWithoutToken.incrementAndGet();
                }
                ex.getResponseHeaders().add("WWW-Authenticate", "Bearer authorization=\"https://login.microsoftonline.com/"
                        + TENANT + "\", resource=\"" + challengeResource + "\"");
                send(ex, 401, auth == null ? "" : error("Unauthorized", "AKV10022: Invalid audience or token"));
                return;
            }
            calls.computeIfAbsent(op, k -> new AtomicInteger()).incrementAndGet();
            Scripted s = scripted.get(op);
            if (s != null) {
                s.headers().forEach((k, v) -> ex.getResponseHeaders().add(k, v));
                send(ex, s.status(), s.body());
                return;
            }
            if (echoing.contains(op)) {
                StringBuilder echo = new StringBuilder(new String(body, StandardCharsets.UTF_8)).append('\n');
                ex.getRequestHeaders().forEach((k, v) -> echo.append(k).append(": ").append(v).append('\n'));
                send(ex, 500, error("InternalServerError", echo.toString()));
                return;
            }
            if (!m.matches()) {
                send(ex, 404, error("NotFound", "no such path"));
                return;
            }
            serve(ex, op, m.group(1), m.group(2), body);
        } catch (RuntimeException e) {
            send(ex, 500, error("InternalServerError", e.getClass().getName()));
        }
    }

    private synchronized void serve(HttpExchange ex, String op, String name, String version, byte[] body)
            throws IOException {
        List<Version> vs = keys.get(name);
        if (vs == null) {
            send(ex, 404, error("KeyNotFound", "A key with (name/id) " + name + " was not found in this key vault."));
            return;
        }
        Version v = null;
        if (version == null) {
            if (!op.equals("getKey")) {
                send(ex, 400, error("BadParameter", "a key version is required for " + op));
                return;
            }
            v = vs.get(vs.size() - 1);
        } else {
            for (Version c : vs) {
                if (c.id().equals(version)) {
                    v = c;
                }
            }
        }
        if (v == null) {
            send(ex, 404, error("KeyNotFound", "no such version"));
            return;
        }
        if (!v.enabled()) {
            send(ex, 403, error("Forbidden", "Operation " + op + " is not allowed on a disabled key."));
            return;
        }
        String kid = kid(name, v.id());
        if (op.equals("getKey")) {
            RSAPublicKey pub = (RSAPublicKey) v.pair().getPublic();
            send(ex, 200, "{\"key\":{\"kid\":\"" + kid + "\",\"kty\":\"RSA\",\"key_ops\":[\"wrapKey\",\"unwrapKey\","
                    + "\"sign\",\"verify\"],"
                    + "\"n\":\"" + b64(unsigned(pub.getModulus())) + "\",\"e\":\"" + b64(unsigned(pub.getPublicExponent()))
                    + "\"},\"attributes\":{\"enabled\":true}}");
            return;
        }
        Map<String, String> fields = new LinkedHashMap<>();
        Matcher f = FIELD.matcher(new String(body, StandardCharsets.UTF_8));
        while (f.find()) {
            fields.put(f.group(1), f.group(2));
        }
        String alg = op.equals("sign") ? "PS256" : "RSA-OAEP-256";
        if (!alg.equals(fields.get("alg")) || fields.get("value") == null) {
            send(ex, 400, error("BadParameter", "unsupported algorithm or missing value"));
            return;
        }
        byte[] in;
        try {
            in = Base64.getUrlDecoder().decode(fields.get("value"));
        } catch (IllegalArgumentException e) {
            send(ex, 400, error("BadParameter", "value is not base64url"));
            return;
        }
        if (op.equals("sign")) {
            if (in.length != 32) {
                send(ex, 400, error("BadParameter", "PS256 signs a 32-byte SHA-256 digest"));
                return;
            }
            try {
                send(ex, 200, "{\"kid\":\"" + kid + "\",\"value\":\"" + b64(pssSign(v.pair(), in)) + "\"}");
            } catch (GeneralSecurityException e) {
                send(ex, 400, error("BadParameter", "Bad Request: " + e.getClass().getSimpleName()));
            }
            return;
        }
        try {
            Cipher c = Cipher.getInstance("RSA/ECB/OAEPPadding");
            OAEPParameterSpec spec = new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256,
                    PSource.PSpecified.DEFAULT);
            if (op.equals("wrapKey")) {
                c.init(Cipher.ENCRYPT_MODE, v.pair().getPublic(), spec);
            } else {
                c.init(Cipher.DECRYPT_MODE, v.pair().getPrivate(), spec);
            }
            send(ex, 200, "{\"kid\":\"" + kid + "\",\"value\":\"" + b64(c.doFinal(in)) + "\"}");
        } catch (GeneralSecurityException e) {
            send(ex, 400, error("BadParameter", "Bad Request: " + e.getClass().getSimpleName()));
        }
    }

    /**
     * RSASSA-PSS over a precomputed SHA-256 digest, as Key Vault's PS256 sign does: RFC 8017 EMSA-PSS-ENCODE (salt as
     * long as the hash, MGF1-SHA-256), then the raw RSA private operation. JCA has no digest-input PSS signer.
     */
    private static byte[] pssSign(KeyPair pair, byte[] mHash) throws GeneralSecurityException {
        java.security.interfaces.RSAPrivateKey priv = (java.security.interfaces.RSAPrivateKey) pair.getPrivate();
        int modBits = priv.getModulus().bitLength();
        int emBits = modBits - 1;
        int emLen = (emBits + 7) / 8;
        int hLen = 32;
        byte[] salt = new byte[hLen];
        new java.security.SecureRandom().nextBytes(salt);
        java.security.MessageDigest sha = java.security.MessageDigest.getInstance("SHA-256");
        sha.update(new byte[8]);
        sha.update(mHash);
        byte[] h = sha.digest(salt);
        byte[] db = new byte[emLen - hLen - 1];
        db[db.length - hLen - 1] = 0x01;
        System.arraycopy(salt, 0, db, db.length - hLen, hLen);
        byte[] mask = mgf1(h, db.length);
        for (int i = 0; i < db.length; i++) {
            db[i] ^= mask[i];
        }
        db[0] &= (byte) (0xFF >>> (8 * emLen - emBits));
        byte[] em = new byte[emLen];
        System.arraycopy(db, 0, em, 0, db.length);
        System.arraycopy(h, 0, em, db.length, hLen);
        em[emLen - 1] = (byte) 0xbc;
        int k = (modBits + 7) / 8;
        byte[] input = new byte[k];
        System.arraycopy(em, 0, input, k - emLen, emLen);
        Cipher raw = Cipher.getInstance("RSA/ECB/NoPadding");
        raw.init(Cipher.DECRYPT_MODE, priv);
        return raw.doFinal(input);
    }

    private static byte[] mgf1(byte[] seed, int len) throws GeneralSecurityException {
        java.security.MessageDigest sha = java.security.MessageDigest.getInstance("SHA-256");
        byte[] out = new byte[len];
        int done = 0;
        for (int counter = 0; done < len; counter++) {
            sha.update(seed);
            sha.update(new byte[]{(byte) (counter >>> 24), (byte) (counter >>> 16), (byte) (counter >>> 8),
                    (byte) counter});
            byte[] block = sha.digest();
            int n = Math.min(block.length, len - done);
            System.arraycopy(block, 0, out, done, n);
            done += n;
        }
        return out;
    }

    private static byte[] unsigned(BigInteger n) {
        byte[] b = n.toByteArray();
        return b[0] == 0 ? java.util.Arrays.copyOfRange(b, 1, b.length) : b;
    }

    private static String b64(byte[] b) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    static String error(String code, String message) {
        return "{\"error\":{\"code\":\"" + code + "\",\"message\":\"" + jsonEscape(message) + "\"}}";
    }

    private static String jsonEscape(String s) {
        StringBuilder sb = new StringBuilder();
        for (char ch : s.toCharArray()) {
            switch (ch) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                default -> {
                    if (ch < 0x20) {
                        sb.append(String.format("\\u%04x", (int) ch));
                    } else {
                        sb.append(ch);
                    }
                }
            }
        }
        return sb.toString();
    }

    private static void send(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        if (!ex.getResponseHeaders().containsKey("x-ms-request-id")) {
            ex.getResponseHeaders().add("x-ms-request-id", java.util.UUID.randomUUID().toString());
        }
        ex.sendResponseHeaders(status, b.length == 0 ? -1 : b.length);
        if (b.length > 0) {
            try (OutputStream out = ex.getResponseBody()) {
                out.write(b);
            }
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
