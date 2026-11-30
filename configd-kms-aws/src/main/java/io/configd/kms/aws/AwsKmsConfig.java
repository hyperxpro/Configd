package io.configd.kms.aws;

import io.configd.common.config.ConfigException;
import io.configd.common.config.ConfigSource;
import io.configd.common.kms.JdkHttpClientSwitches;
import io.configd.common.kms.KmsBootContext;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * Resolved AWS KMS provider config. Fail-closed parsing: a missing or malformed setting throws
 * {@link ConfigException} at boot, before any KMS I/O.
 *
 * <p>Every key is all-lowercase and dot-separated, because {@code EnvConfigSource} maps
 * {@code CONFIGD_KMS_AWS_KEY_ID} to {@code configd.kms.aws.key.id} by lowercasing and replacing {@code _} with
 * {@code .}: a camelCase key could never be set from the environment.
 *
 * <p>Transport posture: plain {@code http://} to anything but a literal loopback host is refused unless
 * {@code allow.insecure.http=true} (the Encrypt request carries the custody secret), and no JVM or environment
 * proxy setting is ever picked up; a proxy is used only when {@code proxy.url} names one.
 *
 * <p>There is deliberately no access-key setting. Credentials come from the SDK default chain (system
 * properties, environment, web identity / IRSA, profile, container, instance metadata), so a long-lived
 * static key never has to sit in Configd's config, its env dump or its YAML.
 */
record AwsKmsConfig(
        String keyId,
        String region,
        URI endpoint,
        boolean allowInsecureHttp,
        URI proxy,
        Duration timeout,
        Duration attemptTimeout,
        String aadContext,
        Path caFile,
        List<X509Certificate> caCertificates) {

    static final String PREFIX = "configd.kms.aws.";

    static final String KEY_ID = "key.id";
    static final String REGION = "region";
    static final String ENDPOINT = "endpoint";
    static final String ALLOW_INSECURE_HTTP = "allow.insecure.http";
    static final String PROXY_URL = "proxy.url";
    static final String TIMEOUT_MS = "timeout.ms";
    static final String ATTEMPT_TIMEOUT_MS = "attempt.timeout.ms";
    static final String AAD_CONTEXT = "aad.context";
    static final String TLS_CA_FILE = "tls.ca.file";

    /** Every key suffix this config reads (under {@link #PREFIX}). */
    static final List<String> KEYS = List.of(KEY_ID, REGION, ENDPOINT, ALLOW_INSECURE_HTTP, PROXY_URL, TIMEOUT_MS,
            ATTEMPT_TIMEOUT_MS, AAD_CONTEXT, TLS_CA_FILE);
    private static final int MAX_CA_CERTIFICATES = 64;

    AwsKmsConfig {
        caCertificates = List.copyOf(caCertificates);
    }

    /** Generous because a cold JVM's first SDK call spends seconds initialising on a CPU-starved node. */
    static final long DEFAULT_TIMEOUT_MS = 10_000L;
    static final long MAX_TIMEOUT_MS = 300_000L;
    static final int MAX_AAD_CONTEXT_CHARS = 1024;

    private static final String PARTITION = "aws(?:-[a-z]+)*";
    private static final String REGION_RE = "[a-z]{2}(?:-[a-z]+)+-[0-9]{1,2}";
    private static final String BARE_KEY_ID = "(?:mrk-[0-9a-f]{32}|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})";
    private static final String ALIAS_NAME = "alias/[A-Za-z0-9/_-]{1,250}";

    static final Pattern KEY_ARN = Pattern.compile(
            "arn:(" + PARTITION + "):kms:(" + REGION_RE + "):([0-9]{12}):key/(" + BARE_KEY_ID + ")");
    private static final Pattern ALIAS_ARN = Pattern.compile(
            "arn:" + PARTITION + ":kms:(" + REGION_RE + "):[0-9]{12}:" + ALIAS_NAME);
    private static final Pattern BARE_KEY = Pattern.compile(BARE_KEY_ID);
    private static final Pattern ALIAS = Pattern.compile(ALIAS_NAME);
    private static final Pattern REGION_PATTERN = Pattern.compile(REGION_RE);
    private static final Pattern IPV4_LOOPBACK = Pattern.compile("127\\.[0-9]{1,3}\\.[0-9]{1,3}\\.[0-9]{1,3}");

    private static final Logger LOG = Logger.getLogger(AwsKmsConfig.class.getName());

    @Override
    public String toString() {
        // Nothing here is secret (no credential is ever configured), but the shape stays explicit so a
        // future field cannot reach a log line by way of the generated record toString.
        return "AwsKmsConfig[keyId=" + keyId + ", region=" + region + ", endpoint="
                + (endpoint == null ? "<sdk default>" : origin(endpoint)) + ", allowInsecureHttp=" + allowInsecureHttp
                + ", proxy=" + (proxy == null ? "<none>" : origin(proxy)) + ", timeout=" + timeout
                + ", attemptTimeout=" + attemptTimeout + ", aadContext=" + aadContext + ", tlsCaFile="
                + (caFile == null ? "<jdk default>" : caFile + " (" + caCertificates.size() + " certificates)") + "]";
    }

    static AwsKmsConfig parse(ConfigSource cfg, KmsBootContext ctx) {
        return parse(cfg, ctx, JdkHttpClientSwitches.process());
    }

    /**
     * @param jvm where the JDK reads its JVM-wide TLS debug and HttpURLConnection capture switches (launch arguments,
     *            the live property, {@code net.properties}: it reads them once); injectable so tests never set the
     *            real ones
     */
    static AwsKmsConfig parse(ConfigSource cfg, KmsBootContext ctx, JdkHttpClientSwitches.Sources jvm) {
        Objects.requireNonNull(ctx, "ctx");
        String keyId = require(cfg, KEY_ID);
        String regionInKeyId = regionOf(keyId);
        String region = optional(cfg, REGION).orElse(regionInKeyId);
        if (region == null) {
            throw new ConfigException("missing required config " + PREFIX + REGION
                    + " (it may be omitted only when " + PREFIX + KEY_ID + " is a key or alias ARN)");
        }
        if (!REGION_PATTERN.matcher(region).matches()) {
            // Not quoted: a malformed value may carry CR/LF into the boot log.
            throw new ConfigException(PREFIX + REGION + " must be an AWS region name such as eu-west-1");
        }
        if (regionInKeyId != null && !regionInKeyId.equals(region)) {
            throw new ConfigException(PREFIX + KEY_ID + " names a key in " + regionInKeyId + " but " + PREFIX
                    + REGION + " is " + region + ": KMS keys are regional, so every call would fail");
        }
        boolean allowInsecureHttp = cfg.getBoolean(PREFIX + ALLOW_INSECURE_HTTP, false);
        URI endpoint = null;
        Optional<String> rawEndpoint = optional(cfg, ENDPOINT);
        if (rawEndpoint.isPresent()) {
            String problem = endpointProblem(rawEndpoint.get(), allowInsecureHttp);
            if (problem != null) {
                throw new ConfigException(PREFIX + ENDPOINT + " " + problem);
            }
            endpoint = URI.create(rawEndpoint.get());
            warnIfInsecure(endpoint, PREFIX + ENDPOINT);
        }
        String refusal = jvmSwitchRefusal(jvm, endpoint);
        if (refusal != null) {
            throw new ConfigException(refusal);
        }
        URI proxy = optional(cfg, PROXY_URL).map(AwsKmsConfig::validateProxy).orElse(null);
        long timeoutMs = cfg.getLong(PREFIX + TIMEOUT_MS, DEFAULT_TIMEOUT_MS);
        if (timeoutMs <= 0 || timeoutMs > MAX_TIMEOUT_MS) {
            throw new ConfigException(PREFIX + TIMEOUT_MS + " must be in (0, " + MAX_TIMEOUT_MS + "] (was "
                    + timeoutMs + "): it bounds every KMS operation end to end, and boot blocks on it");
        }
        // Half the budget by default leaves room for at least one retry of a stalled attempt.
        long attemptMs = cfg.getLong(PREFIX + ATTEMPT_TIMEOUT_MS, Math.max(1, timeoutMs / 2));
        if (attemptMs <= 0 || attemptMs > timeoutMs) {
            throw new ConfigException(PREFIX + ATTEMPT_TIMEOUT_MS + " must be in (0, " + PREFIX + TIMEOUT_MS
                    + "=" + timeoutMs + "] (was " + attemptMs + ")");
        }
        String aadContext = optional(cfg, AAD_CONTEXT).orElse(ctx.nodeId());
        if (aadContext.length() > MAX_AAD_CONTEXT_CHARS || aadContext.chars().anyMatch(Character::isISOControl)) {
            throw new ConfigException(PREFIX + AAD_CONTEXT + " must be at most " + MAX_AAD_CONTEXT_CHARS
                    + " characters with no control characters: it is the EncryptionContext value KMS records in"
                    + " CloudTrail");
        }
        Path caFile = optional(cfg, TLS_CA_FILE).map(Path::of).orElse(null);
        List<X509Certificate> caCertificates = caFile == null ? List.of() : loadCertificates(caFile);
        return new AwsKmsConfig(keyId, region, endpoint, allowInsecureHttp, proxy, Duration.ofMillis(timeoutMs),
                Duration.ofMillis(attemptMs), aadContext, caFile, caCertificates);
    }

    /**
     * Why the provider will not run under the JVM's JDK switches, or {@code null}. Both print what a request carries:
     * the SigV4 {@code Authorization} header, an STS session token ({@code x-amz-security-token}) and, on Encrypt,
     * the custody secret. {@value JdkHttpClientSwitches#TLS_DEBUG} hex-dumps every TLS record's plaintext;
     * {@value JdkHttpClientSwitches#CAPTURE_RULES} copies matching {@code HttpURLConnection} exchanges, https
     * included, to files in plaintext. Both are accepted only for a configured literal loopback endpoint (an
     * emulator). {@code java.net.http}'s switches do not concern this provider, which uses {@code HttpURLConnection}.
     */
    static String jvmSwitchRefusal(JdkHttpClientSwitches.Sources jvm, URI endpoint) {
        if (endpoint != null && isLoopbackHost(endpoint.getHost())) {
            return null;
        }
        String target = endpoint == null ? "AWS KMS" : origin(endpoint);
        if (JdkHttpClientSwitches.tlsPlaintextDumpEnabled(jvm)) {
            return "the JVM runs with -D" + JdkHttpClientSwitches.TLS_DEBUG + " set empty or naming all or plaintext,"
                    + " which makes JSSE hex-dump the plaintext of every TLS record: the request signature, any STS"
                    + " session token and the custody secret for " + target + " would reach the log. Refusing to build"
                    + " the AWS KMS provider; use ssl:handshake to debug TLS (a dump is accepted only for a literal"
                    + " loopback " + PREFIX + ENDPOINT + ")";
        }
        if (JdkHttpClientSwitches.urlConnectionCaptureEnabled(jvm)) {
            return "the JVM runs with -D" + JdkHttpClientSwitches.CAPTURE_RULES + " (or sets it in net.properties),"
                    + " which makes HttpURLConnection copy matching exchanges, https included, to files in plaintext:"
                    + " the request signature, any STS session token, the credentials-endpoint tokens and the custody"
                    + " secret for " + target + " could be captured. Refusing to build the AWS KMS provider; remove it"
                    + " (it is accepted only for a literal loopback " + PREFIX + ENDPOINT + ")";
        }
        return null;
    }

    private static List<X509Certificate> loadCertificates(Path file) {
        List<X509Certificate> out = new ArrayList<>();
        try (InputStream in = Files.newInputStream(file)) {
            for (var c : CertificateFactory.getInstance("X.509").generateCertificates(in)) {
                out.add((X509Certificate) c);
            }
        } catch (IOException e) {
            throw new ConfigException(PREFIX + TLS_CA_FILE + " " + file + " cannot be read ["
                    + e.getClass().getName() + "]");
        } catch (CertificateException | ClassCastException e) {
            throw new ConfigException(PREFIX + TLS_CA_FILE + " " + file + " is not a PEM or DER X.509 certificate"
                    + " bundle");
        }
        if (out.isEmpty() || out.size() > MAX_CA_CERTIFICATES) {
            throw new ConfigException(PREFIX + TLS_CA_FILE + " " + file + " must hold 1.." + MAX_CA_CERTIFICATES
                    + " certificates, holds " + out.size());
        }
        return out;
    }

    /** True when {@code arn} is a well-formed KMS key ARN (not an alias ARN). */
    static boolean isKeyArn(String arn) {
        return arn != null && arn.length() <= 2048 && KEY_ARN.matcher(arn).matches();
    }

    /**
     * Whether two key ARNs name the same KMS key. A multi-Region key ({@code mrk-}) shares its key id and key
     * material across its replicas, so a carrier sealed by the primary is legitimately unsealed by a replica
     * in another region, which answers with its own regional ARN.
     */
    static boolean sameKey(String a, String b) {
        Matcher ma = KEY_ARN.matcher(a);
        Matcher mb = KEY_ARN.matcher(b);
        if (!ma.matches() || !mb.matches()) {
            return false;
        }
        boolean sameIdentity = ma.group(1).equals(mb.group(1)) && ma.group(3).equals(mb.group(3))
                && ma.group(4).equals(mb.group(4));
        return sameIdentity && (ma.group(2).equals(mb.group(2)) || ma.group(4).startsWith("mrk-"));
    }

    /**
     * Whether the ARN KMS reported for an Encrypt is the key this config names. Only checkable when the
     * configured id is a key ARN or a bare key id; an alias resolves server-side.
     */
    boolean namesKey(String keyArn) {
        Matcher m = KEY_ARN.matcher(keyArn);
        if (!m.matches() || !m.group(2).equals(region)) {
            return false;
        }
        if (KEY_ARN.matcher(keyId).matches()) {
            return sameKey(keyId, keyArn);
        }
        if (BARE_KEY.matcher(keyId).matches()) {
            return m.group(4).equals(keyId);
        }
        return true;
    }

    private static String regionOf(String keyId) {
        Matcher key = KEY_ARN.matcher(keyId);
        if (key.matches()) {
            return key.group(2);
        }
        Matcher alias = ALIAS_ARN.matcher(keyId);
        if (alias.matches()) {
            return alias.group(1);
        }
        if (BARE_KEY.matcher(keyId).matches() || ALIAS.matcher(keyId).matches()) {
            return null;
        }
        throw new ConfigException(PREFIX + KEY_ID + " must be a KMS key id, key ARN, alias name (alias/...) or"
                + " alias ARN, was '" + keyId + "'");
    }

    /**
     * Literal loopback only. A name other than {@code localhost} is not resolved: config parsing does no I/O, and a
     * name that resolves to loopback today can resolve elsewhere tomorrow.
     */
    static boolean isLoopbackHost(String host) {
        if (host == null) {
            return false;
        }
        String h = host.toLowerCase(Locale.ROOT);
        return h.equals("localhost") || h.equals("[::1]") || h.equals("::1") || IPV4_LOOPBACK.matcher(h).matches();
    }

    /** {@code scheme://host[:port]}: the only part of a configured URL that is ever quoted. */
    static String origin(URI uri) {
        return uri.getScheme().toLowerCase(Locale.ROOT) + "://" + uri.getHost()
                + (uri.getPort() < 0 ? "" : ":" + uri.getPort());
    }

    private static URI validateProxy(String raw) {
        // Nothing of the raw value is ever quoted: a proxy URL is where people paste user:password.
        URI uri;
        try {
            uri = new URI(raw);
        } catch (URISyntaxException e) {
            throw new ConfigException(PREFIX + PROXY_URL + " is not a valid URI");
        }
        if (uri.getRawUserInfo() != null) {
            throw new ConfigException(PREFIX + PROXY_URL + " must not embed credentials (user-info); proxy"
                    + " authentication is not supported");
        }
        String path = uri.getRawPath();
        if (!"http".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getPort() < 0
                || (path != null && !path.isEmpty() && !path.equals("/")) || uri.getRawQuery() != null
                || uri.getRawFragment() != null) {
            throw new ConfigException(PREFIX + PROXY_URL + " must be http://host:port (an HTTP CONNECT proxy; TLS to"
                    + " KMS stays end to end)");
        }
        return uri;
    }

    /**
     * Why {@code raw} cannot be used as a KMS or STS endpoint, or {@code null} if it can. The one rule for every
     * endpoint the provider will talk to, whether configured here or picked up by the SDK from the environment, a
     * system property or a profile. Never quotes the value: a URL is where user:password and tokens get pasted.
     */
    static String endpointProblem(String raw, boolean allowInsecureHttp) {
        URI uri;
        try {
            uri = new URI(raw);
        } catch (URISyntaxException e) {
            return "is not a valid URI";
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            return "must be an http:// or https:// URL";
        }
        if (uri.getRawUserInfo() != null) {
            return "must not embed credentials (user-info)";
        }
        if (uri.getHost() == null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            return "must be scheme://host[:port][/path] with no query or fragment";
        }
        if (scheme.equals("http") && !isLoopbackHost(uri.getHost()) && !allowInsecureHttp) {
            return "is plain http:// to a non-loopback host: the Encrypt request carries the custody secret and the"
                    + " response carries it back. Use https://, or set " + PREFIX + ALLOW_INSECURE_HTTP
                    + "=true for an emulator on a trusted network";
        }
        return null;
    }

    /** Logs the loud warning for an accepted plain-http, non-loopback endpoint; a no-op for anything else. */
    static void warnIfInsecure(URI endpoint, String origin) {
        if ("http".equalsIgnoreCase(endpoint.getScheme()) && !isLoopbackHost(endpoint.getHost())) {
            LOG.log(Level.WARNING, "INSECURE: " + PREFIX + ALLOW_INSECURE_HTTP + "=true - the AWS KMS provider will"
                    + " send the at-rest custody secret over plain HTTP to " + origin(endpoint) + " (from " + origin
                    + "). Anyone on that network path can read it. Never use this outside a test environment.");
        }
    }

    private static Optional<String> optional(ConfigSource cfg, String suffix) {
        return cfg.getString(PREFIX + suffix).map(String::trim).filter(s -> !s.isEmpty());
    }

    private static String require(ConfigSource cfg, String suffix) {
        return optional(cfg, suffix)
                .orElseThrow(() -> new ConfigException("missing required config " + PREFIX + suffix));
    }
}
