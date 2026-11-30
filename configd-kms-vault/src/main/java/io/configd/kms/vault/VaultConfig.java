package io.configd.kms.vault;

import io.configd.common.config.ConfigException;
import io.configd.common.config.ConfigSource;
import io.configd.common.kms.JdkHttpClientSwitches;
import io.configd.common.kms.KmsBootContext;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Resolved Vault Transit KMS config. Fail-closed parsing: a missing or malformed setting throws
 * {@link ConfigException} at boot, before any Vault I/O.
 *
 * <p>Every key is all-lowercase and dot-separated, because {@code EnvConfigSource} maps
 * {@code CONFIGD_KMS_VAULT_TRANSIT_KEY_NAME} to {@code configd.kms.vault.transit.key.name} by lowercasing
 * and replacing {@code _} with {@code .}: a camelCase key could never be set from the environment.
 */
record VaultConfig(
        String address,
        String transitMount,
        String keyName,
        String namespace,
        Auth auth,
        Path caFile,
        String aadContext,
        int bits,
        Duration timeout,
        boolean allowInsecureHttp) {

    static final String PREFIX = "configd.kms.vault.";

    static final String ADDRESS = "address";
    static final String TRANSIT_MOUNT = "transit.mount";
    static final String TRANSIT_KEY_NAME = "transit.key.name";
    static final String NAMESPACE = "namespace";
    static final String TLS_CA_FILE = "tls.ca.file";
    static final String AAD_CONTEXT = "aad.context";
    static final String BITS = "bits";
    static final String TIMEOUT_MS = "timeout.ms";
    static final String AUTH_METHOD = "auth.method";
    static final String APPROLE_ROLE_ID = "auth.approle.role.id";
    static final String APPROLE_SECRET_ID = "auth.approle.secret.id";
    static final String APPROLE_SECRET_ID_FILE = "auth.approle.secret.id.file";
    static final String TOKEN = "auth.token";
    static final String TOKEN_FILE = "auth.token.file";
    static final String ALLOW_INSECURE_HTTP = "allow.insecure.http";

    /** Every key suffix this config reads (under {@link #PREFIX}). */
    static final List<String> KEYS = List.of(ADDRESS, TRANSIT_MOUNT, TRANSIT_KEY_NAME, NAMESPACE, TLS_CA_FILE,
            AAD_CONTEXT, BITS, TIMEOUT_MS, AUTH_METHOD, APPROLE_ROLE_ID, APPROLE_SECRET_ID, APPROLE_SECRET_ID_FILE,
            TOKEN, TOKEN_FILE, ALLOW_INSECURE_HTTP);

    /** IPv4 loopback literal (127.0.0.0/8). Deliberately a literal match: resolving a name here would be boot I/O. */
    private static final Pattern IPV4_LOOPBACK = Pattern.compile("127\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}");

    static final long MAX_TIMEOUT_MS = 300_000L;

    /** A Vault path segment: what Vault accepts in a mount or key name, and nothing that rewrites the URL path. */
    private static final Pattern PATH_SEGMENT = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]*");
    /** Visible ASCII only: namespace and token travel in HTTP headers, where CR/LF or controls are injection. */
    private static final Pattern VISIBLE_ASCII = Pattern.compile("[\\x21-\\x7E]+");

    record Auth(Method method, String roleId, String secretId, String token) {

        enum Method {
            APPROLE,
            TOKEN
        }

        @Override
        public String toString() {
            // The generated record toString would print secretId and token verbatim into any log line.
            return "Auth[method=" + method + ", roleId=" + roleId
                    + ", secretId=" + redacted(secretId) + ", token=" + redacted(token) + "]";
        }

        private static String redacted(String secret) {
            return secret == null ? "null" : "<redacted>";
        }
    }

    @Override
    public String toString() {
        return "VaultConfig[address=" + address + ", transitMount=" + transitMount + ", keyName=" + keyName
                + ", namespace=" + namespace + ", auth=" + auth + ", caFile=" + caFile + ", aadContext=" + aadContext
                + ", bits=" + bits + ", timeout=" + timeout + ", allowInsecureHttp=" + allowInsecureHttp + "]";
    }

    /**
     * True when calls go over plain {@code http://} to anything but a loopback literal or {@code localhost}:
     * the AppRole secret id, the Vault token and (in every seal and unseal) the custody secret itself then
     * cross the network in cleartext.
     */
    boolean cleartextToNonLoopback() {
        return "http".equalsIgnoreCase(URI.create(address).getScheme()) && !addressIsLoopback(address);
    }

    private static boolean addressIsLoopback(String address) {
        String host = URI.create(address).getHost().toLowerCase(Locale.ROOT);
        return host.equals("localhost") || host.equals("[::1]") || IPV4_LOOPBACK.matcher(host).matches();
    }

    static VaultConfig parse(ConfigSource cfg, KmsBootContext ctx) {
        return parse(cfg, ctx, JdkHttpClientSwitches.process());
    }

    /**
     * @param jvm where the JDK reads its HttpClient switches (launch arguments, the live property and
     *            {@code net.properties}: it reads them once, so the live property alone is not enough); injectable so
     *            tests never set the real ones
     */
    static VaultConfig parse(ConfigSource cfg, KmsBootContext ctx, JdkHttpClientSwitches.Sources jvm) {
        Objects.requireNonNull(ctx, "ctx");
        String address = validateAddress(require(cfg, ADDRESS).replaceAll("/+$", ""));
        if (!addressIsLoopback(address)) {
            URI uri = URI.create(address);
            String origin = uri.getScheme().toLowerCase(Locale.ROOT) + "://" + uri.getHost()
                    + (uri.getPort() < 0 ? "" : ":" + uri.getPort());
            if (JdkHttpClientSwitches.secretLoggingEnabled(jvm)) {
                throw new ConfigException("the JVM runs with -D" + JdkHttpClientSwitches.LOG + " naming a category"
                        + " (headers, all, content or frames), or -D" + JdkHttpClientSwitches.HPACK_LOG + "=NORMAL or"
                        + " EXTRA, which makes the JDK print every request header unredacted: the X-Vault-Token for "
                        + origin + " would reach the log. Refusing to build the Vault Transit provider; restrict "
                        + JdkHttpClientSwitches.LOG + " to errors,requests and remove "
                        + JdkHttpClientSwitches.HPACK_LOG + " (they are accepted only for a loopback " + PREFIX
                        + ADDRESS + ")");
            }
            if (JdkHttpClientSwitches.tlsPlaintextDumpEnabled(jvm)) {
                throw new ConfigException("the JVM runs with -D" + JdkHttpClientSwitches.TLS_DEBUG + " set empty or"
                        + " naming all or plaintext, which makes JSSE hex-dump the plaintext of every TLS record: the"
                        + " X-Vault-Token, the AppRole secret id and the custody material for " + origin + " would"
                        + " reach the log. Refusing to build the Vault Transit provider; use ssl:handshake to debug TLS"
                        + " (a dump is accepted only for a loopback " + PREFIX + ADDRESS + ")");
            }
            if (JdkHttpClientSwitches.hostnameVerificationDisabled(jvm)) {
                // The client pins hostname verification (VaultTransitClient), so the switch cannot weaken it; this is
                // the second line should a future JDK stop honouring the pin.
                throw new ConfigException("the JVM runs with -D" + JdkHttpClientSwitches.DISABLE_HOSTNAME_VERIFICATION
                        + ", which turns off TLS hostname verification for every JDK HttpClient that does not pin it."
                        + " The provider pins it for " + origin + ", but refuses to run key custody in a JVM configured"
                        + " to accept impostors; remove the property (it is accepted only for a loopback " + PREFIX
                        + ADDRESS + ")");
            }
        }
        String transitMount = validateMount(optional(cfg, TRANSIT_MOUNT).orElse("transit"));
        String keyName = require(cfg, TRANSIT_KEY_NAME);
        if (!PATH_SEGMENT.matcher(keyName).matches()) {
            throw new ConfigException(PREFIX + TRANSIT_KEY_NAME + " must be a single Vault key name"
                    + " ([A-Za-z0-9_.-], not starting with '.' or '-'), was '" + keyName + "'");
        }
        String namespace = optional(cfg, NAMESPACE).orElse(null);
        if (namespace != null && !VISIBLE_ASCII.matcher(namespace).matches()) {
            throw new ConfigException(PREFIX + NAMESPACE + " must be visible ASCII without spaces");
        }
        Path caFile = optional(cfg, TLS_CA_FILE).map(Path::of).orElse(null);
        String aadContext = optional(cfg, AAD_CONTEXT).orElse(ctx.nodeId());
        int bits = cfg.getInt(PREFIX + BITS, 256);
        if (bits != 128 && bits != 256 && bits != 512) {
            throw new ConfigException(PREFIX + BITS + " must be 128, 256 or 512 (was " + bits + ")");
        }
        long timeoutMs = cfg.getLong(PREFIX + TIMEOUT_MS, 5000L);
        if (timeoutMs <= 0 || timeoutMs > MAX_TIMEOUT_MS) {
            throw new ConfigException(PREFIX + TIMEOUT_MS + " must be in (0, " + MAX_TIMEOUT_MS + "] (was "
                    + timeoutMs + "): it bounds every Vault operation end to end, and boot blocks on it");
        }
        boolean allowInsecureHttp = cfg.getBoolean(PREFIX + ALLOW_INSECURE_HTTP, false);
        VaultConfig parsed = new VaultConfig(address, transitMount, keyName, namespace, parseAuth(cfg), caFile,
                aadContext, bits, Duration.ofMillis(timeoutMs), allowInsecureHttp);
        if (parsed.cleartextToNonLoopback() && !allowInsecureHttp) {
            throw new ConfigException(PREFIX + ADDRESS + " uses http:// to a non-loopback host, so the AppRole"
                    + " secret id, the Vault token and the custody secret would cross the network in cleartext."
                    + " Use https:// (with " + PREFIX + TLS_CA_FILE + " for a private CA), or set " + PREFIX
                    + ALLOW_INSECURE_HTTP + "=true to accept that risk explicitly");
        }
        return parsed;
    }

    private static String validateAddress(String address) {
        URI uri;
        try {
            uri = new URI(address);
        } catch (URISyntaxException e) {
            throw new ConfigException(PREFIX + ADDRESS + " is not a valid URI");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new ConfigException(PREFIX + ADDRESS + " must be an http:// or https:// URL");
        }
        // Checked before anything that echoes the address: user-info is a credential, and the address is
        // otherwise quoted in every unavailability message.
        if (uri.getRawUserInfo() != null) {
            throw new ConfigException(PREFIX + ADDRESS + " must not embed credentials (user-info); use "
                    + PREFIX + "auth.*");
        }
        if (uri.getHost() == null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            // Never quote the address: a password with '#', a second '@' or a bad port makes URI parse a
            // registry-based authority, so the user-info check above sees nothing and the credential would be
            // echoed here; a query string can carry a token the same way.
            throw new ConfigException(PREFIX + ADDRESS + " must be scheme://host[:port][/path] with no user-info,"
                    + " query or fragment (value withheld: it may embed a credential)");
        }
        return address;
    }

    private static String validateMount(String mount) {
        // A mount may be nested (team-a/transit), but every segment must be a plain name: '..' or an empty
        // segment would let the configured value re-target a different Vault API path.
        for (String seg : mount.split("/", -1)) {
            if (!PATH_SEGMENT.matcher(seg).matches()) {
                throw new ConfigException(PREFIX + TRANSIT_MOUNT + " must be '/'-separated Vault path segments"
                        + " ([A-Za-z0-9_.-], not starting with '.' or '-'), was '" + mount + "'");
            }
        }
        return mount;
    }

    private static Auth parseAuth(ConfigSource cfg) {
        String method = optional(cfg, AUTH_METHOD).map(s -> s.toLowerCase(Locale.ROOT)).orElse("approle");
        return switch (method) {
            case "approle" -> {
                String roleId = visibleAscii(require(cfg, APPROLE_ROLE_ID), APPROLE_ROLE_ID);
                String secretId = resolveSecret(cfg, APPROLE_SECRET_ID, APPROLE_SECRET_ID_FILE);
                yield new Auth(Auth.Method.APPROLE, roleId, secretId, null);
            }
            case "token" -> {
                String token = visibleAscii(resolveSecret(cfg, TOKEN, TOKEN_FILE), TOKEN);
                yield new Auth(Auth.Method.TOKEN, null, null, token);
            }
            // kubernetes / cert / jwt auth are pluggable extension points (present the platform identity to
            // the matching Vault auth mount) but are not implemented. Fail loud rather than guess a method.
            default -> throw new ConfigException(PREFIX + AUTH_METHOD + "='" + method + "' is not supported;"
                    + " use 'approle' (default) or 'token'. kubernetes/cert/jwt are future extension points.");
        };
    }

    private static String visibleAscii(String value, String key) {
        if (!VISIBLE_ASCII.matcher(value).matches()) {
            // Never quote the value: for the token key it is the credential itself.
            throw new ConfigException(PREFIX + key + " must be visible ASCII without spaces or control characters");
        }
        return value;
    }

    /** Reads a secret from a direct config value, else from a file path, failing loud if neither is set. */
    private static String resolveSecret(ConfigSource cfg, String directKey, String fileKey) {
        Optional<String> direct = optional(cfg, directKey);
        if (direct.isPresent()) {
            return direct.get();
        }
        Optional<String> file = optional(cfg, fileKey);
        if (file.isPresent()) {
            String secret;
            try {
                secret = new String(Files.readAllBytes(Path.of(file.get())), StandardCharsets.UTF_8).trim();
            } catch (IOException e) {
                throw new ConfigException("cannot read " + PREFIX + fileKey + " at " + file.get() + " ("
                        + e.getClass().getSimpleName() + ")");
            }
            if (secret.isEmpty()) {
                throw new ConfigException(PREFIX + fileKey + " at " + file.get() + " is empty");
            }
            return secret;
        }
        throw new ConfigException("Vault auth requires " + PREFIX + directKey + " or " + PREFIX + fileKey);
    }

    private static Optional<String> optional(ConfigSource cfg, String suffix) {
        return cfg.getString(PREFIX + suffix).map(String::trim).filter(s -> !s.isEmpty());
    }

    private static String require(ConfigSource cfg, String suffix) {
        return optional(cfg, suffix)
                .orElseThrow(() -> new ConfigException("missing required config " + PREFIX + suffix));
    }
}
