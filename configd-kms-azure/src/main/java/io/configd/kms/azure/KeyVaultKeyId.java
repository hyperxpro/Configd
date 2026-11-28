package io.configd.kms.azure;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * A Key Vault key identifier, {@code https://<vault>/keys/<name>[/<version>]}, in canonical form: lower-case host,
 * the default port elided, no trailing slash. Key Vault answers every key operation with the versioned identifier
 * ({@code kid}) of the key version that performed it; that is what a carrier records and what an unseal names.
 *
 * <p>Only {@code /keys/} identifiers are accepted. A {@code /secrets/} identifier would make Key Vault hand the KEK
 * itself to this process, which is exactly what a KMS custodian exists to prevent.
 */
record KeyVaultKeyId(String host, int port, String name, String version) {

    /** Key Vault object names: 1-127 alphanumerics and dashes. */
    private static final Pattern NAME = Pattern.compile("[0-9A-Za-z-]{1,127}");
    /** Key Vault versions are 32 hex digits (Lowkey Vault mints the same shape). */
    private static final Pattern VERSION = Pattern.compile("[0-9a-fA-F]{32}");
    private static final Pattern IPV4_LOOPBACK = Pattern.compile("127\\.[0-9]{1,3}\\.[0-9]{1,3}\\.[0-9]{1,3}");
    static final int MAX_CHARS = 512;

    KeyVaultKeyId {
        host = host.toLowerCase(Locale.ROOT);
        port = port == 443 ? -1 : port;
        version = version == null ? null : version.toLowerCase(Locale.ROOT);
    }

    /**
     * Parses a configured or reported identifier.
     *
     * @throws IllegalArgumentException with a message that never quotes the value: a URL is where people paste
     *                                  tokens
     */
    static KeyVaultKeyId parse(String raw) {
        if (raw == null || raw.length() > MAX_CHARS) {
            throw new IllegalArgumentException("must be at most " + MAX_CHARS + " characters");
        }
        URI uri;
        try {
            uri = new URI(raw);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("is not a valid URI");
        }
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("must not embed credentials (user-info)");
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            // azure-core's bearer-token policies refuse anything but https, so plain http could never work.
            throw new IllegalArgumentException("must be an https:// Key Vault key identifier; Key Vault requests"
                    + " carry a bearer token, which the Azure SDK never sends over plain http");
        }
        if (uri.getHost() == null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("must be https://<vault-host>[:port]/keys/<name>[/<version>] with no"
                    + " query or fragment");
        }
        String host = uri.getHost();
        if (host.toLowerCase(Locale.ROOT).contains(".managedhsm.")) {
            throw new IllegalArgumentException("names a Managed HSM, which this provider does not support: it is"
                    + " untested, because no emulator implements it");
        }
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        String[] parts = path.split("/", -1);
        if (parts.length >= 2 && parts[1].equalsIgnoreCase("secrets")) {
            throw new IllegalArgumentException("names a Key Vault secret; it must name a key (/keys/...), so that the"
                    + " key-encryption key never leaves Key Vault");
        }
        boolean shape = (parts.length == 3 || parts.length == 4) && parts[0].isEmpty() && parts[1].equals("keys")
                && NAME.matcher(parts[2]).matches() && (parts.length == 3 || VERSION.matcher(parts[3]).matches());
        if (!shape) {
            throw new IllegalArgumentException("must be https://<vault-host>[:port]/keys/<name>[/<version>], where the"
                    + " name is 1-127 letters, digits and dashes and the version is 32 hex digits");
        }
        return new KeyVaultKeyId(host, uri.getPort(), parts[2], parts.length == 4 ? parts[3] : null);
    }

    boolean versioned() {
        return version != null;
    }

    KeyVaultKeyId withVersion(String v) {
        return new KeyVaultKeyId(host, port, name, v);
    }

    /** Same vault and key, any version. Key Vault object names are case-insensitive. */
    boolean sameKey(KeyVaultKeyId other) {
        return host.equals(other.host) && port == other.port && name.equalsIgnoreCase(other.name);
    }

    /** Same vault, key and version. */
    boolean sameVersion(KeyVaultKeyId other) {
        return sameKey(other) && version != null && version.equals(other.version);
    }

    /** {@code https://host[:port]}: the vault URL, never secret. */
    String vaultUrl() {
        // URI.getHost() keeps an IPv6 literal's brackets, so host is already in URL form.
        return "https://" + host + (port < 0 ? "" : ":" + port);
    }

    /** Literal loopback only: no DNS at config parse, and a name that resolves to loopback today may not tomorrow. */
    boolean loopback() {
        String h = host.startsWith("[") ? host.substring(1, host.length() - 1) : host;
        return h.equals("localhost") || h.equals("::1") || IPV4_LOOPBACK.matcher(h).matches();
    }

    @Override
    public String toString() {
        return vaultUrl() + "/keys/" + name + (version == null ? "" : "/" + version);
    }
}
