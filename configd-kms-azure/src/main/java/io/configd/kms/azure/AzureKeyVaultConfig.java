package io.configd.kms.azure;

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
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Resolved Azure Key Vault provider config. Fail-closed parsing: a missing or malformed setting throws
 * {@link ConfigException} at boot, before any network I/O.
 *
 * <p>Every key is all-lowercase and dot-separated, because {@code EnvConfigSource} maps
 * {@code CONFIGD_KMS_AZURE_KEY_ID} to {@code configd.kms.azure.key.id}: a camelCase key could never be set from the
 * environment.
 *
 * <p>There is deliberately no client-secret or certificate setting. Credentials come from workload identity, then
 * managed identity ({@link AzureCredentialChain}), so no long-lived secret has to sit in Configd's config, its
 * environment dump or its YAML.
 */
record AzureKeyVaultConfig(
        KeyVaultKeyId keyId,
        Set<String> acceptedVersions,
        String aadContext,
        Duration timeout,
        Duration attemptTimeout,
        boolean allowInsecureHttp,
        URI proxy,
        Path caFile,
        List<X509Certificate> caCertificates,
        String managedIdentityClientId,
        boolean challengeResourceVerification,
        boolean instanceDiscovery,
        boolean jdkHostnameVerificationOff,
        boolean jdkSecretLogging,
        boolean jdkTlsPlaintextDump) {

    static final String PREFIX = "configd.kms.azure.";

    static final String KEY_ID = "key.id";
    static final String KEY_VERSIONS = "key.versions";
    static final String AAD_CONTEXT = "aad.context";
    static final String TIMEOUT_MS = "timeout.ms";
    static final String ATTEMPT_TIMEOUT_MS = "attempt.timeout.ms";
    static final String ALLOW_INSECURE_HTTP = "allow.insecure.http";
    static final String PROXY_URL = "proxy.url";
    static final String TLS_CA_FILE = "tls.ca.file";
    static final String MANAGED_IDENTITY_CLIENT_ID = "managed.identity.client.id";
    static final String CHALLENGE_RESOURCE_VERIFICATION = "challenge.resource.verification";
    static final String INSTANCE_DISCOVERY = "identity.instance.discovery";

    /** Every key suffix this config reads (under {@link #PREFIX}). */
    static final List<String> KEYS = List.of(KEY_ID, KEY_VERSIONS, AAD_CONTEXT, TIMEOUT_MS, ATTEMPT_TIMEOUT_MS,
            ALLOW_INSECURE_HTTP, PROXY_URL, TLS_CA_FILE, MANAGED_IDENTITY_CLIENT_ID, CHALLENGE_RESOURCE_VERIFICATION,
            INSTANCE_DISCOVERY);

    /** Generous because a cold JVM's first SDK call spends seconds initialising on a CPU-starved node. */
    static final long DEFAULT_TIMEOUT_MS = 15_000L;
    static final long MAX_TIMEOUT_MS = 300_000L;
    static final int MAX_AAD_CONTEXT_CHARS = 1024;
    private static final int MAX_CA_CERTIFICATES = 64;

    /** A client id or object id: a GUID in practice; anything else in this alphabet is refused by Entra anyway. */
    static final Pattern CLIENT_ID = Pattern.compile("[0-9A-Za-z-]{1,64}");

    AzureKeyVaultConfig {
        acceptedVersions = Set.copyOf(acceptedVersions);
        caCertificates = List.copyOf(caCertificates);
    }

    /** Whether a carrier may name {@code version} of the configured key: exactly the versions the operator listed. */
    boolean accepts(KeyVaultKeyId kid) {
        return kid.sameKey(keyId) && kid.versioned()
                && acceptedVersions.contains(kid.version().toLowerCase(Locale.ROOT));
    }

    @Override
    public String toString() {
        // Nothing here is secret (no credential is ever configured); spelled out so a future field cannot reach a
        // log line by way of the generated record toString.
        return "AzureKeyVaultConfig[keyId=" + keyId + ", acceptedVersions=" + new TreeSet<>(acceptedVersions)
                + ", aadContext=" + aadContext + ", timeout=" + timeout
                + ", attemptTimeout=" + attemptTimeout + ", allowInsecureHttp=" + allowInsecureHttp + ", proxy="
                + (proxy == null ? "<none>" : origin(proxy)) + ", tlsCaFile=" + (caFile == null ? "<jdk default>"
                : caFile + " (" + caCertificates.size() + " certificates)") + ", managedIdentityClientId="
                + (managedIdentityClientId == null ? "<system-assigned or AZURE_CLIENT_ID>" : managedIdentityClientId)
                + ", challengeResourceVerification=" + challengeResourceVerification + ", instanceDiscovery="
                + instanceDiscovery + "]";
    }

    static AzureKeyVaultConfig parse(ConfigSource cfg, KmsBootContext ctx) {
        return parse(cfg, ctx, JdkHttpClientSwitches.process());
    }

    /** @param jvm where the JDK reads its HttpClient switches; injectable so tests never set the real, read-once ones */
    static AzureKeyVaultConfig parse(ConfigSource cfg, KmsBootContext ctx, JdkHttpClientSwitches.Sources jvm) {
        Objects.requireNonNull(ctx, "ctx");
        KeyVaultKeyId keyId;
        try {
            keyId = KeyVaultKeyId.parse(require(cfg, KEY_ID));
        } catch (IllegalArgumentException e) {
            throw new ConfigException(PREFIX + KEY_ID + " " + e.getMessage());
        }
        Set<String> acceptedVersions = acceptedVersions(keyId, optional(cfg, KEY_VERSIONS).orElse(null));
        boolean hostnameOff = JdkHttpClientSwitches.hostnameVerificationDisabled(jvm);
        boolean secretLogging = JdkHttpClientSwitches.secretLoggingEnabled(jvm);
        boolean tlsDump = JdkHttpClientSwitches.tlsPlaintextDumpEnabled(jvm);
        String refusal = jdkSwitchRefusal(hostnameOff, secretLogging, tlsDump, "Key Vault at " + keyId.vaultUrl(),
                keyId.loopback());
        if (refusal != null) {
            throw new ConfigException(refusal);
        }
        String aadContext = optional(cfg, AAD_CONTEXT).orElse(ctx.nodeId());
        if (aadContext.length() > MAX_AAD_CONTEXT_CHARS || aadContext.chars().anyMatch(Character::isISOControl)) {
            throw new ConfigException(PREFIX + AAD_CONTEXT + " must be at most " + MAX_AAD_CONTEXT_CHARS
                    + " characters with no control characters");
        }
        long timeoutMs = cfg.getLong(PREFIX + TIMEOUT_MS, DEFAULT_TIMEOUT_MS);
        if (timeoutMs <= 0 || timeoutMs > MAX_TIMEOUT_MS) {
            throw new ConfigException(PREFIX + TIMEOUT_MS + " must be in (0, " + MAX_TIMEOUT_MS + "] (was "
                    + timeoutMs + "): it bounds every Key Vault operation end to end, and boot blocks on it");
        }
        // Half the budget by default leaves room for at least one retry of a stalled attempt.
        long attemptMs = cfg.getLong(PREFIX + ATTEMPT_TIMEOUT_MS, Math.max(1, timeoutMs / 2));
        if (attemptMs <= 0 || attemptMs > timeoutMs) {
            throw new ConfigException(PREFIX + ATTEMPT_TIMEOUT_MS + " must be in (0, " + PREFIX + TIMEOUT_MS
                    + "=" + timeoutMs + "] (was " + attemptMs + ")");
        }
        boolean allowInsecureHttp = cfg.getBoolean(PREFIX + ALLOW_INSECURE_HTTP, false);
        URI proxy = optional(cfg, PROXY_URL).map(AzureKeyVaultConfig::validateProxy).orElse(null);
        Path caFile = optional(cfg, TLS_CA_FILE).map(Path::of).orElse(null);
        List<X509Certificate> caCertificates = caFile == null ? List.of() : loadCertificates(caFile);
        String miClientId = optional(cfg, MANAGED_IDENTITY_CLIENT_ID).orElse(null);
        if (miClientId != null && !CLIENT_ID.matcher(miClientId).matches()) {
            throw new ConfigException(PREFIX + MANAGED_IDENTITY_CLIENT_ID + " must be the client id (a GUID) of a"
                    + " user-assigned managed identity");
        }
        boolean verifyChallenge = cfg.getBoolean(PREFIX + CHALLENGE_RESOURCE_VERIFICATION, true);
        if (!verifyChallenge && !keyId.loopback()) {
            // The check stops a vault host from steering the token request to another resource's audience. Only an
            // emulator on this machine, whose challenge names "localhost" itself, has a reason to skip it.
            throw new ConfigException(PREFIX + CHALLENGE_RESOURCE_VERIFICATION + "=false is accepted only for a vault"
                    + " on a literal loopback host (an emulator such as Lowkey Vault); " + keyId.vaultUrl()
                    + " is not one");
        }
        boolean instanceDiscovery = cfg.getBoolean(PREFIX + INSTANCE_DISCOVERY, true);
        return new AzureKeyVaultConfig(keyId, acceptedVersions, aadContext, Duration.ofMillis(timeoutMs),
                Duration.ofMillis(attemptMs), allowInsecureHttp, proxy, caFile, caCertificates, miClientId,
                verifyChallenge, instanceDiscovery, hostnameOff, secretLogging, tlsDump);
    }

    /**
     * The key versions a carrier may name: the version {@code key.id} names, if any, and every version in
     * {@code key.versions}. A carrier's signature proves only that a holder of the private half of the version it
     * names sealed it, and anyone allowed to import a version (keys/import, BYOK) holds that version's private half
     * without ever calling Key Vault. So the versions are pinned here, in configuration, which the data directory a
     * carrier lives in cannot change. An unversioned key.id with no list would accept whatever version Key Vault
     * holds, an imported one included, and is refused.
     */
    private static Set<String> acceptedVersions(KeyVaultKeyId keyId, String listed) {
        Set<String> out = new java.util.HashSet<>();
        if (keyId.versioned()) {
            out.add(keyId.version().toLowerCase(Locale.ROOT));
        }
        if (listed != null) {
            for (String v : listed.split(",", -1)) {
                String version = v.trim().toLowerCase(Locale.ROOT);
                if (!KeyVaultKeyId.VERSION.matcher(version).matches()) {
                    throw new ConfigException(PREFIX + KEY_VERSIONS + " must be a comma-separated list of Key Vault"
                            + " key versions (32 hex digits each), was '" + listed + "'");
                }
                out.add(version);
            }
        }
        if (out.isEmpty()) {
            throw new ConfigException(PREFIX + KEY_ID + " names no key version and " + PREFIX + KEY_VERSIONS
                    + " is unset: list the versions of " + keyId + " that a carrier may name (every version in use;"
                    + " after a rotation, add the new one), or name one version in " + PREFIX + KEY_ID + ". Accepting"
                    + " any version would let anyone allowed to import a version into the key mint carriers this node"
                    + " adopts");
        }
        return out;
    }

    /**
     * Why the provider will not talk to {@code endpoint} under the JVM's JDK HttpClient switches, or {@code null}.
     * Header logging prints every request header unredacted, the bearer token included, so it is refused for any
     * endpoint that is not loopback. Hostname verification is pinned on in the provider's own clients
     * ({@code ProviderHttpClient}), so the switch cannot weaken them; the provider still refuses to run custody in a
     * JVM configured that way, as a second line should a future JDK stop honouring the pin.
     */
    static String jdkSwitchRefusal(boolean hostnameOff, boolean secretLogging, boolean tlsDump, String endpoint,
                                   boolean loopback) {
        if (loopback) {
            return null;
        }
        if (secretLogging) {
            return "the JVM runs with -D" + JdkHttpClientSwitches.LOG + " naming a category (headers, all, content or"
                    + " frames), or -D" + JdkHttpClientSwitches.HPACK_LOG + "=NORMAL or EXTRA, which makes the JDK"
                    + " print every request header unredacted: the bearer token for " + endpoint + " would reach the"
                    + " log. Refusing to build the Azure Key Vault provider; restrict " + JdkHttpClientSwitches.LOG
                    + " to errors,requests and remove " + JdkHttpClientSwitches.HPACK_LOG + " (they are accepted only"
                    + " when every endpoint is a literal loopback host, as with an emulator)";
        }
        if (tlsDump) {
            return "the JVM runs with -D" + JdkHttpClientSwitches.TLS_DEBUG + " set empty or naming all or plaintext,"
                    + " which makes JSSE hex-dump the plaintext of every TLS record: the bearer token and the wrapped"
                    + " key material for " + endpoint + " would reach the log. Refusing to build the Azure Key Vault"
                    + " provider; use ssl:handshake to debug TLS (a dump is accepted only when every endpoint is a"
                    + " literal loopback host, as with an emulator)";
        }
        if (hostnameOff) {
            return "the JVM runs with -D" + JdkHttpClientSwitches.DISABLE_HOSTNAME_VERIFICATION + ", which turns off"
                    + " TLS hostname verification for every JDK HttpClient that does not pin it. The provider pins it"
                    + " for " + endpoint + ", but refuses to run key custody in a JVM configured to accept impostors;"
                    + " remove the property (it is accepted only when every endpoint is a literal loopback host, as"
                    + " with an emulator)";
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
                    + " Key Vault and Entra ID stays end to end)");
        }
        return uri;
    }

    private static Optional<String> optional(ConfigSource cfg, String suffix) {
        return cfg.getString(PREFIX + suffix).map(String::trim).filter(s -> !s.isEmpty());
    }

    private static String require(ConfigSource cfg, String suffix) {
        return optional(cfg, suffix)
                .orElseThrow(() -> new ConfigException("missing required config " + PREFIX + suffix));
    }
}
