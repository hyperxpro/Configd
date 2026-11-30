package io.configd.kms.aws;

import io.configd.common.kms.JdkHttpClientSwitches;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.awscore.AwsRequestOverrideConfiguration;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.exception.ApiCallAttemptTimeoutException;
import software.amazon.awssdk.core.exception.ApiCallTimeoutException;
import software.amazon.awssdk.core.retry.RetryMode;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.http.ExecutableHttpRequest;
import software.amazon.awssdk.http.HttpExecuteRequest;
import software.amazon.awssdk.http.HttpExecuteResponse;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.SdkHttpResponse;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.KmsClientBuilder;
import software.amazon.awssdk.services.kms.model.DecryptResponse;
import software.amazon.awssdk.services.kms.model.EncryptResponse;
import software.amazon.awssdk.services.kms.model.EncryptionAlgorithmSpec;
import software.amazon.awssdk.utils.SdkAutoCloseable;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.NoRouteToHostException;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

/**
 * One AWS KMS {@code Encrypt} or {@code Decrypt} under one end-to-end deadline, with every failure reduced to a
 * secret-free {@link AwsKmsException}.
 *
 * <h2>One instance = one provider operation = one deadline</h2>
 * The SDK clients are built first, outside the deadline: that is local CPU work (several seconds of class
 * initialisation in a cold JVM on a starved node, measured) that no remote party can stall. The deadline then
 * starts, and covers credential resolution (an STS web-identity exchange or an instance-metadata fetch can stall
 * too) plus the API call with all of its retries. The SDK's {@code apiCallTimeout} and
 * {@code apiCallAttemptTimeout} are set per request from the budget that remains, but they are not relied on
 * alone: with the URLConnection client the SDK finishes an attempt that is reading a dripping body before it
 * reports the timeout, which overran a 1.5 s budget by several seconds in measurement. The call therefore runs on
 * a virtual thread the caller abandons at the deadline, and every HTTP exchange the operation opened is aborted so
 * an abandoned drip cannot keep its socket.
 *
 * <h2>No ambient proxy</h2>
 * Connections are opened with {@link Proxy#NO_PROXY} unless {@code proxy.url} names a proxy. The SDK's own
 * URLConnection factory would otherwise honour {@code https.proxyHost}, {@code java.net.useSystemProxies} and
 * {@code HTTPS_PROXY}, routing the custody secret through whatever the JVM or the environment points at.
 *
 * <h2>Nothing the server, the transport or the SDK says reaches a message</h2>
 * Messages carry the API name, the HTTP status, an error code only if it is one KMS defines, a request id only
 * if it is UUID-shaped, and a fixed explanation. Service messages, SDK messages and transport messages are
 * withheld and never chained: an echoing endpoint can put the plaintext, the ciphertext or the signed request
 * in any of them, and the boot path logs the failure with its stack trace.
 */
final class AwsKmsClient implements AutoCloseable {

    /** KMS's documented maximum CiphertextBlob size. */
    static final int MAX_CIPHERTEXT_BYTES = 6144;

    private static final Pattern UUID_SHAPE =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private static final Set<String> CREDENTIAL_CODES = Set.of("UnrecognizedClientException",
            "InvalidClientTokenId", "InvalidSignatureException", "SignatureDoesNotMatch", "IncompleteSignature",
            "IncompleteSignatureException", "MissingAuthenticationToken", "MissingAuthenticationTokenException",
            "ExpiredTokenException", "ExpiredToken", "RequestExpired", "InvalidAccessKeyId", "AuthFailure");
    private static final Set<String> TRANSIENT_CODES = Set.of("KMSInternalException", "DependencyTimeoutException",
            "KeyUnavailableException", "InternalFailure", "InternalError", "ServiceUnavailable",
            "ServiceUnavailableException");
    private static final Set<String> THROTTLING_CODES = Set.of("ThrottlingException", "Throttling",
            "LimitExceededException", "TooManyRequestsException", "RequestLimitExceeded");
    private static final Set<String> OTHER_KNOWN_CODES = Set.of("AccessDeniedException", "AccessDenied",
            "IncorrectKeyException", "InvalidCiphertextException", "NotFoundException", "DisabledException",
            "KMSInvalidStateException", "InvalidKeyUsageException", "ValidationException", "InvalidArnException",
            "InvalidGrantTokenException", "DryRunOperationException", "UnsupportedOperationException");

    /** Opens the credential source for one operation, on that operation's HTTP client. */
    @FunctionalInterface
    interface Credentials {
        AwsCredentialsProvider open(SdkHttpClient http);
    }

    /** Client-level placeholder: every request carries the credentials resolved under the deadline instead. */
    private static final AwsCredentialsProvider PER_REQUEST_ONLY = () -> {
        throw new IllegalStateException("AWS KMS credentials are supplied per request");
    };

    private static final AtomicBoolean WARMED = new AtomicBoolean();
    private static final Logger LOG = Logger.getLogger(AwsKmsClient.class.getName());

    private final AwsKmsConfig cfg;
    private final AbortableHttpClient http;
    private final AwsCredentialsProvider credentials;
    private final KmsClient kms;
    private final long deadlineNanos;
    private final AtomicBoolean closed = new AtomicBoolean();

    AwsKmsClient(AwsKmsConfig cfg, Credentials credentials) {
        this.cfg = cfg;
        // Before anything is signed or sent, warm-up included: the signer and HttpURLConnection log credentials. Again
        // after it: the warm-up is where a fresh JVM first creates the SDK's loggers, and java.util.logging gives a
        // logger created then the level its configuration names.
        AwsSdkLogging.silence();
        warmUp();
        AwsSdkLogging.silence();
        try {
            SSLSocketFactory tls = socketFactory(cfg);
            this.http = new AbortableHttpClient(UrlConnectionHttpClient.create(uri -> openConnection(cfg, tls, uri)));
            this.credentials = credentials.open(http);
            KmsClientBuilder b = KmsClient.builder()
                    .region(Region.of(cfg.region()))
                    .credentialsProvider(PER_REQUEST_ONLY)
                    .httpClient(http)
                    .overrideConfiguration(o -> o
                            .apiCallTimeout(cfg.timeout())
                            .apiCallAttemptTimeout(cfg.attemptTimeout())
                            // Pinned, so AWS_RETRY_MODE or a profile cannot switch on client-side rate limiting.
                            .retryStrategy(RetryMode.STANDARD));
            // Always explicit: an endpoint the SDK would otherwise pick up from the environment, a system
            // property or a profile is validated like the configured one and then pinned here.
            AmbientEndpoint.Effective endpoint =
                    AmbientEndpoint.effective(AmbientEndpoint.Service.KMS, cfg, AmbientEndpoint.process());
            if (endpoint.uri() != null) {
                b.endpointOverride(endpoint.uri());
            }
            LOG.log(Level.INFO, "AWS KMS provider: KMS endpoint "
                    + (endpoint.uri() == null ? "is " + endpoint.origin()
                    : AwsKmsConfig.origin(endpoint.uri()) + " (from " + endpoint.origin() + ")"));
            this.kms = b.build();
        } catch (AwsKmsException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new AwsKmsException("could not initialise the AWS SDK KMS client [" + classChain(e) + "]");
        }
        this.deadlineNanos = System.nanoTime() + cfg.timeout().toNanos();
    }

    /**
     * Once per JVM, drives a signed Encrypt and Decrypt through an in-memory HTTP client that answers from a
     * canned body: no socket is opened. It loads and initialises the marshalling, signing, retry and
     * unmarshalling paths before any deadline starts, so a cold JVM's first real call is not seconds of class
     * initialisation charged against {@code timeout.ms}. Best effort: any failure only means a colder first call.
     */
    private static void warmUp() {
        if (WARMED.getAndSet(true)) {
            return;
        }
        String arn = "arn:aws:kms:us-east-1:000000000000:key/00000000-0000-0000-0000-000000000000";
        String body = "{\"KeyId\":\"" + arn + "\",\"CiphertextBlob\":\"AAAA\",\"Plaintext\":\"AAAA\"}";
        try (KmsClient c = KmsClient.builder()
                .region(Region.US_EAST_1)
                .endpointOverride(URI.create("http://localhost"))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("warm", "up")))
                .httpClient(new CannedHttpClient(body.getBytes(StandardCharsets.UTF_8)))
                .build()) {
            c.encrypt(b -> b.keyId(arn).plaintext(SdkBytes.fromByteArray(new byte[AwsKmsProvider.SECRET_BYTES]))
                    .encryptionContext(Map.of(AwsKmsProvider.CONTEXT_KEY, "warm-up"))
                    .encryptionAlgorithm(EncryptionAlgorithmSpec.SYMMETRIC_DEFAULT));
            c.decrypt(b -> b.keyId(arn).ciphertextBlob(SdkBytes.fromByteArray(new byte[4]))
                    .encryptionContext(Map.of(AwsKmsProvider.CONTEXT_KEY, "warm-up"))
                    .encryptionAlgorithm(EncryptionAlgorithmSpec.SYMMETRIC_DEFAULT));
        } catch (RuntimeException ignored) {
            // a colder first call is the only consequence
        }
        try {
            // The real call's other first-use costs: the virtual-thread scheduler, and the HttpURLConnection
            // stack (openConnection only creates the object; nothing connects until connect()).
            Thread.ofVirtual().start(() -> { }).join();
            ((HttpURLConnection) URI.create("http://localhost/").toURL().openConnection(Proxy.NO_PROXY)).disconnect();
        } catch (IOException | RuntimeException ignored) {
            // as above
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Answers every request with 200 and a fixed body, from memory. */
    private record CannedHttpClient(byte[] body) implements SdkHttpClient {

        @Override
        public ExecutableHttpRequest prepareRequest(HttpExecuteRequest request) {
            return new ExecutableHttpRequest() {
                @Override
                public HttpExecuteResponse call() {
                    return HttpExecuteResponse.builder()
                            .response(SdkHttpResponse.builder().statusCode(200)
                                    .putHeader("Content-Type", "application/x-amz-json-1.1").build())
                            .responseBody(AbortableInputStream.create(new ByteArrayInputStream(body)))
                            .build();
                }

                @Override
                public void abort() {
                }
            };
        }

        @Override
        public String clientName() {
            return "configd-warm-up";
        }

        @Override
        public void close() {
        }
    }

    /** Consulted only after the standard hostname check has failed; it never overrides that failure. */
    static final HostnameVerifier REJECT_MISMATCHED_HOSTS = (host, session) -> false;

    /**
     * Trust is exactly {@code tls.ca.file}, or the JDK's default anchors in a context built fresh: never
     * {@code SSLContext.getDefault()}, which any code in the JVM can replace with a trust-all context.
     */
    static SSLSocketFactory socketFactory(AwsKmsConfig cfg) {
        try {
            if (cfg.caCertificates().isEmpty()) {
                return JdkHttpClientSwitches.jdkDefaultTrust().getSocketFactory();
            }
            KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
            trust.load(null, null);
            int i = 0;
            for (java.security.cert.X509Certificate cert : cfg.caCertificates()) {
                trust.setCertificateEntry("configd-aws-ca-" + i++, cert);
            }
            TrustManagerFactory tmf = TrustManagerFactory.getInstance("PKIX");
            tmf.init(trust);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, tmf.getTrustManagers(), null);
            return ctx.getSocketFactory();
        } catch (GeneralSecurityException | IOException e) {
            throw new AwsKmsException("could not build the TLS context" + (cfg.caFile() == null ? ""
                    : " from " + AwsKmsConfig.PREFIX + AwsKmsConfig.TLS_CA_FILE) + " [" + e.getClass().getName() + "]");
        }
    }

    private static HttpURLConnection openConnection(AwsKmsConfig cfg, SSLSocketFactory tls, URI uri) {
        Proxy proxy = cfg.proxy() == null ? Proxy.NO_PROXY : new Proxy(Proxy.Type.HTTP,
                InetSocketAddress.createUnresolved(cfg.proxy().getHost(), cfg.proxy().getPort()));
        try {
            HttpURLConnection c = (HttpURLConnection) uri.toURL().openConnection(proxy);
            if (c instanceof HttpsURLConnection https) {
                // A connection starts from the JVM-wide defaults, which any library can replace with
                // setDefaultHostnameVerifier / setDefaultSSLSocketFactory. HttpsURLConnection consults a non-default
                // verifier when the certificate does not match the host, so a permissive one would let a
                // certificate for any name stand in for KMS. Pinning a verifier that accepts nothing leaves only the
                // standard RFC 2818 check; the socket factory is the provider's own (socketFactory).
                https.setHostnameVerifier(REJECT_MISMATCHED_HOSTS);
                https.setSSLSocketFactory(tls);
            }
            int attemptMs = (int) Math.min(Integer.MAX_VALUE, cfg.attemptTimeout().toMillis());
            c.setConnectTimeout(attemptMs);
            c.setReadTimeout(attemptMs);
            return c;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The sealed form KMS returned: the ARN of the key that actually encrypted, and the opaque blob. */
    record Sealed(String keyArn, byte[] ciphertext) {

        @Override
        public String toString() {
            return "Sealed[keyArn=" + keyArn + ", ciphertextLen=" + ciphertext.length + "]";
        }
    }

    /** Seals {@code plaintext} under the configured key, bound to the configured EncryptionContext. */
    Sealed encrypt(byte[] plaintext) {
        EncryptResponse resp = call("Encrypt", o -> kms.encrypt(b -> b
                .overrideConfiguration(o)
                .keyId(cfg.keyId())
                // Unsafe = no SDK-side copy: the caller wipes this array once the call returns.
                .plaintext(SdkBytes.fromByteArrayUnsafe(plaintext))
                .encryptionContext(encryptionContext())
                .encryptionAlgorithm(EncryptionAlgorithmSpec.SYMMETRIC_DEFAULT)));
        String arn = resp.keyId();
        if (!AwsKmsConfig.isKeyArn(arn) || !cfg.namesKey(arn)) {
            // The ARN is persisted as the carrier's key reference; a malformed or unexpected one must never be.
            throw new AwsKmsException("AWS KMS Encrypt returned a KeyId that is not an ARN of the configured key "
                    + cfg.keyId() + " in " + cfg.region());
        }
        byte[] blob = resp.ciphertextBlob() == null ? null : resp.ciphertextBlob().asByteArray();
        if (blob == null || blob.length == 0 || blob.length > MAX_CIPHERTEXT_BYTES) {
            throw new AwsKmsException("AWS KMS Encrypt returned no usable CiphertextBlob ("
                    + (blob == null ? "none" : blob.length + " bytes") + ")");
        }
        return new Sealed(arn, blob);
    }

    /**
     * Unseals {@code ciphertext}, naming the CONFIGURED key on the request so KMS refuses a carrier sealed under
     * any other key ({@code IncorrectKeyException}) instead of decrypting it with whatever key the blob names.
     *
     * @param carrierArn the key ARN persisted with the carrier; the key KMS reports must be the same key
     * @param expectedLength the only plaintext length a sealed custody secret can have
     */
    byte[] decrypt(byte[] ciphertext, String carrierArn, int expectedLength) {
        DecryptResponse resp = call("Decrypt", o -> kms.decrypt(b -> b
                .overrideConfiguration(o)
                .keyId(cfg.keyId())
                .ciphertextBlob(SdkBytes.fromByteArray(ciphertext))
                .encryptionContext(encryptionContext())
                .encryptionAlgorithm(EncryptionAlgorithmSpec.SYMMETRIC_DEFAULT)));
        byte[] secret = resp.plaintext() == null ? null : resp.plaintext().asByteArrayUnsafe();
        if (secret == null || secret.length != expectedLength) {
            // An empty or odd-sized "secret" would still HKDF into keyring keys: refuse rather than derive the
            // node's at-rest keys from whatever a misbehaving endpoint returned.
            int len = secret == null ? -1 : secret.length;
            if (secret != null) {
                Arrays.fill(secret, (byte) 0);
            }
            throw new AwsKmsException("AWS KMS Decrypt returned a " + (len < 0 ? "missing" : len + "-byte")
                    + " Plaintext; a sealed custody secret is " + expectedLength + " bytes");
        }
        String arn = resp.keyId();
        if (arn == null || !AwsKmsConfig.sameKey(carrierArn, arn)) {
            Arrays.fill(secret, (byte) 0);
            throw new AwsKmsException("AWS KMS Decrypt reports a different key than the carrier names ("
                    + carrierArn + "): refusing the plaintext");
        }
        return secret;
    }

    private Map<String, String> encryptionContext() {
        // One fixed key: emulators that serialize the context as concatenated key+value pairs cannot then
        // confuse two different contexts, and the condition key an IAM policy pins stays stable.
        return Map.of(AwsKmsProvider.CONTEXT_KEY, cfg.aadContext());
    }

    private <T> T call(String api, Function<AwsRequestOverrideConfiguration, T> op) {
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) {
            throw deadlineExceeded(api);
        }
        FutureTask<T> task = new FutureTask<>(() -> {
            // On the thread that signs and sends, per operation: a logger the SDK created since the last call (the
            // credential chain's, a first-use code path's) came up with its configured level.
            AwsSdkLogging.silence();
            AwsCredentials creds = resolveCredentials();
            // Again before signing: resolving credentials can load classes, and with them create loggers.
            AwsSdkLogging.silence();
            long left = deadlineNanos - System.nanoTime();
            if (left <= 0) {
                throw deadlineExceeded(api);
            }
            Duration budget = Duration.ofNanos(left);
            Duration attempt = cfg.attemptTimeout().compareTo(budget) < 0 ? cfg.attemptTimeout() : budget;
            return op.apply(AwsRequestOverrideConfiguration.builder()
                    .credentialsProvider(StaticCredentialsProvider.create(creds))
                    .apiCallTimeout(budget)
                    .apiCallAttemptTimeout(attempt)
                    .build());
        });
        Thread.ofVirtual().name("configd-kms-aws-" + api).start(task);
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
            throw new AwsKmsException("interrupted while waiting for AWS KMS " + api);
        } catch (ExecutionException e) {
            throw translate(api, e.getCause());
        }
    }

    private AwsCredentials resolveCredentials() {
        AwsCredentials creds;
        try {
            creds = credentials.resolveCredentials();
        } catch (RuntimeException e) {
            throw credentialsUnavailable(e);
        }
        if (creds == null) {
            throw new AwsKmsException(credentialsMessage("the credential provider returned none"));
        }
        return creds;
    }

    private AwsKmsException deadlineExceeded(String api) {
        return new AwsKmsException("AWS KMS " + api + " did not complete within the " + cfg.timeout().toMillis()
                + " ms operation deadline (" + AwsKmsConfig.PREFIX + AwsKmsConfig.TIMEOUT_MS
                + "), credential resolution and retries included");
    }

    private AwsKmsException credentialsUnavailable(Throwable t) {
        return new AwsKmsException(credentialsMessage("[" + classChain(t) + "]"));
    }

    private static String credentialsMessage(String detail) {
        return "could not resolve AWS credentials from the SDK default chain (system properties aws.accessKeyId/"
                + "aws.secretAccessKey, env AWS_ACCESS_KEY_ID/AWS_SECRET_ACCESS_KEY, web identity / IRSA"
                + " AWS_WEB_IDENTITY_TOKEN_FILE + AWS_ROLE_ARN, profile AWS_PROFILE, container"
                + " AWS_CONTAINER_CREDENTIALS_*, then instance metadata) " + detail
                + " (the SDK's message is withheld: it can quote STS or metadata-service responses)";
    }

    private AwsKmsException translate(String api, Throwable t) {
        if (t instanceof AwsKmsException e) {
            return e;
        }
        if (hasInChain(t, ApiCallTimeoutException.class) || hasInChain(t, ApiCallAttemptTimeoutException.class)) {
            return deadlineExceeded(api);
        }
        if (t instanceof AwsServiceException ase) {
            return serviceFailure(api, ase);
        }
        return new AwsKmsException("AWS KMS " + api + " to " + target() + " failed: " + transportFailure(t));
    }

    private AwsKmsException serviceFailure(String api, AwsServiceException e) {
        AwsErrorDetails details = e.awsErrorDetails();
        String code = details == null ? null : details.errorCode();
        boolean known = code != null && (CREDENTIAL_CODES.contains(code) || TRANSIENT_CODES.contains(code)
                || THROTTLING_CODES.contains(code) || OTHER_KNOWN_CODES.contains(code));
        int status = e.statusCode();
        String requestId = e.requestId();
        String rid = requestId != null && UUID_SHAPE.matcher(requestId).matches() ? ", request id " + requestId : "";
        return new AwsKmsException("AWS KMS " + api + " at " + target() + " returned HTTP " + status + " "
                + (known ? code : code == null ? "with no error code" : "with an unrecognised error code (withheld)")
                + rid + ": KMS " + explain(api, known ? code : null, status)
                + " (service message withheld: it may echo the request)");
    }

    private String explain(String api, String code, int status) {
        String keyHint = AwsKmsConfig.PREFIX + AwsKmsConfig.KEY_ID + "=" + cfg.keyId();
        if (code != null && CREDENTIAL_CODES.contains(code)) {
            return "rejected the request's credentials (unknown or deactivated access key, wrong secret key, or an"
                    + " expired session) - check the AWS credential chain";
        }
        if (code != null && TRANSIENT_CODES.contains(code)) {
            return "reported an internal or dependency failure";
        }
        if (code != null && THROTTLING_CODES.contains(code)) {
            return "is throttling these credentials' requests";
        }
        if (code != null) {
            switch (code) {
                case "AccessDeniedException", "AccessDenied" -> {
                    return "denied kms:" + api + " for these credentials: the IAM policy or the key policy does not"
                            + " allow it, an EncryptionContext condition does not match, or (on an emulator) the"
                            + " carrier names another key";
                }
                case "IncorrectKeyException" -> {
                    return "says the carrier was sealed under a different key than " + keyHint
                            + " (or an alias that now points elsewhere)";
                }
                case "InvalidCiphertextException" -> {
                    return "could not unseal the carrier - wrong " + AwsKmsConfig.PREFIX + AwsKmsConfig.AAD_CONTEXT
                            + " (EncryptionContext), or a tampered or malformed ciphertext";
                }
                case "NotFoundException" -> {
                    return "has no such key in " + cfg.region() + " - check " + keyHint + " and "
                            + AwsKmsConfig.PREFIX + AwsKmsConfig.REGION;
                }
                case "DisabledException" -> {
                    return "reports the key is disabled";
                }
                case "KMSInvalidStateException" -> {
                    return "reports the key is not usable in its current state (pending deletion or import?)";
                }
                case "InvalidKeyUsageException" -> {
                    return "refuses this key for symmetric encryption - it must be a SYMMETRIC_DEFAULT"
                            + " ENCRYPT_DECRYPT key";
                }
                default -> {
                    return "rejected the request as invalid - check " + keyHint;
                }
            }
        }
        if (status == 401 || status == 403) {
            return "denied the request - the credentials are invalid or expired, or their IAM policy or the key"
                    + " policy does not allow kms:" + api;
        }
        if (status >= 500) {
            return "reported an internal error";
        }
        return "answered with an unexpected error";
    }

    private String target() {
        return cfg.endpoint() == null ? "region " + cfg.region() : AwsKmsConfig.origin(cfg.endpoint());
    }

    private static String transportFailure(Throwable t) {
        String kind;
        if (hasInChain(t, ConnectException.class) || hasInChain(t, NoRouteToHostException.class)) {
            kind = "connection refused or unreachable";
        } else if (hasInChain(t, UnknownHostException.class)) {
            kind = "host could not be resolved";
        } else if (hasInChain(t, SocketTimeoutException.class)) {
            kind = "connect or read timed out";
        } else if (hasInChain(t, SSLException.class)) {
            kind = "TLS failure";
        } else if (hasInChain(t, IOException.class)) {
            kind = "transport failure";
        } else {
            kind = "client-side failure";
        }
        return kind + " [" + classChain(t) + "]";
    }

    private static boolean hasInChain(Throwable t, Class<? extends Throwable> type) {
        Throwable cur = t;
        for (int depth = 0; cur != null && depth < 10; depth++, cur = cur.getCause()) {
            if (type.isInstance(cur)) {
                return true;
            }
        }
        return false;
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

    /** Aborts every exchange and releases the SDK clients without ever blocking the caller. */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        http.refuseNew();
        // Off the caller's thread: disconnecting an HttpURLConnection can wait on the exchange it is cancelling,
        // and the whole point is that the caller is not held past its deadline.
        Thread.ofVirtual().name("configd-kms-aws-close").start(() -> {
            http.abortAll();
            kms.close();
            if (credentials instanceof SdkAutoCloseable c) {
                c.close();
            }
        });
    }

    /**
     * Remembers every exchange it starts so they can all be aborted at the deadline, and refuses new ones after
     * that, so a retry the SDK schedules after the caller gave up never reaches the network.
     */
    private static final class AbortableHttpClient implements SdkHttpClient {

        private final SdkHttpClient delegate;
        private final List<ExecutableHttpRequest> started = new CopyOnWriteArrayList<>();
        private volatile boolean refused;

        AbortableHttpClient(SdkHttpClient delegate) {
            this.delegate = delegate;
        }

        @Override
        public ExecutableHttpRequest prepareRequest(HttpExecuteRequest request) {
            ExecutableHttpRequest real = delegate.prepareRequest(request);
            started.add(real);
            return new ExecutableHttpRequest() {
                @Override
                public HttpExecuteResponse call() throws IOException {
                    if (refused) {
                        throw new IOException("the operation deadline has passed");
                    }
                    return real.call();
                }

                @Override
                public void abort() {
                    real.abort();
                }
            };
        }

        void refuseNew() {
            refused = true;
        }

        void abortAll() {
            refused = true;
            for (ExecutableHttpRequest r : started) {
                try {
                    r.abort();
                } catch (RuntimeException ignored) {
                    // best effort: the exchange may already be finished or torn down
                }
            }
            delegate.close();
        }

        @Override
        public String clientName() {
            return delegate.clientName();
        }

        @Override
        public void close() {
            // The operation owns this client and closes it in abortAll, whatever the KmsClient does on close.
        }
    }
}
