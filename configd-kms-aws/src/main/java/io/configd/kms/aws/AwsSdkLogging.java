package io.configd.kms.aws;

import software.amazon.awssdk.core.SdkBytes;

import java.util.Collections;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.LogManager;
import java.util.logging.Logger;

/**
 * Switches off the loggers that write AWS credentials. At DEBUG the SDK's SigV4 signer logs the canonical request,
 * which carries the signed {@code x-amz-security-token} header: an STS session token, reusable until it expires. At
 * FINE the JDK's {@code HttpURLConnection} (the transport of the url-connection client and of the SDK's container
 * and instance-metadata credential fetches) logs every request header, the same token and the container
 * credentials {@code Authorization} token included. Turning either logger up is the ordinary way to debug an SDK
 * call, the AWS analogue of {@code -Djdk.httpclient.HttpClient.log=headers}, which the Vault and Azure providers
 * refuse to run under.
 *
 * <p>Applied per operation, so a later logging reconfiguration cannot switch them back on for the next one. The SDK
 * logs through slf4j bound to java.util.logging (both relocated in the shaded jar), so its loggers are
 * java.util.logging loggers named after its classes: the root and every logger beneath it that has a level of its
 * own are set to OFF, because a child set to ALL would otherwise override an OFF parent. The JDK logger is a
 * platform logger: it follows java.util.logging unless a custom {@code System.LoggerFinder} is installed, in which
 * case its level cannot be set from here, and an operation is refused while that backend has it enabled.
 *
 * <p>The SDK is not relocated, and the JDK logger is JVM-wide: silencing them also silences any other copy of the
 * SDK in the JVM and every other {@code HttpURLConnection} user's FINE header trace, which prints their credentials
 * too.
 */
final class AwsSdkLogging {

    static final String URL_CONNECTION_LOGGER = "sun.net.www.protocol.http.HttpURLConnection";

    /** Held strongly: java.util.logging keeps only weak references, and a collected logger forgets its level. */
    private static final Logger SDK = Logger.getLogger(sdkRoot());
    private static final Logger URL_CONNECTION = Logger.getLogger(URL_CONNECTION_LOGGER);

    private AwsSdkLogging() {
    }

    /** Idempotent. Throws when the JDK's header trace stays enabled through a logging backend this cannot set. */
    static void silence() {
        SDK.setLevel(Level.OFF);
        String prefix = SDK.getName() + ".";
        LogManager manager = LogManager.getLogManager();
        List<String> names = Collections.list(manager.getLoggerNames());
        for (String name : names) {
            if (name.startsWith(prefix)) {
                Logger child = manager.getLogger(name);
                if (child != null && child.getLevel() != null) {
                    child.setLevel(Level.OFF);
                }
            }
        }
        URL_CONNECTION.setLevel(Level.OFF);
        if (System.getLogger(URL_CONNECTION_LOGGER).isLoggable(System.Logger.Level.DEBUG)) {
            throw new AwsKmsException("the JDK's " + URL_CONNECTION_LOGGER + " logger is enabled at DEBUG/FINE through"
                    + " a logging backend other than java.util.logging; it would log every request header, the STS"
                    + " session token included. Lower that logger to INFO in the logging backend");
        }
    }

    static List<String> silencedLoggerNames() {
        return List.of(SDK.getName(), URL_CONNECTION.getName());
    }

    /** {@code software.amazon.awssdk}, derived from a class actually loaded rather than spelled out. */
    private static String sdkRoot() {
        String pkg = SdkBytes.class.getPackageName();
        String suffix = ".core";
        if (!pkg.endsWith(suffix)) {
            throw new IllegalStateException("unexpected package " + pkg + " for SdkBytes");
        }
        return pkg.substring(0, pkg.length() - suffix.length());
    }
}
