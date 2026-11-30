package io.configd.common.kms;

import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManagerFactory;

/**
 * JVM-wide JDK switches that weaken, or print the traffic of, every HTTP client in the process, and the TLS settings a
 * KMS provider pins so they cannot weaken its own clients. Shared by the KMS providers.
 *
 * <ul>
 *   <li>{@value #DISABLE_HOSTNAME_VERIFICATION}: no TLS hostname verification in {@code java.net.http};</li>
 *   <li>{@value #LOG} and {@value #HPACK_LOG}: {@code java.net.http} prints request headers (HTTP/1.1 and HTTP/2),
 *       bearer tokens included;</li>
 *   <li>{@value #TLS_DEBUG}: JSSE hex-dumps every TLS record's plaintext, for every TLS client in the JVM;</li>
 *   <li>{@value #CAPTURE_RULES}: {@code HttpURLConnection} copies the plaintext of matching exchanges, https
 *       included, to files.</li>
 * </ul>
 *
 * <h2>Read once by the JDK</h2>
 * Each is read by the JDK once, at class initialisation ({@code jdk.internal.net.http.common.Utils} and {@code Log},
 * {@code hpack.HPACK}, {@code sun.security.ssl.SSLLogger}, {@code sun.net.www.http.HttpCapture}): from the system
 * property, and for the {@code java.net.http} switches and the capture rules also from the JDK's
 * {@code conf/net.properties}. A check of the live property alone is therefore unsound: set, use a client, clear,
 * and the switch stays on while the property reads unset. {@link #values} reports what any of the places the JDK
 * honours says, including the {@code -D} arguments the JVM was launched with, so a value that was on at launch and
 * cleared later still counts. A value set programmatically and cleared before this check runs cannot be seen without
 * reflection into the JDK; for hostname verification that residual does not matter, because
 * {@link #verifyingHostnames} pins verification on regardless of the switch.
 */
public final class JdkHttpClientSwitches {

    public static final String DISABLE_HOSTNAME_VERIFICATION = "jdk.internal.httpclient.disableHostnameVerification";
    public static final String LOG = "jdk.httpclient.HttpClient.log";
    /** HTTP/2 header (de)compression trace; {@code NORMAL} or {@code EXTRA} prints every header name and value. */
    public static final String HPACK_LOG = "jdk.internal.httpclient.hpack.log.level";
    public static final String TLS_DEBUG = "javax.net.debug";
    public static final String CAPTURE_RULES = "sun.net.http.captureRules";

    /** Where the JDK reads a switch from; the real process in production, fixed values in tests. */
    public interface Sources {
        String liveProperty(String name);

        /** The JVM's launch arguments, as {@code RuntimeMXBean.getInputArguments()} reports them. */
        List<String> launchArguments();

        /** {@code ${java.home}/conf/net.properties}, which the JDK consults when the property is unset. */
        String netProperty(String name);
    }

    private JdkHttpClientSwitches() {
    }

    public static Sources process() {
        return new Sources() {
            private Properties net;

            @Override
            public String liveProperty(String name) {
                return System.getProperty(name);
            }

            @Override
            public List<String> launchArguments() {
                try {
                    return ManagementFactory.getRuntimeMXBean().getInputArguments();
                } catch (RuntimeException | LinkageError e) {
                    return List.of();
                }
            }

            @Override
            public String netProperty(String name) {
                if (net == null) {
                    Properties p = new Properties();
                    Path file = Path.of(System.getProperty("java.home"), "conf", "net.properties");
                    try (InputStream in = Files.newInputStream(file)) {
                        p.load(in);
                    } catch (IOException | RuntimeException e) {
                        // no file: the JDK sees nothing there either
                    }
                    net = p;
                }
                return net.getProperty(name);
            }
        };
    }

    /**
     * Every value {@code name} has in any place the JDK reads a {@code java.net.http} switch or the capture rules
     * from (launch arguments, live property, {@code net.properties}); {@code -Dname} alone counts as "".
     */
    public static List<String> values(String name, Sources s) {
        List<String> out = systemPropertyValues(name, s);
        String net = s.netProperty(name);
        if (net != null) {
            out.add(net);
        }
        return out;
    }

    /** As {@link #values}, for a switch the JDK reads only as a system property ({@value #TLS_DEBUG}, HPACK). */
    public static List<String> systemPropertyValues(String name, Sources s) {
        List<String> out = new ArrayList<>();
        String prefix = "-D" + name;
        for (String arg : s.launchArguments()) {
            if (arg.equals(prefix)) {
                out.add("");
            } else if (arg.startsWith(prefix + "=")) {
                out.add(arg.substring(prefix.length() + 1));
            }
        }
        String live = s.liveProperty(name);
        if (live != null) {
            out.add(live);
        }
        return out;
    }

    /** As the JDK reads it: set and empty, or {@code true} in any case. */
    public static boolean hostnameVerificationDisabled(Sources s) {
        for (String v : values(DISABLE_HOSTNAME_VERIFICATION, s)) {
            if (v.isEmpty() || Boolean.parseBoolean(v.trim())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether {@code java.net.http} prints request headers: {@value #LOG} names a category that prints headers or
     * bodies ({@code headers}, which prints every HTTP/1.1 request header unredacted, {@code Authorization} and
     * {@code X-Vault-Token} included; {@code all}; and conservatively {@code content} and {@code frames}), or
     * {@value #HPACK_LOG} is {@code NORMAL} or {@code EXTRA}, which prints every HTTP/2 header as it is encoded
     * ({@code hpack.Encoder}). {@code errors}, {@code requests}, {@code ssl}, {@code trace} and {@code channel}
     * print neither.
     */
    public static boolean secretLoggingEnabled(Sources s) {
        for (String v : values(LOG, s)) {
            if (logValueExposesSecrets(v)) {
                return true;
            }
        }
        for (String v : systemPropertyValues(HPACK_LOG, s)) {
            String level = v.trim().toUpperCase(Locale.ROOT);
            if (level.equals("NORMAL") || level.equals("EXTRA")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether JSSE hex-dumps TLS record plaintext ({@code sun.security.ssl.SSLCipher}, "Plaintext before ENCRYPTION"
     * / "after DECRYPTION"): {@value #TLS_DEBUG} set empty (every check point on, routed to the
     * {@code javax.net.ssl} System.Logger), or containing {@code all} or {@code plaintext}, as
     * {@code SSLLogger.hasOption} matches them (case-insensitive substrings). {@code ssl}, {@code handshake},
     * {@code record} alone and {@code packet} (records after encryption) print no plaintext.
     */
    public static boolean tlsPlaintextDumpEnabled(Sources s) {
        for (String v : systemPropertyValues(TLS_DEBUG, s)) {
            String p = v.toLowerCase(Locale.ROOT);
            if (p.isEmpty() || p.contains("all") || p.contains("plaintext")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether {@code HttpURLConnection} captures traffic to files: {@value #CAPTURE_RULES} names a rules file
     * ({@code sun.net.www.http.HttpCapture}). The capture wraps the connection's streams above TLS, so an https
     * exchange is copied in plaintext, request headers included.
     */
    public static boolean urlConnectionCaptureEnabled(Sources s) {
        for (String v : values(CAPTURE_RULES, s)) {
            if (!v.isEmpty()) {
                return true;
            }
        }
        return false;
    }

    public static boolean logValueExposesSecrets(String value) {
        if (value == null) {
            return false;
        }
        for (String token : value.split(",")) {
            String category = token.trim().toLowerCase(Locale.ROOT);
            int colon = category.indexOf(':');
            if (colon >= 0) {
                category = category.substring(0, colon);
            }
            if (category.equals("headers") || category.equals("content") || category.equals("frames")
                    || category.equals("all")) {
                return true;
            }
        }
        return false;
    }

    /**
     * A TLS context over the JDK's default trust anchors, built fresh: {@code javax.net.ssl.trustStore} and the
     * JDK's {@code cacerts} still apply, but a context some other code installed with {@code SSLContext.setDefault}
     * (a trust-all one, say) does not.
     */
    public static SSLContext jdkDefaultTrust() throws GeneralSecurityException {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance("PKIX");
        tmf.init((KeyStore) null);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    /**
     * {@code ctx}'s default parameters with RFC 2818 hostname verification set. The JDK HttpClient copies the
     * client's parameters into every connection and only ADDS hostname verification when
     * {@value #DISABLE_HOSTNAME_VERIFICATION} is off ({@code AbstractAsyncSSLConnection.createSSLParameters}), so a
     * client built with these parameters verifies hostnames whatever that switch says.
     */
    public static SSLParameters verifyingHostnames(SSLContext ctx) {
        SSLParameters p = ctx.getDefaultSSLParameters();
        p.setEndpointIdentificationAlgorithm("HTTPS");
        return p;
    }
}
