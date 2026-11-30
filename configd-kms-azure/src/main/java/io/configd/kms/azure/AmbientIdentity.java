package io.configd.kms.azure;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * Where the credential chain's identity settings and token endpoints come from, read and validated here before
 * the SDK sees them, so every endpoint a token request (and with workload identity, the federated assertion) is
 * sent to gets the same checks as a configured one.
 *
 * <h2>Workload identity</h2>
 * {@code AZURE_FEDERATED_TOKEN_FILE}, {@code AZURE_CLIENT_ID}, {@code AZURE_TENANT_ID} and
 * {@code AZURE_AUTHORITY_HOST}, looked up as azure-core's {@code Configuration} does (system property, then
 * environment variable), then handed to the credential explicitly. The authority host must be https;
 * {@code AZURE_REGIONAL_AUTHORITY_NAME}, which azure-identity reads from the process regardless of the configuration
 * a credential is given and which re-points the token request at a regional host, is refused.
 *
 * <h2>Managed identity</h2>
 * msal4j picks the managed-identity source from environment variables only (msal4j 1.26
 * {@code ManagedIdentityClient}): {@code IDENTITY_ENDPOINT} with {@code IDENTITY_HEADER} (App Service; with
 * {@code IDENTITY_SERVER_THUMBPRINT}, Service Fabric), else {@code MSI_ENDPOINT} (Cloud Shell), else
 * {@code IDENTITY_ENDPOINT} with {@code IMDS_ENDPOINT} (Arc), else IMDS at {@code AZURE_POD_IDENTITY_AUTHORITY_HOST}
 * or {@code http://169.254.169.254}. The same order is mirrored here. Plain http is accepted to a literal loopback
 * host and to the IMDS link-local address, the platform's own transports; anywhere else it needs
 * {@code allow.insecure.http}. Service Fabric is refused: msal4j sends its token request on a private HTTP client
 * that honours the JVM proxy settings and cannot be aborted at the deadline.
 */
final class AmbientIdentity {

    static final String FEDERATED_TOKEN_FILE = "AZURE_FEDERATED_TOKEN_FILE";
    static final String CLIENT_ID = "AZURE_CLIENT_ID";
    static final String TENANT_ID = "AZURE_TENANT_ID";
    static final String AUTHORITY_HOST = "AZURE_AUTHORITY_HOST";
    static final String REGIONAL_AUTHORITY = "AZURE_REGIONAL_AUTHORITY_NAME";
    static final String IDENTITY_ENDPOINT = "IDENTITY_ENDPOINT";
    static final String IDENTITY_HEADER = "IDENTITY_HEADER";
    static final String IDENTITY_SERVER_THUMBPRINT = "IDENTITY_SERVER_THUMBPRINT";
    static final String MSI_ENDPOINT = "MSI_ENDPOINT";
    static final String IMDS_ENDPOINT = "IMDS_ENDPOINT";
    static final String POD_IDENTITY_AUTHORITY_HOST = "AZURE_POD_IDENTITY_AUTHORITY_HOST";

    static final String DEFAULT_AUTHORITY_HOST = "https://login.microsoftonline.com/";
    static final String DEFAULT_IMDS = "http://169.254.169.254";
    private static final String IMDS_ADDRESS = "169.254.169.254";
    /** A tenant GUID or a domain name; azure-identity rejects anything outside this alphabet too. */
    private static final Pattern TENANT = Pattern.compile("[0-9A-Za-z.-]{1,256}");
    private static final Pattern IPV4_LOOPBACK = Pattern.compile("127\\.[0-9]{1,3}\\.[0-9]{1,3}\\.[0-9]{1,3}");

    private static final Logger LOG = Logger.getLogger(AmbientIdentity.class.getName());

    /** Where the settings are read from: the real process in production, fixed maps in tests. */
    interface Surroundings {
        String environmentVariable(String name);

        String systemProperty(String name);
    }

    static Surroundings process() {
        return new Surroundings() {
            @Override
            public String environmentVariable(String name) {
                return System.getenv(name);
            }

            @Override
            public String systemProperty(String name) {
                return System.getProperty(name);
            }
        };
    }

    /** Workload-identity settings, all validated; {@code origin} names where the authority host came from. */
    record WorkloadIdentity(String tenantId, String clientId, String tokenFile, String authorityHost, String origin) {
    }

    /** The managed-identity source msal4j will use, and the endpoint it will send the token request to. */
    record ManagedIdentity(String source, URI endpoint, String origin, String clientId) {
    }

    record Resolved(WorkloadIdentity workloadIdentity, ManagedIdentity managedIdentity) {
    }

    private AmbientIdentity() {
    }

    /** @throws AzureKeyVaultException if a setting that applies fails validation (fail closed) */
    static Resolved resolve(AzureKeyVaultConfig cfg, Surroundings env) {
        return new Resolved(workloadIdentity(cfg, env), managedIdentity(cfg, env));
    }

    private static WorkloadIdentity workloadIdentity(AzureKeyVaultConfig cfg, Surroundings env) {
        String tokenFile = setting(env, FEDERATED_TOKEN_FILE);
        if (tokenFile == null) {
            return null;
        }
        String tenant = setting(env, TENANT_ID);
        String client = setting(env, CLIENT_ID);
        if (tenant == null || client == null) {
            throw new AzureKeyVaultException("workload identity is half configured: " + FEDERATED_TOKEN_FILE
                    + " is set but " + (tenant == null ? TENANT_ID : CLIENT_ID) + " is not (the provider will not fall"
                    + " through to another identity when this one is plainly intended)");
        }
        if (!TENANT.matcher(tenant).matches()) {
            throw new AzureKeyVaultException(TENANT_ID + " is not a tenant id or domain");
        }
        if (!AzureKeyVaultConfig.CLIENT_ID.matcher(client).matches()) {
            throw new AzureKeyVaultException(CLIENT_ID + " is not an application (client) id");
        }
        if (setting(env, REGIONAL_AUTHORITY) != null) {
            throw new AzureKeyVaultException(REGIONAL_AUTHORITY + " is set: it re-points the workload-identity token"
                    + " request at a regional Entra ID host, which this provider does not support; unset it");
        }
        String origin = origin(env, AUTHORITY_HOST);
        String authority = setting(env, AUTHORITY_HOST);
        if (authority == null) {
            authority = DEFAULT_AUTHORITY_HOST;
            origin = "the Azure public cloud default";
        }
        String problem = authorityProblem(authority);
        if (problem != null) {
            throw new AzureKeyVaultException("the Entra ID authority host from " + origin + " " + problem);
        }
        String refusal = AzureKeyVaultConfig.jdkSwitchRefusal(cfg.jdkHostnameVerificationOff(),
                cfg.jdkSecretLogging(), cfg.jdkTlsPlaintextDump(), "the Entra ID authority host from " + origin,
                isLoopbackHost(URI.create(authority.trim()).getHost()));
        if (refusal != null) {
            throw new AzureKeyVaultException(refusal);
        }
        return new WorkloadIdentity(tenant, client, tokenFile, authority, origin);
    }

    private static ManagedIdentity managedIdentity(AzureKeyVaultConfig cfg, Surroundings env) {
        String clientId = cfg.managedIdentityClientId();
        if (clientId == null) {
            clientId = setting(env, CLIENT_ID);
            if (clientId != null && !AzureKeyVaultConfig.CLIENT_ID.matcher(clientId).matches()) {
                throw new AzureKeyVaultException(CLIENT_ID + " is not a managed identity client id");
            }
        }
        String identityEndpoint = variable(env, IDENTITY_ENDPOINT);
        String source;
        String endpoint;
        String origin;
        if (identityEndpoint != null && variable(env, IDENTITY_HEADER) != null) {
            if (variable(env, IDENTITY_SERVER_THUMBPRINT) != null) {
                throw new AzureKeyVaultException("the managed identity is Service Fabric's (" + IDENTITY_ENDPOINT + ", "
                        + IDENTITY_HEADER + " and " + IDENTITY_SERVER_THUMBPRINT + " are set), which this provider does"
                        + " not support: msal4j sends that token request on its own HTTP client, outside the"
                        + " provider's proxy and deadline controls");
            }
            source = "App Service";
            endpoint = identityEndpoint;
            origin = "environment variable " + IDENTITY_ENDPOINT;
        } else if (variable(env, MSI_ENDPOINT) != null) {
            source = "Cloud Shell";
            endpoint = variable(env, MSI_ENDPOINT);
            origin = "environment variable " + MSI_ENDPOINT;
        } else if (identityEndpoint != null && variable(env, IMDS_ENDPOINT) != null) {
            source = "Azure Arc";
            String imds = variable(env, IMDS_ENDPOINT);
            String imdsProblem = endpointProblem(imds, cfg.allowInsecureHttp());
            if (imdsProblem != null) {
                throw new AzureKeyVaultException("the managed-identity endpoint from environment variable "
                        + IMDS_ENDPOINT + " " + imdsProblem);
            }
            endpoint = identityEndpoint;
            origin = "environment variable " + IDENTITY_ENDPOINT;
        } else if (variable(env, POD_IDENTITY_AUTHORITY_HOST) != null) {
            source = "IMDS";
            endpoint = variable(env, POD_IDENTITY_AUTHORITY_HOST);
            origin = "environment variable " + POD_IDENTITY_AUTHORITY_HOST;
        } else {
            source = "IMDS";
            endpoint = DEFAULT_IMDS;
            origin = "the IMDS default";
        }
        String problem = endpointProblem(endpoint, cfg.allowInsecureHttp());
        if (problem != null) {
            throw new AzureKeyVaultException("the " + source + " managed-identity endpoint from " + origin + " "
                    + problem);
        }
        URI uri = URI.create(endpoint.trim());
        // Hostname verification and the TLS plaintext dump only matter over TLS; header logging prints the identity
        // header over either.
        boolean https = "https".equalsIgnoreCase(uri.getScheme());
        String refusal = AzureKeyVaultConfig.jdkSwitchRefusal(cfg.jdkHostnameVerificationOff() && https,
                cfg.jdkSecretLogging(), cfg.jdkTlsPlaintextDump() && https,
                "the " + source + " managed-identity endpoint from " + origin, isLoopbackHost(uri.getHost()));
        if (refusal != null) {
            throw new AzureKeyVaultException(refusal);
        }
        if ("http".equalsIgnoreCase(uri.getScheme()) && !isLoopbackHost(uri.getHost())
                && !IMDS_ADDRESS.equals(uri.getHost())) {
            LOG.log(Level.WARNING, "INSECURE: " + AzureKeyVaultConfig.PREFIX + AzureKeyVaultConfig.ALLOW_INSECURE_HTTP
                    + "=true - the Azure Key Vault provider will fetch its access token over plain HTTP from "
                    + AzureKeyVaultConfig.origin(uri) + " (from " + origin + "). Anyone on that network path can read"
                    + " it. Never use this outside a test environment.");
        }
        return new ManagedIdentity(source, uri, origin, clientId);
    }

    /**
     * Why {@code raw} cannot be a token endpoint, or {@code null} if it can. Never quotes the value: a URL is where
     * tokens and passwords get pasted.
     */
    static String endpointProblem(String raw, boolean allowInsecureHttp) {
        URI uri;
        try {
            uri = new URI(raw.trim());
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
        if (scheme.equals("http") && !isLoopbackHost(uri.getHost()) && !IMDS_ADDRESS.equals(uri.getHost())
                && !allowInsecureHttp) {
            return "is plain http:// to a host that is neither loopback nor the IMDS address: the response carries an"
                    + " access token for Key Vault. Use https://, or set " + AzureKeyVaultConfig.PREFIX
                    + AzureKeyVaultConfig.ALLOW_INSECURE_HTTP + "=true for an emulator on a trusted network";
        }
        return null;
    }

    private static String authorityProblem(String raw) {
        URI uri;
        try {
            uri = new URI(raw.trim());
        } catch (URISyntaxException e) {
            return "is not a valid URI";
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            return "must be https://: the token request carries the workload identity's federated assertion";
        }
        String path = uri.getRawPath();
        if (uri.getRawUserInfo() != null || uri.getHost() == null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || (path != null && !path.isEmpty() && !path.equals("/"))) {
            return "must be https://host[:port]/ with no user-info, path, query or fragment";
        }
        return null;
    }

    /** Literal loopback only: no DNS here. */
    static boolean isLoopbackHost(String host) {
        if (host == null) {
            return false;
        }
        String h = host.toLowerCase(Locale.ROOT);
        return h.equals("localhost") || h.equals("[::1]") || h.equals("::1") || IPV4_LOOPBACK.matcher(h).matches();
    }

    /** azure-core's lookup order: system property, then environment variable. Blank counts as unset. */
    private static String setting(Surroundings env, String name) {
        String v = env.systemProperty(name);
        if (v == null || v.isBlank()) {
            v = env.environmentVariable(name);
        }
        return v == null || v.isBlank() ? null : v.trim();
    }

    private static String origin(Surroundings env, String name) {
        String v = env.systemProperty(name);
        return v != null && !v.isBlank() ? "system property " + name : "environment variable " + name;
    }

    /** msal4j reads these from the environment only. */
    private static String variable(Surroundings env, String name) {
        String v = env.environmentVariable(name);
        return v == null || v.isBlank() ? null : v;
    }
}
