package io.configd.kms.azure;

import com.azure.core.credential.AccessToken;
import com.azure.core.credential.TokenCredential;
import com.azure.core.credential.TokenRequestContext;
import com.azure.core.exception.HttpResponseException;
import com.azure.core.http.HttpClient;
import com.azure.core.http.HttpHeaderName;
import com.azure.core.http.HttpHeaders;
import com.azure.core.http.HttpRequest;
import com.azure.core.http.HttpResponse;
import com.azure.core.http.policy.HttpLogDetailLevel;
import com.azure.core.http.policy.HttpLogOptions;
import com.azure.core.util.BinaryData;
import com.azure.core.util.ClientOptions;
import com.azure.core.util.Configuration;
import com.azure.core.util.Context;
import com.azure.json.JsonProviders;
import com.azure.json.JsonReader;
import com.azure.security.keyvault.keys.cryptography.CryptographyClient;
import com.azure.security.keyvault.keys.cryptography.CryptographyClientBuilder;
import com.azure.security.keyvault.keys.cryptography.CryptographyServiceVersion;
import com.azure.security.keyvault.keys.cryptography.models.KeyWrapAlgorithm;
import com.azure.security.keyvault.keys.cryptography.models.UnwrapResult;
import com.azure.security.keyvault.keys.cryptography.models.SignResult;
import com.azure.security.keyvault.keys.cryptography.models.SignatureAlgorithm;
import com.azure.security.keyvault.keys.cryptography.models.WrapResult;
import com.azure.security.keyvault.keys.models.KeyType;
import com.azure.security.keyvault.keys.models.KeyVaultKey;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.math.BigInteger;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.RSAPublicKeySpec;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import javax.net.ssl.SSLException;

/**
 * One provider operation against Key Vault under one end-to-end deadline, with every failure reduced to a
 * secret-free {@link AzureKeyVaultException}.
 *
 * <h2>One instance = one provider operation = one deadline</h2>
 * The HTTP client and the credential chain are built first, outside the deadline: local work that no remote party
 * can stall, but seconds of class initialisation in a cold JVM. The deadline then covers the token acquisition
 * (Entra ID or the managed-identity endpoint, triggered by Key Vault's 401 challenge), every Key Vault request and
 * every retry of either. The work runs on a virtual thread the caller abandons at the deadline, and the HTTP client
 * is then shut down, which aborts every exchange it has open and refuses any it is asked for later.
 *
 * <h2>Remote cryptography only, at an exact key version</h2>
 * Key caching is disabled, so the SDK never fetches the public key to wrap locally: every wrap and unwrap is a Key
 * Vault operation. A wrap runs at an explicit version (the configured one, or the current one read first), and the
 * {@code kid} Key Vault reports for each operation must be exactly the version the request named.
 *
 * <h2>Nothing the server, the identity library or the SDK says reaches a message</h2>
 * Messages carry the operation, the HTTP status, error codes only if Key Vault is known to use them, a request id
 * only if it is GUID-shaped, and a fixed explanation. azure-core quotes the response body in its exception
 * messages, and an echoing endpoint can fill that body with the request, so no SDK message or cause is kept.
 */
final class AzureKeyVaultClient implements AutoCloseable {

    /** Opens the credential source for one operation, on that operation's HTTP client. */
    @FunctionalInterface
    interface Credentials {
        TokenCredential open(HttpClient http);
    }

    record Wrapped(KeyVaultKeyId kid, byte[] wrappedKey) {

        @Override
        public String toString() {
            return "Wrapped[kid=" + kid + ", wrappedLen=" + wrappedKey.length + "]";
        }
    }

    static final KeyWrapAlgorithm ALGORITHM = KeyWrapAlgorithm.RSA_OAEP_256;
    /** Pinned: a GA version Lowkey Vault implements, so the emulator and Azure are spoken to identically. */
    static final CryptographyServiceVersion SERVICE_VERSION = CryptographyServiceVersion.V7_6;

    private static final Pattern GUID_SHAPE =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final HttpHeaderName REQUEST_ID = HttpHeaderName.fromString("x-ms-request-id");

    /** Codes Key Vault reports in {@code error.code} / {@code error.innererror.code}; anything else is withheld. */
    private static final Set<String> KNOWN_CODES = Set.of("Unauthorized", "Forbidden", "ForbiddenByRbac",
            "ForbiddenByPolicy", "ForbiddenByFirewall", "ForbiddenByConnection", "AccessDenied", "KeyNotFound",
            "NotFound", "VaultNotFound", "BadParameter", "BadRequest", "InvalidParameter", "Conflict", "Throttled",
            "TooManyRequests", "InternalServerError", "InternalError", "ServiceUnavailable");

    private static final AtomicBoolean WARMED = new AtomicBoolean();
    private static final Logger LOG = Logger.getLogger(AzureKeyVaultClient.class.getName());

    private final AzureKeyVaultConfig cfg;
    private final ProviderHttpClient http;
    private final TokenCredential credential;
    private final long deadlineNanos;
    private final AtomicBoolean closed = new AtomicBoolean();
    /** The Key Vault request in flight, so a failure names the step (and permission) that actually failed. */
    private volatile String stage;

    AzureKeyVaultClient(AzureKeyVaultConfig cfg, Credentials credentials) {
        this.cfg = cfg;
        AzureSdkLogging.silence();
        warmUp();
        // Again: the warm-up is where a fresh JVM first creates the SDK's loggers, with their configured levels.
        AzureSdkLogging.silence();
        ProviderHttpClient h = null;
        try {
            h = ProviderHttpClient.create(cfg);
            this.credential = new AzureCredentialChain.TenantPinned(new FailureMarking(credentials.open(h)));
        } catch (RuntimeException e) {
            if (h != null) {
                h.close();
            }
            if (e instanceof AzureKeyVaultException ake) {
                throw ake;
            }
            throw new AzureKeyVaultException("could not initialise the Azure SDK clients [" + classChain(e) + "]");
        }
        this.http = h;
        this.deadlineNanos = System.nanoTime() + cfg.timeout().toNanos();
    }

    /** Wraps {@code k} under the configured key at an exact version, returning that version's {@code kid}. */
    Wrapped wrap(byte[] k) {
        return call("wrapKey", () -> {
            KeyVaultKeyId target = cfg.keyId();
            if (!target.versioned()) {
                stage = "getKey";
                target = currentVersion();
            }
            if (!cfg.accepts(target)) {
                // Sealing under it would write a carrier this node then refuses; it is also the first sign of a version
                // nobody listed, such as one imported into the key.
                throw new AzureKeyVaultException("the current version of " + cfg.keyId() + " is " + target.version()
                        + ", which " + AzureKeyVaultConfig.PREFIX + AzureKeyVaultConfig.KEY_VERSIONS + " does not list:"
                        + " if the key was rotated, add the new version there (keeping every version a carrier names);"
                        + " if nobody rotated it, find out who added that version before listing it");
            }
            stage = "wrapKey";
            WrapResult r = crypto(target).wrapKey(ALGORITHM, k, Context.NONE);
            KeyVaultKeyId kid = reported("wrapKey", r.getKeyId());
            if (!kid.sameVersion(target)) {
                throw new AzureKeyVaultException("Key Vault wrapKey reports another key version than the one the"
                        + " request named (" + target + "): refusing to persist it");
            }
            byte[] wrapped = r.getEncryptedKey();
            if (wrapped == null || wrapped.length < SealedCarrier.MIN_WRAPPED_BYTES
                    || wrapped.length > SealedCarrier.MAX_WRAPPED_BYTES) {
                throw new AzureKeyVaultException("Key Vault wrapKey returned " + (wrapped == null ? "no"
                        : "a " + wrapped.length + "-byte") + " result; RSA-OAEP-256 under a 2048-4096-bit key returns "
                        + SealedCarrier.MIN_WRAPPED_BYTES + ".." + SealedCarrier.MAX_WRAPPED_BYTES + " bytes");
            }
            return new Wrapped(kid, wrapped);
        });
    }

    /** Unwraps at exactly {@code kid}; the returned array is the caller's to wipe. */
    byte[] unwrap(KeyVaultKeyId kid, byte[] wrappedKey) {
        return call("unwrapKey", () -> {
            stage = "unwrapKey";
            UnwrapResult r = crypto(kid).unwrapKey(ALGORITHM, wrappedKey, Context.NONE);
            byte[] k = r.getKey();
            if (k == null || k.length != SealedCarrier.KEY_BYTES) {
                int len = k == null ? -1 : k.length;
                if (k != null) {
                    Arrays.fill(k, (byte) 0);
                }
                throw new AzureKeyVaultException("Key Vault unwrapKey returned a " + (len < 0 ? "missing"
                        : len + "-byte") + " key; this provider wraps " + SealedCarrier.KEY_BYTES + "-byte keys");
            }
            KeyVaultKeyId reported;
            try {
                reported = reported("unwrapKey", r.getKeyId());
            } catch (AzureKeyVaultException e) {
                Arrays.fill(k, (byte) 0);
                throw e;
            }
            if (!reported.sameVersion(kid)) {
                Arrays.fill(k, (byte) 0);
                throw new AzureKeyVaultException("Key Vault unwrapKey reports another key version than the carrier"
                        + " names (" + kid + "): refusing the result");
            }
            return k;
        });
    }

    /**
     * A PS256 signature over {@code digest} by the private half of exactly {@code kid} (Key Vault sign; the
     * keys/sign permission). The signature is what makes a carrier unforgeable from the public key alone.
     */
    byte[] sign(KeyVaultKeyId kid, byte[] digest) {
        return call("sign", () -> {
            stage = "sign";
            SignResult r = crypto(kid).sign(SignatureAlgorithm.PS256, digest, Context.NONE);
            KeyVaultKeyId reported = reported("sign", r.getKeyId());
            if (!reported.sameVersion(kid)) {
                throw new AzureKeyVaultException("Key Vault sign reports another key version than the one the request"
                        + " named (" + kid + "): refusing to persist it");
            }
            byte[] sig = r.getSignature();
            if (sig == null || sig.length < SealedCarrier.MIN_RSA_BYTES || sig.length > SealedCarrier.MAX_RSA_BYTES) {
                throw new AzureKeyVaultException("Key Vault sign returned " + (sig == null ? "no" : "a " + sig.length
                        + "-byte") + " signature; PS256 under a 2048-4096-bit key returns "
                        + SealedCarrier.MIN_RSA_BYTES + ".." + SealedCarrier.MAX_RSA_BYTES + " bytes");
            }
            return sig;
        });
    }

    /**
     * The public half of exactly {@code kid}, as Key Vault reports it over the authenticated channel (keys/read). An
     * unseal verifies the carrier's signature with it before anything is unwrapped.
     */
    RSAPublicKey publicKey(KeyVaultKeyId kid) {
        return call("getKey", () -> {
            stage = "getKey";
            KeyVaultKey key = crypto(kid).getKey();
            KeyVaultKeyId reported = reported("getKey", key.getId());
            if (!reported.sameVersion(kid)) {
                throw new AzureKeyVaultException("Key Vault getKey reports another key version than the carrier names ("
                        + kid + ")");
            }
            KeyType kty = key.getKeyType();
            if (!KeyType.RSA.equals(kty) && !KeyType.RSA_HSM.equals(kty)) {
                throw new AzureKeyVaultException("the key " + kid + " is not an RSA key (RSA or RSA-HSM)");
            }
            // Key Vault refuses unwrapKey under a disabled version anyway; refusing here, before the carrier is
            // verified against it, fails closed whatever a later request would have done.
            if (key.getProperties() == null || !Boolean.TRUE.equals(key.getProperties().isEnabled())) {
                throw new AzureKeyVaultException("Key Vault reports " + kid + " as disabled (or reports no enabled"
                        + " state): a carrier sealed under a disabled version is not unsealed. Enable that version"
                        + " again to unseal it");
            }
            byte[] n = key.getKey() == null ? null : key.getKey().getN();
            byte[] e = key.getKey() == null ? null : key.getKey().getE();
            if (n == null || e == null || n.length < SealedCarrier.MIN_RSA_BYTES - 1) {
                throw new AzureKeyVaultException("Key Vault getKey returned no usable RSA public key for " + kid);
            }
            try {
                return (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(
                        new RSAPublicKeySpec(new BigInteger(1, n), new BigInteger(1, e)));
            } catch (java.security.GeneralSecurityException ex) {
                throw new AzureKeyVaultException("Key Vault getKey returned a malformed RSA public key for " + kid);
            }
        });
    }

    /** The configured key's current version, which must be an enabled RSA key. Needs the keys/read permission. */
    private KeyVaultKeyId currentVersion() {
        KeyVaultKey key = crypto(cfg.keyId()).getKey();
        KeyVaultKeyId current = reported("getKey", key.getId());
        if (!current.sameKey(cfg.keyId())) {
            throw new AzureKeyVaultException("Key Vault getKey reports another key than " + cfg.keyId());
        }
        KeyType kty = key.getKeyType();
        if (!KeyType.RSA.equals(kty) && !KeyType.RSA_HSM.equals(kty)) {
            throw new AzureKeyVaultException("the key " + cfg.keyId() + " is not an RSA key (RSA or RSA-HSM), so it"
                    + " cannot wrap with RSA-OAEP-256");
        }
        if (key.getProperties() != null && Boolean.FALSE.equals(key.getProperties().isEnabled())) {
            throw new AzureKeyVaultException("the current version of " + cfg.keyId() + " is disabled");
        }
        return current;
    }

    private KeyVaultKeyId reported(String api, String kid) {
        KeyVaultKeyId id;
        try {
            id = KeyVaultKeyId.parse(kid);
        } catch (IllegalArgumentException e) {
            throw new AzureKeyVaultException("Key Vault " + api + " reported a key id that is not a Key Vault key"
                    + " identifier");
        }
        if (!id.versioned()) {
            throw new AzureKeyVaultException("Key Vault " + api + " reported a key id with no version");
        }
        return id;
    }

    private CryptographyClient crypto(KeyVaultKeyId kid) {
        return builder(kid.toString(), credential, http, cfg.challengeResourceVerification()).buildClient();
    }

    static CryptographyClientBuilder builder(String kid, TokenCredential credential, HttpClient http,
                                                     boolean verifyChallenge) {
        CryptographyClientBuilder b = new CryptographyClientBuilder()
                .keyIdentifier(kid)
                .credential(credential)
                .httpClient(http)
                // Explicit, so AZURE_HTTP_LOG_DETAIL_LEVEL=body_and_headers can never log a wrap request.
                .httpLogOptions(new HttpLogOptions().setLogLevel(HttpLogDetailLevel.NONE))
                .retryOptions(AzureCredentialChain.retryOptions())
                .configuration(Configuration.NONE)
                .clientOptions(new ClientOptions().setApplicationId("configd"))
                .serviceVersion(SERVICE_VERSION)
                .disableKeyCaching();
        if (!verifyChallenge) {
            b.disableChallengeResourceVerification();
        }
        return b;
    }

    private <T> T call(String api, Supplier<T> op) {
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) {
            throw deadlineExceeded(api);
        }
        AzureSdkLogging.silence();
        FutureTask<T> task = new FutureTask<>(() -> {
            // On the thread that sends, for a logger the SDK created since the last call.
            AzureSdkLogging.silence();
            return op.get();
        });
        Thread.ofVirtual().name("configd-kms-azure-" + api).start(task);
        try {
            return task.get(remaining, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            task.cancel(true);
            close();
            throw deadlineExceeded(api);
        } catch (InterruptedException e) {
            task.cancel(true);
            close();
            Thread.currentThread().interrupt();
            throw new AzureKeyVaultException("interrupted while waiting for Key Vault " + api);
        } catch (ExecutionException e) {
            throw translate(stage == null ? api : stage, e.getCause());
        }
    }

    private AzureKeyVaultException deadlineExceeded(String api) {
        return new AzureKeyVaultException("Key Vault " + api + " did not complete within the "
                + cfg.timeout().toMillis() + " ms operation deadline (" + AzureKeyVaultConfig.PREFIX
                + AzureKeyVaultConfig.TIMEOUT_MS + "), token acquisition and retries included");
    }

    private AzureKeyVaultException translate(String api, Throwable t) {
        if (t instanceof AzureKeyVaultException e) {
            return e;
        }
        CredentialFailure cf = find(t, CredentialFailure.class);
        if (cf != null) {
            return new AzureKeyVaultException("could not acquire an Entra ID access token for Key Vault " + api
                    + " from the credential chain (workload identity: " + AmbientIdentity.FEDERATED_TOKEN_FILE + " + "
                    + AmbientIdentity.CLIENT_ID + " + " + AmbientIdentity.TENANT_ID + ", then managed identity) ["
                    + cf.chain + "] - check the identity's federated credential or managed identity assignment (the"
                    + " identity library's message is withheld: it can quote token-endpoint responses)");
        }
        HttpResponseException hre = find(t, HttpResponseException.class);
        if (hre != null && hre.getResponse() != null) {
            return serviceFailure(api, hre);
        }
        if (find(t, TimeoutException.class) != null) {
            return new AzureKeyVaultException("Key Vault " + api + " to " + cfg.keyId().vaultUrl()
                    + " failed: connect or read timed out [" + classChain(t) + "]");
        }
        return new AzureKeyVaultException("Key Vault " + api + " to " + cfg.keyId().vaultUrl() + " failed: "
                + transportFailure(t));
    }

    private AzureKeyVaultException serviceFailure(String api, HttpResponseException e) {
        HttpResponse resp = e.getResponse();
        int status = resp.getStatusCode();
        String requestId = resp.getHeaderValue(REQUEST_ID);
        String rid = requestId != null && GUID_SHAPE.matcher(requestId).matches() ? ", request id " + requestId : "";
        String codes = errorCodes(e);
        return new AzureKeyVaultException("Key Vault " + api + " at " + cfg.keyId().vaultUrl() + " returned HTTP "
                + status + (codes == null ? "" : " " + codes) + rid + ": Key Vault " + explain(api, status)
                + " (service message withheld: it may echo the request)");
    }

    private String explain(String api, int status) {
        String keyHint = AzureKeyVaultConfig.PREFIX + AzureKeyVaultConfig.KEY_ID + "=" + cfg.keyId();
        return switch (status) {
            case 401 -> "rejected the request's credentials (an access token that is missing, expired, or issued"
                    + " for another tenant or audience) - check the identity in the credential chain";
            case 403 -> "denied keys/" + (api.equals("getKey") ? "get" : api) + " to this identity: it needs keys"
                    + " read, wrap, unwrap and sign on the key (Key Vault Crypto User, or a custom role with exactly"
                    + " those data actions), or the vault's firewall or private-link rules refuse this node, or the"
                    + " key version is disabled";
            case 404 -> "has no such key or key version - check " + keyHint + "; a carrier's version must still exist";
            case 400 -> "rejected the request as invalid - the key must be an RSA key whose key_ops allow wrapKey,"
                    + " unwrapKey and sign; for an unseal, a tampered wrapped key is also refused this way";
            case 409 -> "reported a conflict";
            case 429 -> "is throttling this identity's requests";
            default -> status >= 500 ? "reported an internal error (an emulator also reports a failed unwrap this"
                    + " way)" : "answered with an unexpected error";
        };
    }

    /** {@code code[/innererror.code]} if Key Vault defines them, else a note that they were withheld. */
    private static String errorCodes(HttpResponseException e) {
        byte[] body = errorBody(e);
        if (body == null || body.length == 0) {
            return null;
        }
        String code = null;
        String inner = null;
        try (JsonReader reader = JsonProviders.createReader(body)) {
            Object root = reader.readUntyped();
            if (root instanceof Map<?, ?> m && m.get("error") instanceof Map<?, ?> err) {
                code = err.get("code") instanceof String s ? s : null;
                if (err.get("innererror") instanceof Map<?, ?> ie && ie.get("code") instanceof String s) {
                    inner = s;
                }
            }
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
        if (code == null) {
            return null;
        }
        if (!KNOWN_CODES.contains(code)) {
            return "with an unrecognised error code (withheld)";
        }
        return inner != null && KNOWN_CODES.contains(inner) ? code + "/" + inner : code;
    }

    private static byte[] errorBody(HttpResponseException e) {
        Object v = e.getValue();
        if (v instanceof BinaryData bd) {
            return bd.toBytes();
        }
        if (v instanceof byte[] b) {
            return b;
        }
        if (v instanceof String s) {
            return s.getBytes(StandardCharsets.UTF_8);
        }
        try {
            BinaryData bd = e.getResponse().getBodyAsBinaryData();
            return bd == null ? null : bd.toBytes();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static String transportFailure(Throwable t) {
        String kind;
        if (find(t, ConnectException.class) != null || find(t, NoRouteToHostException.class) != null) {
            kind = "connection refused or unreachable";
        } else if (find(t, UnknownHostException.class) != null) {
            kind = "host could not be resolved";
        } else if (find(t, SocketTimeoutException.class) != null || find(t, HttpTimeoutException.class) != null) {
            kind = "connect or read timed out";
        } else if (find(t, SSLException.class) != null) {
            kind = "TLS failure (check " + AzureKeyVaultConfig.PREFIX + AzureKeyVaultConfig.TLS_CA_FILE + ")";
        } else if (find(t, IOException.class) != null) {
            kind = "transport failure";
        } else {
            kind = "client-side failure";
        }
        return kind + " [" + classChain(t) + "]";
    }

    private static <X extends Throwable> X find(Throwable t, Class<X> type) {
        Throwable cur = t;
        for (int depth = 0; cur != null && depth < 12; depth++, cur = cur.getCause()) {
            if (type.isInstance(cur)) {
                return type.cast(cur);
            }
        }
        return null;
    }

    /** The cause chain as class names only; the messages are exactly what must not be logged. */
    static String classChain(Throwable t) {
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

    /** Aborts every exchange and refuses new ones, without blocking the caller. */
    @Override
    public void close() {
        if (closed.compareAndSet(false, true) && http != null) {
            http.close();
        }
    }

    /**
     * A token-acquisition failure, recorded as class names only. Thrown in place of the identity library's
     * exception so a credential failure is told apart from a Key Vault 401 without reading any message.
     */
    static final class CredentialFailure extends RuntimeException {

        final String chain;

        CredentialFailure(String chain) {
            super("access token acquisition failed [" + chain + "]", null, false, false);
            this.chain = chain;
        }
    }

    /**
     * Marks failures, and reuses the operation's first token: each Key Vault request builds its own pipeline, whose
     * token cache would otherwise start empty and cost another exchange inside the same deadline. A claims
     * challenge (continuous access evaluation) always gets a fresh token.
     */
    private static final class FailureMarking implements TokenCredential {

        private final TokenCredential delegate;
        private volatile AccessToken reusable;
        private volatile java.util.List<String> reusableScopes;

        FailureMarking(TokenCredential delegate) {
            this.delegate = delegate;
        }

        @Override
        public Mono<AccessToken> getToken(TokenRequestContext request) {
            return Mono.fromCallable(() -> getTokenSync(request));
        }

        @Override
        public AccessToken getTokenSync(TokenRequestContext request) {
            AccessToken cached = reusable;
            if (cached != null && request.getClaims() == null && request.getScopes().equals(reusableScopes)
                    && !cached.isExpired()) {
                return cached;
            }
            AccessToken token;
            try {
                token = delegate.getTokenSync(request);
            } catch (CredentialFailure e) {
                throw e;
            } catch (RuntimeException e) {
                throw new CredentialFailure(classChain(e));
            }
            if (token == null) {
                throw new CredentialFailure("no token");
            }
            reusableScopes = java.util.List.copyOf(request.getScopes());
            reusable = token;
            return token;
        }
    }

    /**
     * Once per JVM, drives a getKey, a wrap and an unwrap through an in-memory HTTP client that answers Key Vault's
     * challenge and then from canned bodies: no socket is opened. It loads and initialises the pipeline, the
     * challenge policy, JSON and reactor before any deadline starts, so a cold JVM's first real call is not seconds
     * of class initialisation charged against {@code timeout.ms}. Best effort.
     */
    private static void warmUp() {
        if (WARMED.getAndSet(true)) {
            return;
        }
        long t0 = System.nanoTime();
        String vault = "https://configd-warm-up.vault.azure.net";
        String kid = vault + "/keys/warm-up/00000000000000000000000000000000";
        TokenCredential token = new TokenCredential() {
            @Override
            public Mono<AccessToken> getToken(TokenRequestContext request) {
                return Mono.just(getTokenSync(request));
            }

            @Override
            public AccessToken getTokenSync(TokenRequestContext request) {
                return new AccessToken("warm-up", OffsetDateTime.now().plusHours(1));
            }
        };
        try {
            HttpClient canned = new CannedKeyVault(kid);
            builder(vault + "/keys/warm-up", token, canned, true).buildClient().getKey();
            CryptographyClient c = builder(kid, token, canned, true).buildClient();
            c.wrapKey(ALGORITHM, new byte[SealedCarrier.KEY_BYTES], Context.NONE);
            c.unwrapKey(ALGORITHM, new byte[SealedCarrier.MIN_WRAPPED_BYTES], Context.NONE);
            c.sign(SignatureAlgorithm.PS256, new byte[32], Context.NONE);
            Thread.ofVirtual().start(() -> { }).join();
        } catch (RuntimeException ignored) {
            // a colder first call is the only consequence
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        warmUpIdentity();
        LOG.log(Level.FINE, () -> "Azure Key Vault provider: SDK warm-up took "
                + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) + " ms");
    }

    /**
     * The same for azure-identity and msal4j, whose first token exchange spends many seconds initialising in a cold
     * JVM: one workload-identity exchange against the in-memory client. Its authority is a reserved
     * {@code .invalid} name with instance discovery off, so msal4j's JVM-wide instance-metadata cache gains an entry
     * only for that name, never for a real Entra host.
     */
    private static void warmUpIdentity() {
        java.nio.file.Path file = null;
        try {
            file = java.nio.file.Files.createTempFile("configd-kms-azure-warm-up", ".jwt");
            java.util.Base64.Encoder b = java.util.Base64.getUrlEncoder().withoutPadding();
            java.nio.file.Files.writeString(file, b.encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8))
                    + "." + b.encodeToString("{\"sub\":\"warm-up\"}".getBytes(StandardCharsets.UTF_8)) + ".x");
            TokenCredential wi = new com.azure.identity.WorkloadIdentityCredentialBuilder()
                    .configuration(Configuration.NONE)
                    .tenantId("00000000-0000-0000-0000-000000000000")
                    .clientId("00000000-0000-0000-0000-000000000000")
                    .tokenFilePath(file.toString())
                    .authorityHost("https://configd-warm-up.invalid/")
                    .disableInstanceDiscovery()
                    .httpClient(new CannedKeyVault(null))
                    .httpLogOptions(new HttpLogOptions().setLogLevel(HttpLogDetailLevel.NONE))
                    .build();
            wi.getTokenSync(new TokenRequestContext().addScopes("https://vault.azure.net/.default"));
        } catch (IOException | RuntimeException ignored) {
            // a colder first token exchange is the only consequence
        } finally {
            if (file != null) {
                try {
                    java.nio.file.Files.deleteIfExists(file);
                } catch (IOException ignored) {
                    // a temp file holding no secret
                }
            }
        }
    }

    /** Key Vault and the Entra token endpoint from memory: a token, a 401 challenge, then fixed JSON per call. */
    private record CannedKeyVault(String kid) implements HttpClient {

        @Override
        public Mono<HttpResponse> send(HttpRequest request) {
            String path = request.getUrl().getPath();
            if (path.endsWith("/oauth2/v2.0/token")) {
                return Mono.just(new Canned(request, 200, "{\"token_type\":\"Bearer\",\"expires_in\":3600,"
                        + "\"ext_expires_in\":3600,\"access_token\":\"warm-up\"}", null));
            }
            if (request.getHeaders().getValue(HttpHeaderName.AUTHORIZATION) == null) {
                return Mono.just(new Canned(request, 401, "", "Bearer resource=\"https://vault.azure.net\","
                        + " authorization=\"https://login.microsoftonline.com/00000000-0000-0000-0000-000000000000\""));
            }
            String body;
            if (path.endsWith("/wrapkey")) {
                body = "{\"kid\":\"" + kid + "\",\"value\":\"" + b64url(SealedCarrier.MIN_WRAPPED_BYTES) + "\"}";
            } else if (path.endsWith("/sign")) {
                body = "{\"kid\":\"" + kid + "\",\"value\":\"" + b64url(SealedCarrier.MIN_RSA_BYTES) + "\"}";
            } else if (path.endsWith("/unwrapkey")) {
                body = "{\"kid\":\"" + kid + "\",\"value\":\"" + b64url(SealedCarrier.KEY_BYTES) + "\"}";
            } else {
                body = "{\"key\":{\"kid\":\"" + kid + "\",\"kty\":\"RSA\",\"key_ops\":[\"wrapKey\",\"unwrapKey\"],"
                        + "\"n\":\"" + b64url(SealedCarrier.MIN_WRAPPED_BYTES) + "\",\"e\":\"AQAB\"},"
                        + "\"attributes\":{\"enabled\":true}}";
            }
            return Mono.just(new Canned(request, 200, body, null));
        }

        private static String b64url(int bytes) {
            return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[bytes]);
        }
    }

    private static final class Canned extends HttpResponse {

        private final int status;
        private final byte[] body;
        private final HttpHeaders headers = new HttpHeaders();

        Canned(HttpRequest request, int status, String body, String challenge) {
            super(request);
            this.status = status;
            this.body = body.getBytes(StandardCharsets.UTF_8);
            headers.set(HttpHeaderName.CONTENT_TYPE, "application/json; charset=utf-8");
            headers.set(HttpHeaderName.CONTENT_LENGTH, Integer.toString(this.body.length));
            if (challenge != null) {
                headers.set(HttpHeaderName.WWW_AUTHENTICATE, challenge);
            }
        }

        @Override
        public int getStatusCode() {
            return status;
        }

        @Override
        public String getHeaderValue(String name) {
            return headers.getValue(HttpHeaderName.fromString(name));
        }

        @Override
        public HttpHeaders getHeaders() {
            return headers;
        }

        @Override
        public Flux<ByteBuffer> getBody() {
            return Flux.just(ByteBuffer.wrap(body));
        }

        @Override
        public Mono<byte[]> getBodyAsByteArray() {
            return Mono.just(body);
        }

        @Override
        public Mono<String> getBodyAsString() {
            return Mono.just(new String(body, StandardCharsets.UTF_8));
        }

        @Override
        public Mono<String> getBodyAsString(Charset charset) {
            return Mono.just(new String(body, charset));
        }
    }
}
