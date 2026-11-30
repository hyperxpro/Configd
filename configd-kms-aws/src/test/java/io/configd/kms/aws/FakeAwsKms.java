package io.configd.kms.aws;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import software.amazon.awssdk.protocols.jsoncore.JsonNode;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * In-process AWS KMS double over real HTTP, speaking the {@code x-amz-json-1.1} protocol the SDK sends. It is
 * faithful where the contract suite needs it to be:
 * <ul>
 *   <li>every request's SigV4 signature is recomputed and checked against the registered secret key, so a wrong
 *       secret, an unknown access key or a wrong region scope is rejected as AWS rejects it;</li>
 *   <li>every key holds real AES-256-GCM versions, and the EncryptionContext is bound into the GCM AAD with an
 *       unambiguous length-prefixed encoding, so a wrong context and a tampered blob fail the tag check;</li>
 *   <li>{@code Decrypt} with a {@code KeyId} other than the blob's key answers {@code IncorrectKeyException};</li>
 *   <li>{@link #rotate} adds a backing-key version under the same ARN, and old blobs keep decrypting.</li>
 * </ul>
 * It also answers STS {@code AssumeRoleWithWebIdentity} for a registered token, issuing session credentials the
 * KMS side then accepts, so the IRSA path of the default credential chain can be exercised end to end.
 *
 * <p>Fault injection: {@link #script} answers an operation with a fixed status and body, {@link #delay} holds it
 * first, and {@link #drip} answers with headers and then a body that never finishes.
 */
final class FakeAwsKms implements AutoCloseable {

    static final String ACCOUNT = "111122223333";
    private static final byte BLOB_VERSION = 1;
    private static final int UUID_LEN = 36;
    private static final int IV_LEN = 12;
    private static final int HEADER_LEN = 1 + UUID_LEN + 4 + IV_LEN;

    private final String region;
    private final HttpServer server;
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "fake-aws-kms");
        t.setDaemon(true);
        return t;
    });
    private final SecureRandom rng = new SecureRandom();
    private final Map<String, List<byte[]>> keys = new ConcurrentHashMap<>();
    private final Map<String, String> aliases = new ConcurrentHashMap<>();
    private final Map<String, String> secrets = new ConcurrentHashMap<>();
    private final Map<String, String> sessionTokens = new ConcurrentHashMap<>();
    private final Map<String, String> webIdentityTokens = new ConcurrentHashMap<>();
    private final Map<String, String[]> scripted = new ConcurrentHashMap<>();
    private final Map<String, Long> delays = new ConcurrentHashMap<>();
    private final Map<String, Boolean> drips = new ConcurrentHashMap<>();
    private final Map<String, Boolean> echoes = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicInteger cutDrips = new AtomicInteger();
    private volatile boolean closed;

    FakeAwsKms(String region) throws IOException {
        this.region = region;
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        // Multi-threaded: a dripping or delayed handler must not stall other providers' requests.
        server.setExecutor(executor);
        server.start();
    }

    URI endpoint() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    /** Creates a symmetric key and returns its ARN. */
    String createKey() {
        String id = UUID.randomUUID().toString();
        List<byte[]> versions = new ArrayList<>();
        versions.add(newKeyMaterial());
        keys.put(id, versions);
        return arn(id);
    }

    void alias(String aliasName, String keyArn) {
        aliases.put(aliasName, keyIdOf(keyArn));
    }

    void credentials(String accessKeyId, String secretAccessKey) {
        secrets.put(accessKeyId, secretAccessKey);
    }

    /**
     * Session credentials: every request signed with {@code accessKeyId} must also carry {@code sessionToken} in
     * {@code X-Amz-Security-Token}, or it is refused as an unknown client. A test that checks the token never reaches
     * a log can then also prove that the token was really sent.
     */
    void credentials(String accessKeyId, String secretAccessKey, String sessionToken) {
        secrets.put(accessKeyId, secretAccessKey);
        sessionTokens.put(accessKeyId, sessionToken);
    }

    /** Lets STS exchange {@code token} (an IRSA projected token) for fresh session credentials. */
    void webIdentityToken(String roleArn, String token) {
        webIdentityTokens.put(token, roleArn);
    }

    /** Adds a new backing-key version under the same ARN; new seals use it, old blobs still decrypt. */
    void rotate(String keyArn) {
        keys.get(keyIdOf(keyArn)).add(newKeyMaterial());
    }

    void script(String operation, int status, String body) {
        scripted.put(operation, new String[]{Integer.toString(status), body});
    }

    void delay(String operation, long millis) {
        delays.put(operation, millis);
    }

    void drip(String operation) {
        drips.put(operation, true);
    }

    /**
     * After the request authenticates, answers it with an error whose message is the whole request body: a
     * backend that accepts the credentials and then reflects the key-material request back.
     */
    void echoAfterAuth(String operation) {
        echoes.put(operation, true);
    }

    /** Requests received so far, of any kind: lets a test prove a code path made no KMS call. */
    int requestCount() {
        return requests.get();
    }

    /** Dripping responses the client hung up on before the body finished (an abandoned exchange was aborted). */
    int cutDrips() {
        return cutDrips.get();
    }

    int calls(String operation) {
        AtomicInteger n = calls.get(operation);
        return n == null ? 0 : n.get();
    }

    private void handle(HttpExchange ex) throws IOException {
        requests.incrementAndGet();
        try (ex) {
            byte[] body = ex.getRequestBody().readAllBytes();
            String target = ex.getRequestHeaders().getFirst("X-Amz-Target");
            if (target == null) {
                handleSts(ex, new String(body, StandardCharsets.UTF_8));
                return;
            }
            String op = target.startsWith("TrentService.") ? target.substring("TrentService.".length()) : target;
            calls.computeIfAbsent(op, k -> new AtomicInteger()).incrementAndGet();
            Long delay = delays.get(op);
            if (delay != null) {
                Thread.sleep(delay);
            }
            if (drips.containsKey(op)) {
                drip(ex);
                return;
            }
            String[] canned = scripted.get(op);
            if (canned != null) {
                send(ex, Integer.parseInt(canned[0]), canned[1]);
                return;
            }
            String authError = verifySignature(ex, body);
            if (authError != null) {
                error(ex, authError, "request authentication failed");
                return;
            }
            if (echoes.containsKey(op)) {
                String echoed = new String(body, StandardCharsets.UTF_8).replace("\\", "\\\\").replace("\"", "\\\"");
                send(ex, 400, "{\"__type\":\"ValidationException\",\"message\":\"" + echoed + "\"}");
                return;
            }
            Map<String, JsonNode> req = JsonNode.parser().parse(body).asObject();
            switch (op) {
                case "Encrypt" -> encrypt(ex, req);
                case "Decrypt" -> decrypt(ex, req);
                default -> error(ex, "UnsupportedOperationException", "not implemented by the fake: " + op);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            // the client went away (deadline hit): exactly what the fault injection provokes
        } catch (RuntimeException e) {
            error(ex, "ValidationException", "malformed request");
        }
    }

    // ---------------------------------------------------------------- KMS

    private void encrypt(HttpExchange ex, Map<String, JsonNode> req) throws IOException {
        String keyId = resolve(string(req, "KeyId"));
        if (keyId == null) {
            error(ex, "NotFoundException", "key not found");
            return;
        }
        byte[] plaintext = Base64.getDecoder().decode(string(req, "Plaintext"));
        if (plaintext.length == 0 || plaintext.length > 4096) {
            error(ex, "ValidationException", "plaintext length out of range");
            return;
        }
        List<byte[]> versions = keys.get(keyId);
        int version = versions.size() - 1;
        byte[] iv = new byte[IV_LEN];
        rng.nextBytes(iv);
        ByteBuffer header = ByteBuffer.allocate(HEADER_LEN)
                .put(BLOB_VERSION).put(keyId.getBytes(StandardCharsets.US_ASCII)).putInt(version).put(iv);
        byte[] sealed = gcm(Cipher.ENCRYPT_MODE, versions.get(version), iv, aad(header.array(), context(req)), plaintext);
        byte[] blob = ByteBuffer.allocate(HEADER_LEN + sealed.length).put(header.array()).put(sealed).array();
        send(ex, 200, "{\"CiphertextBlob\":\"" + Base64.getEncoder().encodeToString(blob) + "\",\"KeyId\":\""
                + arn(keyId) + "\",\"EncryptionAlgorithm\":\"SYMMETRIC_DEFAULT\"}");
    }

    private void decrypt(HttpExchange ex, Map<String, JsonNode> req) throws IOException {
        byte[] blob = Base64.getDecoder().decode(string(req, "CiphertextBlob"));
        if (blob.length < HEADER_LEN + 16 || blob[0] != BLOB_VERSION) {
            error(ex, "InvalidCiphertextException", "");
            return;
        }
        String blobKey = new String(blob, 1, UUID_LEN, StandardCharsets.US_ASCII);
        int version = ByteBuffer.wrap(blob, 1 + UUID_LEN, 4).getInt();
        List<byte[]> versions = keys.get(blobKey);
        if (versions == null || version < 0 || version >= versions.size()) {
            error(ex, "InvalidCiphertextException", "");
            return;
        }
        JsonNode requested = req.get("KeyId");
        if (requested != null && !blobKey.equals(resolve(requested.asString()))) {
            error(ex, "IncorrectKeyException", "The key ID in the request does not identify a CMK that can perform"
                    + " this operation.");
            return;
        }
        byte[] iv = java.util.Arrays.copyOfRange(blob, 1 + UUID_LEN + 4, HEADER_LEN);
        byte[] header = java.util.Arrays.copyOf(blob, HEADER_LEN);
        byte[] plaintext;
        try {
            plaintext = gcm(Cipher.DECRYPT_MODE, versions.get(version), iv, aad(header, context(req)),
                    java.util.Arrays.copyOfRange(blob, HEADER_LEN, blob.length));
        } catch (IllegalStateException e) {
            error(ex, "InvalidCiphertextException", "");
            return;
        }
        send(ex, 200, "{\"KeyId\":\"" + arn(blobKey) + "\",\"Plaintext\":\""
                + Base64.getEncoder().encodeToString(plaintext) + "\",\"EncryptionAlgorithm\":\"SYMMETRIC_DEFAULT\"}");
    }

    private String resolve(String keyId) {
        if (keyId == null) {
            return null;
        }
        String id;
        if (keyId.startsWith("alias/")) {
            id = aliases.get(keyId);
        } else if (keyId.startsWith("arn:")) {
            int alias = keyId.indexOf(":alias/");
            id = alias >= 0 ? aliases.get(keyId.substring(alias + 1))
                    : keyId.equals(arn(keyIdOf(keyId))) ? keyIdOf(keyId) : null;
        } else {
            id = keyId;
        }
        return id != null && keys.containsKey(id) ? id : null;
    }

    private String arn(String keyId) {
        return "arn:aws:kms:" + region + ":" + ACCOUNT + ":key/" + keyId;
    }

    private static String keyIdOf(String keyArn) {
        return keyArn.substring(keyArn.indexOf(":key/") + ":key/".length());
    }

    private static Map<String, String> context(Map<String, JsonNode> req) {
        Map<String, String> ctx = new TreeMap<>();
        JsonNode node = req.get("EncryptionContext");
        if (node != null) {
            node.asObject().forEach((k, v) -> ctx.put(k, v.asString()));
        }
        return ctx;
    }

    /** Header bytes then each context entry as length-prefixed key and value: no two contexts collide. */
    private static byte[] aad(byte[] header, Map<String, String> ctx) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.writeBytes(header);
        ctx.forEach((k, v) -> {
            for (String s : new String[]{k, v}) {
                byte[] b = s.getBytes(StandardCharsets.UTF_8);
                out.writeBytes(ByteBuffer.allocate(4).putInt(b.length).array());
                out.writeBytes(b);
            }
        });
        return out.toByteArray();
    }

    private static byte[] gcm(int mode, byte[] key, byte[] iv, byte[] aad, byte[] input) {
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
            c.updateAAD(aad);
            return c.doFinal(input);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("GCM failure", e);
        }
    }

    private byte[] newKeyMaterial() {
        byte[] k = new byte[32];
        rng.nextBytes(k);
        return k;
    }

    // ---------------------------------------------------------------- SigV4

    /** Returns null when the request is correctly signed by a known principal, else the AWS error code. */
    private String verifySignature(HttpExchange ex, byte[] body) {
        Headers h = ex.getRequestHeaders();
        String auth = h.getFirst("Authorization");
        String amzDate = h.getFirst("X-Amz-Date");
        if (auth == null || amzDate == null || !auth.startsWith("AWS4-HMAC-SHA256 ")) {
            return "MissingAuthenticationTokenException";
        }
        Map<String, String> parts = new HashMap<>();
        for (String p : auth.substring("AWS4-HMAC-SHA256 ".length()).split(",\\s*")) {
            int eq = p.indexOf('=');
            parts.put(p.substring(0, eq), p.substring(eq + 1));
        }
        String[] scope = parts.getOrDefault("Credential", "").split("/");
        if (scope.length != 5) {
            return "IncompleteSignatureException";
        }
        String secret = secrets.get(scope[0]);
        if (secret == null) {
            return "UnrecognizedClientException";
        }
        String expectedToken = sessionTokens.get(scope[0]);
        if (expectedToken != null && !expectedToken.equals(h.getFirst("X-Amz-Security-Token"))) {
            return "UnrecognizedClientException";
        }
        if (!scope[2].equals(region) || !scope[3].equals("kms") || !scope[4].equals("aws4_request")) {
            return "InvalidSignatureException";
        }
        String signedHeaders = parts.getOrDefault("SignedHeaders", "");
        StringBuilder canonicalHeaders = new StringBuilder();
        for (String name : signedHeaders.split(";")) {
            List<String> values = h.get(name);
            if (values == null) {
                return "InvalidSignatureException";
            }
            List<String> trimmed = new ArrayList<>();
            values.forEach(v -> trimmed.add(v.trim().replaceAll(" +", " ")));
            canonicalHeaders.append(name).append(':').append(String.join(",", trimmed)).append('\n');
        }
        String canonicalRequest = ex.getRequestMethod() + "\n" + ex.getRequestURI().getRawPath() + "\n"
                + (ex.getRequestURI().getRawQuery() == null ? "" : ex.getRequestURI().getRawQuery()) + "\n"
                + canonicalHeaders + "\n" + signedHeaders + "\n" + hex(sha256(body));
        String credentialScope = scope[1] + "/" + scope[2] + "/" + scope[3] + "/" + scope[4];
        String stringToSign = "AWS4-HMAC-SHA256\n" + amzDate + "\n" + credentialScope + "\n"
                + hex(sha256(canonicalRequest.getBytes(StandardCharsets.UTF_8)));
        byte[] k = hmac(("AWS4" + secret).getBytes(StandardCharsets.UTF_8), scope[1]);
        k = hmac(k, scope[2]);
        k = hmac(k, scope[3]);
        k = hmac(k, scope[4]);
        String expected = hex(hmac(k, stringToSign));
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                parts.getOrDefault("Signature", "").getBytes(StandardCharsets.US_ASCII))
                ? null : "InvalidSignatureException";
    }

    private static byte[] sha256(byte[] b) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(b);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] hmac(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hex(byte[] b) {
        return HexFormat.of().formatHex(b);
    }

    // ---------------------------------------------------------------- STS (web identity only)

    private void handleSts(HttpExchange ex, String form) throws IOException {
        Map<String, String> params = new HashMap<>();
        for (String pair : form.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                params.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        calls.computeIfAbsent("sts:" + params.get("Action"), k -> new AtomicInteger()).incrementAndGet();
        String role = webIdentityTokens.get(params.getOrDefault("WebIdentityToken", ""));
        if (!"AssumeRoleWithWebIdentity".equals(params.get("Action")) || role == null
                || !role.equals(params.get("RoleArn"))) {
            byte[] err = ("<ErrorResponse xmlns=\"https://sts.amazonaws.com/doc/2011-06-15/\"><Error><Type>Sender</Type>"
                    + "<Code>InvalidIdentityToken</Code><Message>rejected</Message></Error><RequestId>"
                    + UUID.randomUUID() + "</RequestId></ErrorResponse>").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "text/xml");
            ex.sendResponseHeaders(400, err.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(err);
            }
            return;
        }
        String akid = "ASIA" + HexFormat.of().withUpperCase().formatHex(randomBytes(8));
        String secret = Base64.getEncoder().encodeToString(randomBytes(30));
        String token = Base64.getEncoder().encodeToString(randomBytes(48));
        secrets.put(akid, secret);
        sessionTokens.put(akid, token);
        byte[] xml = ("<AssumeRoleWithWebIdentityResponse xmlns=\"https://sts.amazonaws.com/doc/2011-06-15/\">"
                + "<AssumeRoleWithWebIdentityResult><Credentials><AccessKeyId>" + akid + "</AccessKeyId>"
                + "<SecretAccessKey>" + secret + "</SecretAccessKey><SessionToken>" + token + "</SessionToken>"
                + "<Expiration>2099-01-01T00:00:00Z</Expiration></Credentials>"
                + "<SubjectFromWebIdentityToken>system:serviceaccount:configd:configd</SubjectFromWebIdentityToken>"
                + "<AssumedRoleUser><Arn>" + role + "/configd</Arn><AssumedRoleId>AROA0000:configd</AssumedRoleId>"
                + "</AssumedRoleUser></AssumeRoleWithWebIdentityResult><ResponseMetadata><RequestId>"
                + UUID.randomUUID() + "</RequestId></ResponseMetadata></AssumeRoleWithWebIdentityResponse>")
                .getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/xml");
        ex.sendResponseHeaders(200, xml.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(xml);
        }
    }

    private byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        rng.nextBytes(b);
        return b;
    }

    // ---------------------------------------------------------------- plumbing

    private static String string(Map<String, JsonNode> req, String field) {
        JsonNode n = req.get(field);
        return n == null || n.isNull() ? null : n.asString();
    }

    private void drip(HttpExchange ex) throws IOException, InterruptedException {
        ex.getResponseHeaders().set("Content-Type", "application/x-amz-json-1.1");
        ex.sendResponseHeaders(200, 4096);
        try (OutputStream os = ex.getResponseBody()) {
            for (int i = 0; i < 4095 && !closed; i++) {
                os.write(' ');
                os.flush();
                Thread.sleep(100);
            }
        } catch (IOException e) {
            if (!closed) {
                cutDrips.incrementAndGet();
            }
            throw e;
        }
    }

    private static void error(HttpExchange ex, String code, String message) {
        try {
            send(ex, 400, "{\"__type\":\"" + code + "\",\"message\":\"" + message + "\"}");
        } catch (IOException ignored) {
            // client gone
        }
    }

    private static void send(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/x-amz-json-1.1");
        ex.getResponseHeaders().set("x-amzn-RequestId", UUID.randomUUID().toString());
        ex.sendResponseHeaders(status, b.length == 0 ? -1 : b.length);
        if (b.length > 0) {
            try (OutputStream os = ex.getResponseBody()) {
                os.write(b);
            }
        }
    }

    @Override
    public void close() {
        closed = true;
        server.stop(0);
        executor.shutdownNow();
    }
}
