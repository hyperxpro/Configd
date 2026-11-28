package io.configd.kms.vault;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * In-process Vault Transit double over real HTTP. It is cryptographically faithful where the contract
 * suite needs it to be: every named key holds real AES-256-GCM versions, the {@code associated_data} is
 * bound as GCM AAD, and the ciphertext is Vault's own shape ({@code vault:vN:base64(nonce||ct||tag)}), so a
 * wrong key, a wrong AAD and a tampered carrier are each rejected by a failed tag check, exactly as real
 * Vault rejects them. AppRole login checks the configured role/secret pair.
 *
 * <p>Fault injection for the deadline and redaction tests: {@link #dripOn} answers a matching path with
 * headers and then a body that never finishes; {@link #echoErrorsOn} answers it with a non-JSON 500 whose
 * body is the raw request (what an echoing proxy would do).
 */
final class FakeVaultTransit implements AutoCloseable {

    static final String ROLE_ID = "role-1";
    static final String SECRET_ID = "s3cr3t-approle-secret-id-0001";
    static final String CLIENT_TOKEN = "hvs.fake-client-token-0003";

    private final HttpServer server;
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "fake-vault");
        t.setDaemon(true);
        return t;
    });
    private final String mount;
    private final Map<String, List<byte[]>> keys = new ConcurrentHashMap<>();
    private final SecureRandom rng = new SecureRandom();
    private final AtomicInteger requests = new AtomicInteger();
    private final Set<String> dripPaths = ConcurrentHashMap.newKeySet();
    private final Set<String> echoPaths = ConcurrentHashMap.newKeySet();
    private final Map<String, Long> delays = new ConcurrentHashMap<>();
    private volatile boolean closed;

    FakeVaultTransit(String mount, String... keyNames) throws IOException {
        this(null, mount, keyNames);
    }

    /** As {@link #FakeVaultTransit(String, String...)}, but served over TLS with {@code tls} when non-null. */
    FakeVaultTransit(javax.net.ssl.SSLContext tls, String mount, String... keyNames) throws IOException {
        this.mount = mount;
        for (String k : keyNames) {
            List<byte[]> versions = new ArrayList<>();
            versions.add(newKey());
            keys.put(k, versions);
        }
        InetSocketAddress bind = new InetSocketAddress("127.0.0.1", 0);
        if (tls == null) {
            this.server = HttpServer.create(bind, 0);
        } else {
            com.sun.net.httpserver.HttpsServer https = com.sun.net.httpserver.HttpsServer.create(bind, 0);
            https.setHttpsConfigurator(new com.sun.net.httpserver.HttpsConfigurator(tls));
            this.server = https;
        }
        server.createContext("/", this::handle);
        // Multi-threaded: a dripping handler must not stall the requests of other tests' providers.
        server.setExecutor(executor);
        server.start();
    }

    String baseUrl() {
        String scheme = server instanceof com.sun.net.httpserver.HttpsServer ? "https" : "http";
        return scheme + "://127.0.0.1:" + server.getAddress().getPort();
    }

    /** Requests received so far, of any kind: lets a test prove a code path made no Vault call. */
    int requestCount() {
        return requests.get();
    }

    /** Adds a new version to {@code keyName}; prior versions are retained, so old ciphertext still decrypts. */
    void rotate(String keyName) {
        keys.get(keyName).add(newKey());
    }

    void dripOn(String pathFragment) {
        dripPaths.add(pathFragment);
    }

    void echoErrorsOn(String pathFragment) {
        echoPaths.add(pathFragment);
    }

    /** Answers a matching path normally, but only after {@code millis}. */
    void delayOn(String pathFragment, long millis) {
        delays.put(pathFragment, millis);
    }

    private byte[] newKey() {
        byte[] k = new byte[32];
        rng.nextBytes(k);
        return k;
    }

    private void handle(HttpExchange ex) throws IOException {
        requests.incrementAndGet();
        try {
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            byte[] requestBody = ex.getRequestBody().readAllBytes();
            for (Map.Entry<String, Long> d : delays.entrySet()) {
                if (path.contains(d.getKey())) {
                    try {
                        Thread.sleep(d.getValue());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
            if (matches(dripPaths, path)) {
                drip(ex);
                return;
            }
            if (matches(echoPaths, path)) {
                // Body first, so even a client quoting only a short prefix of the error body would leak it.
                StringBuilder echo = new StringBuilder(new String(requestBody, StandardCharsets.UTF_8));
                echo.append('\n').append(method).append(' ').append(path).append('\n');
                ex.getRequestHeaders().forEach((k, v) -> echo.append(k).append(": ").append(v).append('\n'));
                ex.getResponseHeaders().set("Content-Type", "text/plain");
                send(ex, 500, echo.toString());
                return;
            }
            if (path.equals("/v1/sys/health") && method.equals("GET")) {
                send(ex, 200, "{\"initialized\":true,\"sealed\":false}");
                return;
            }
            Object body = requestBody.length == 0 ? Map.of() : Json.parse(new String(requestBody, StandardCharsets.UTF_8));
            if (path.equals("/v1/auth/approle/login") && method.equals("POST")) {
                if (!ROLE_ID.equals(Json.string(body, "role_id")) || !SECRET_ID.equals(Json.string(body, "secret_id"))) {
                    send(ex, 400, "{\"errors\":[\"invalid role or secret ID\"]}");
                    return;
                }
                send(ex, 200, "{\"auth\":{\"client_token\":\"" + CLIENT_TOKEN + "\",\"lease_duration\":600}}");
                return;
            }
            if (!CLIENT_TOKEN.equals(ex.getRequestHeaders().getFirst("X-Vault-Token"))) {
                send(ex, 403, "{\"errors\":[\"permission denied\"]}");
                return;
            }
            String prefix = "/v1/" + mount + "/";
            if (!path.startsWith(prefix)) {
                send(ex, 404, "{\"errors\":[\"no handler for route\"]}");
                return;
            }
            String[] opAndKey = path.substring(prefix.length()).split("/");
            if (opAndKey.length == 3 && opAndKey[0].equals("keys") && opAndKey[2].equals("rotate")) {
                if (!keys.containsKey(opAndKey[1])) {
                    send(ex, 400, "{\"errors\":[\"key not found\"]}");
                    return;
                }
                rotate(opAndKey[1]);
                ex.sendResponseHeaders(204, -1);
                ex.close();
                return;
            }
            if (opAndKey.length != 2) {
                send(ex, 404, "{\"errors\":[\"no handler for route\"]}");
                return;
            }
            List<byte[]> versions = keys.get(opAndKey[1]);
            if (versions == null) {
                send(ex, 400, "{\"errors\":[\"encryption key not found\"]}");
                return;
            }
            byte[] aad = Base64.getDecoder().decode(nn(Json.string(body, "associated_data")));
            switch (opAndKey[0]) {
                case "encrypt" -> {
                    byte[] pt = Base64.getDecoder().decode(nn(Json.string(body, "plaintext")));
                    send(ex, 200, "{\"data\":{\"ciphertext\":\"" + seal(versions, versions.size(), pt, aad) + "\"}}");
                }
                case "decrypt", "rewrap" -> {
                    byte[] pt = open(versions, nn(Json.string(body, "ciphertext")), aad);
                    if (pt == null) {
                        send(ex, 400, "{\"errors\":[\"cipher: message authentication failed\"]}");
                    } else if (opAndKey[0].equals("decrypt")) {
                        send(ex, 200, "{\"data\":{\"plaintext\":\"" + Base64.getEncoder().encodeToString(pt) + "\"}}");
                    } else {
                        send(ex, 200, "{\"data\":{\"ciphertext\":\"" + seal(versions, versions.size(), pt, aad) + "\"}}");
                    }
                }
                default -> send(ex, 404, "{\"errors\":[\"no handler for route\"]}");
            }
        } catch (RuntimeException | GeneralSecurityException e) {
            send(ex, 500, "{\"errors\":[\"internal error\"]}");
        }
    }

    private String seal(List<byte[]> versions, int version, byte[] pt, byte[] aad) throws GeneralSecurityException {
        byte[] nonce = new byte[12];
        rng.nextBytes(nonce);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(versions.get(version - 1), "AES"), new GCMParameterSpec(128, nonce));
        c.updateAAD(aad);
        byte[] ct = c.doFinal(pt);
        byte[] out = ByteBuffer.allocate(nonce.length + ct.length).put(nonce).put(ct).array();
        return "vault:v" + version + ":" + Base64.getEncoder().encodeToString(out);
    }

    /** Opens a ciphertext, or returns null for any malformed, unknown-version or unauthentic input. */
    private static byte[] open(List<byte[]> versions, String ciphertext, byte[] aad) {
        try {
            if (!ciphertext.startsWith("vault:v")) {
                return null;
            }
            int colon = ciphertext.indexOf(':', "vault:v".length());
            int version = Integer.parseInt(ciphertext.substring("vault:v".length(), colon));
            if (version < 1 || version > versions.size()) {
                return null;
            }
            byte[] blob = Base64.getDecoder().decode(ciphertext.substring(colon + 1));
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(versions.get(version - 1), "AES"),
                    new GCMParameterSpec(128, blob, 0, 12));
            c.updateAAD(aad);
            return c.doFinal(blob, 12, blob.length - 12);
        } catch (RuntimeException | GeneralSecurityException e) {
            return null;
        }
    }

    private void drip(HttpExchange ex) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(200, 4096);
        try (OutputStream os = ex.getResponseBody()) {
            for (int i = 0; i < 4095 && !closed; i++) {
                os.write(' ');
                os.flush();
                Thread.sleep(100);
            }
        } catch (InterruptedException | IOException e) {
            // the client gave up, which is the point
        }
    }

    private static boolean matches(Set<String> fragments, String path) {
        for (String f : fragments) {
            if (path.contains(f)) {
                return true;
            }
        }
        return false;
    }

    private static String nn(String s) {
        return s == null ? "" : s;
    }

    private static void send(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    @Override
    public void close() {
        closed = true;
        server.stop(0);
        executor.shutdownNow();
    }
}
