package io.configd.kms.vault;

import java.io.InputStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.UnaryOperator;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.TrustManagerFactory;

/**
 * JDK HttpClient-based Vault Transit client for seal/unseal/rotate. Crypto happens in Vault only;
 * client shuttles base64 blobs. Node AAD (associated_data) binding: relocated/copied blob fails unseal.
 *
 * <h2>One instance = one provider operation = one deadline</h2>
 * The provider builds a fresh client per operation, and the client fixes its deadline at construction, so
 * every request of that operation (AppRole login plus the transit call) shares ONE end-to-end budget of
 * {@code timeout.ms}. {@code HttpRequest.timeout} alone does not provide this: it stops applying once
 * response headers arrive, so a server that drips the body could hold boot hostage indefinitely. Each
 * request therefore runs async and is abandoned (cancelled, and the client shut down) when the budget
 * runs out.
 *
 * <h2>Nothing the server or the transport says reaches a message</h2>
 * Exception messages carry the request path, the HTTP status and a fixed explanation - never a response
 * body, never a JDK transport message (those can quote server-sent bytes, e.g. an invalid status line), and
 * never a chained transport exception. An echoing proxy can put the request's {@code secret_id}, token or
 * plaintext in any of those, and the message is logged with a stack trace at boot.
 */
final class VaultTransitClient implements AutoCloseable {

    static final String LOGIN_PATH = "/v1/auth/approle/login";
    static final int MAX_RESPONSE_BYTES = 64 * 1024;
    static final String CIPHERTEXT_PREFIX = "vault:v";
    private static final int MAX_CIPHERTEXT_CHARS = 16 * 1024;
    private static final int MAX_TOKEN_CHARS = 4096;
    /** The custody-secret sizes {@code bits} can produce; anything else from decrypt is not our secret. */
    private static final Set<Integer> SECRET_LENGTHS = Set.of(16, 32, 64);

    private final VaultConfig cfg;
    private final HttpClient http;
    private final long deadlineNanos;

    VaultTransitClient(VaultConfig cfg) {
        this.cfg = cfg;
        this.deadlineNanos = System.nanoTime() + cfg.timeout().toNanos();
        HttpClient.Builder b = HttpClient.newBuilder().connectTimeout(cfg.timeout());
        if (cfg.caFile() != null) {
            b.sslContext(buildSslContext(cfg.caFile()));
        }
        this.http = b.build();
    }

    String login() {
        VaultConfig.Auth auth = cfg.auth();
        return switch (auth.method()) {
            case TOKEN -> auth.token();
            case APPROLE -> {
                String body = Json.object("role_id", auth.roleId(), "secret_id", auth.secretId());
                Object resp = post(LOGIN_PATH, null, body);
                String token = Json.string(resp, "auth.client_token");
                // The token is replayed in a header: a hostile value with CR/LF would otherwise surface as an
                // IllegalArgumentException from the request builder instead of a fail-closed VaultException.
                if (token == null || token.length() > MAX_TOKEN_CHARS || !isVisibleAscii(token)) {
                    throw new VaultException("AppRole login returned no usable auth.client_token");
                }
                yield token;
            }
        };
    }

    String encrypt(String token, byte[] plaintext) {
        String body = Json.object(
                "plaintext", b64(plaintext),
                "associated_data", b64(cfg.aadContext().getBytes(StandardCharsets.UTF_8)));
        Object resp = post(transitPath("encrypt"), token, body);
        return requireCiphertext(Json.string(resp, "data.ciphertext"), "transit/encrypt");
    }

    /** Unseals a {@code vault:vN:} ciphertext back to plaintext, requiring the same node AAD. */
    byte[] decrypt(String token, String ciphertext) {
        String body = Json.object(
                "ciphertext", ciphertext,
                "associated_data", b64(cfg.aadContext().getBytes(StandardCharsets.UTF_8)));
        Object resp = post(transitPath("decrypt"), token, body);
        String plaintextB64 = Json.string(resp, "data.plaintext");
        if (plaintextB64 == null) {
            throw new VaultException("transit/decrypt returned no data.plaintext");
        }
        byte[] secret;
        try {
            secret = Base64.getDecoder().decode(plaintextB64);
        } catch (IllegalArgumentException e) {
            throw new VaultException("transit/decrypt returned a data.plaintext that is not valid base64");
        }
        if (!SECRET_LENGTHS.contains(secret.length)) {
            // An empty or odd-sized "secret" would still HKDF into keyring keys: refuse rather than derive
            // the node's at-rest keys from whatever a misbehaving server returned.
            int len = secret.length;
            Arrays.fill(secret, (byte) 0);
            throw new VaultException("transit/decrypt returned a " + len
                    + "-byte plaintext; a sealed custody secret is 16, 32 or 64 bytes");
        }
        return secret;
    }

    /** Rewraps a stored ciphertext under the latest key version (after a rotate); AAD unchanged. */
    String rewrap(String token, String ciphertext) {
        String body = Json.object(
                "ciphertext", ciphertext,
                "associated_data", b64(cfg.aadContext().getBytes(StandardCharsets.UTF_8)));
        Object resp = post(transitPath("rewrap"), token, body);
        return requireCiphertext(Json.string(resp, "data.ciphertext"), "transit/rewrap");
    }

    /** Rotates the Transit key: a new version is added; old ciphertext still decrypts (self-describing prefix). */
    void rotateKey(String token) {
        post("/v1/" + cfg.transitMount() + "/keys/" + cfg.keyName() + "/rotate", token, "{}");
    }

    /** Pre-flight reachability: any HTTP response = reachable; a connect/timeout failure = unavailable. */
    void health() {
        exchange("/v1/sys/health", null, HttpRequest.Builder::GET);
    }

    /**
     * Rejects a persisted carrier that cannot be a Transit ciphertext, before any I/O: it is sent to Vault
     * inside a JSON string, and the server should never be the first line of defence for local file bytes.
     */
    static void requireCarrierShape(String ciphertext) {
        if (!isTransitCiphertext(ciphertext)) {
            throw new VaultException("the sealed carrier is not a Vault Transit ciphertext ('vault:vN:...')");
        }
    }

    private static String requireCiphertext(String ciphertext, String op) {
        if (ciphertext == null) {
            throw new VaultException(op + " returned no data.ciphertext");
        }
        if (!isTransitCiphertext(ciphertext)) {
            throw new VaultException(op + " returned a data.ciphertext that is not a 'vault:vN:...' ciphertext");
        }
        return ciphertext;
    }

    private static boolean isTransitCiphertext(String s) {
        return s.length() > CIPHERTEXT_PREFIX.length() && s.length() <= MAX_CIPHERTEXT_CHARS
                && s.startsWith(CIPHERTEXT_PREFIX) && isVisibleAscii(s);
    }

    private static boolean isVisibleAscii(String s) {
        if (s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x21 || c > 0x7E) {
                return false;
            }
        }
        return true;
    }

    private Object post(String path, String token, String body) {
        HttpResponse<byte[]> resp = exchange(path, token, b -> b
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .header("Content-Type", "application/json"));
        int status = resp.statusCode();
        if (status / 100 != 2) {
            throw new VaultException(rejection(path, status));
        }
        byte[] raw = resp.body();
        String responseBody = raw == null ? "" : new String(raw, StandardCharsets.UTF_8);
        if (responseBody.isBlank()) {
            // Vault write ops (e.g. transit/keys/.../rotate) answer 204 No Content with an empty body; the
            // caller reads no field from these, so an empty object is the correct parse.
            return Map.of();
        }
        try {
            return Json.parse(responseBody);
        } catch (RuntimeException e) {
            throw new VaultException("Vault " + path + " returned HTTP " + status + " with a body that is not valid JSON");
        }
    }

    private HttpResponse<byte[]> exchange(String path, String token, UnaryOperator<HttpRequest.Builder> method) {
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) {
            throw deadlineExceeded(path);
        }
        HttpRequest req;
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder()
                    .uri(URI.create(cfg.address() + path))
                    .timeout(Duration.ofNanos(remaining));
            if (token != null) {
                b.header("X-Vault-Token", token);
            }
            if (cfg.namespace() != null) {
                b.header("X-Vault-Namespace", cfg.namespace());
            }
            req = method.apply(b).build();
        } catch (IllegalArgumentException e) {
            // Neither chained nor quoted: the value the builder rejected may be the token itself.
            throw new VaultException("could not build the Vault request to " + path);
        }
        CompletableFuture<HttpResponse<byte[]>> call;
        try {
            call = http.sendAsync(req,
                    HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), MAX_RESPONSE_BYTES));
        } catch (RuntimeException e) {
            throw new VaultException("Vault request to " + path + " could not be started [" + classChain(e) + "]");
        }
        try {
            return call.get(remaining, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            abort(call);
            throw deadlineExceeded(path);
        } catch (InterruptedException e) {
            abort(call);
            Thread.currentThread().interrupt();
            throw new VaultException("interrupted while waiting for Vault " + path);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof HttpTimeoutException && !(cause instanceof HttpConnectTimeoutException)) {
                throw deadlineExceeded(path);
            }
            throw new VaultException("Vault request to " + path + " failed: " + transportFailure(cause));
        }
    }

    private void abort(CompletableFuture<?> call) {
        call.cancel(true);
        // Cancelling the future alone may leave the exchange reading; shutting the one-shot client down
        // closes its connections, so an abandoned drip cannot keep a socket and selector thread alive.
        http.shutdownNow();
    }

    private VaultException deadlineExceeded(String path) {
        return new VaultException("Vault " + path + " did not complete within the " + cfg.timeout().toMillis()
                + " ms operation deadline (" + VaultConfig.PREFIX + VaultConfig.TIMEOUT_MS + ")");
    }

    private static String transportFailure(Throwable t) {
        String kind;
        if (t instanceof HttpConnectTimeoutException) {
            kind = "connect timed out";
        } else if (t instanceof ConnectException) {
            kind = "connection refused or unreachable";
        } else if (t instanceof UnknownHostException) {
            kind = "host could not be resolved";
        } else if (t instanceof SSLException) {
            kind = "TLS failure (check " + VaultConfig.PREFIX + VaultConfig.TLS_CA_FILE + ")";
        } else {
            kind = "transport failure";
        }
        return kind + " [" + classChain(t) + "]";
    }

    /** The cause chain as class names only; the messages are exactly what must not be logged. */
    private static String classChain(Throwable t) {
        StringBuilder sb = new StringBuilder();
        Throwable cur = t;
        for (int depth = 0; cur != null && depth < 5; depth++, cur = cur.getCause()) {
            if (depth > 0) {
                sb.append(" <- ");
            }
            sb.append(cur.getClass().getName());
        }
        return sb.toString();
    }

    /** Status-derived explanation; the body is withheld because it may echo the request. */
    private static String rejection(String path, int status) {
        String meaning;
        if (path.equals(LOGIN_PATH) && status >= 400 && status < 500) {
            meaning = "rejected the AppRole credentials - check " + VaultConfig.PREFIX + VaultConfig.APPROLE_ROLE_ID
                    + " and the secret id";
        } else if (status == 401 || status == 403) {
            meaning = "denied the request - the token is invalid or expired, or its policy lacks this capability;"
                    + " check the configured credentials";
        } else if (status == 400 && (path.contains("/decrypt/") || path.contains("/rewrap/"))) {
            meaning = "could not unseal the carrier - wrong transit key, wrong " + VaultConfig.PREFIX
                    + VaultConfig.AAD_CONTEXT + ", or a tampered or malformed ciphertext";
        } else if (status == 400) {
            meaning = "rejected the request as malformed";
        } else if (status == 404) {
            meaning = "has no such path - check the address, " + VaultConfig.PREFIX + VaultConfig.TRANSIT_MOUNT
                    + " and " + VaultConfig.PREFIX + VaultConfig.TRANSIT_KEY_NAME;
        } else if (status == 429) {
            meaning = "is rate-limiting, or answered from a standby node";
        } else if (status == 503) {
            meaning = "is sealed or in maintenance";
        } else if (status >= 500) {
            meaning = "reported an internal error";
        } else {
            meaning = "answered with an unexpected status";
        }
        return "Vault " + path + " returned HTTP " + status + ": Vault " + meaning
                + " (response body withheld: it may echo request secrets)";
    }

    private String transitPath(String op) {
        return "/v1/" + cfg.transitMount() + "/" + op + "/" + cfg.keyName();
    }

    private static String b64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static SSLContext buildSslContext(Path caFile) {
        try (InputStream in = Files.newInputStream(caFile)) {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
            trust.load(null, null);
            int i = 0;
            for (var cert : cf.generateCertificates(in)) {
                trust.setCertificateEntry("vault-ca-" + i++, (X509Certificate) cert);
            }
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(trust);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, tmf.getTrustManagers(), null);
            return ctx;
        } catch (Exception e) {
            throw new VaultException("failed to build TLS context from CA file " + caFile + ": " + e.getMessage(), e);
        }
    }

    @Override
    public void close() {
        // shutdownNow, not close(): HttpClient.close() waits for in-flight exchanges, and the whole point of
        // the deadline is that an abandoned exchange must not be waited for.
        http.shutdownNow();
    }
}
