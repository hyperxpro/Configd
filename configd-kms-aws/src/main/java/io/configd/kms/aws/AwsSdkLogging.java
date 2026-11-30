package io.configd.kms.aws;

import io.configd.common.kms.SdkLoggerSilencer;

import software.amazon.awssdk.core.SdkBytes;

import java.util.List;

/**
 * Switches off the loggers that write AWS credentials. At DEBUG the SDK's SigV4 signer logs the canonical request,
 * which carries the signed {@code x-amz-security-token} header: an STS session token, reusable until it expires. At
 * FINE the JDK's {@code HttpURLConnection} (the transport of the url-connection client and of the SDK's container
 * and instance-metadata credential fetches) logs every request header, the same token and the container
 * credentials {@code Authorization} token included. Turning either logger up is the ordinary way to debug an SDK
 * call, the AWS analogue of {@code -Djdk.httpclient.HttpClient.log=headers}, which the Vault and Azure providers
 * refuse to run under.
 *
 * <p>The SDK logs through slf4j bound to java.util.logging (both relocated in the shaded jar), so its loggers are
 * java.util.logging loggers named after its classes. {@link SdkLoggerSilencer} sets the SDK root and every logger
 * beneath it that has a level of its own to OFF, and creates the loggers known to print credentials up front, so a
 * level the logging configuration names cannot reach them when the SDK first creates them: the SigV4 signers (both
 * generations), the request logger, and the JDK logger. {@link AwsKmsClient} applies it before and after its
 * warm-up, and on each operation's worker thread before credentials are resolved and again before the request is
 * signed. The JDK logger is a platform logger: it follows java.util.logging unless a custom
 * {@code System.LoggerFinder} is installed, in which case its level cannot be set from here, and an operation is
 * refused while that backend has it enabled.
 *
 * <p>The SDK is not relocated, and the JDK logger is JVM-wide: silencing them also silences any other copy of the
 * SDK in the JVM and every other {@code HttpURLConnection} user's FINE header trace, which prints their credentials
 * too.
 */
final class AwsSdkLogging {

    static final String URL_CONNECTION_LOGGER = "sun.net.www.protocol.http.HttpURLConnection";

    private static final SdkLoggerSilencer SILENCER = new SdkLoggerSilencer(List.of(sdkRoot()), List.of(
            "software.amazon.awssdk.http.auth.aws.internal.signer.DefaultV4RequestSigner",
            "software.amazon.awssdk.http.auth.aws.internal.signer.V4RequestSigner",
            "software.amazon.awssdk.auth.signer.internal.AbstractAws4Signer",
            "software.amazon.awssdk.auth.signer.internal.BaseAws4Signer",
            "software.amazon.awssdk.request",
            URL_CONNECTION_LOGGER));

    private AwsSdkLogging() {
    }

    /** Idempotent. Throws when the JDK's header trace stays enabled through a logging backend this cannot set. */
    static void silence() {
        SILENCER.silence();
        if (System.getLogger(URL_CONNECTION_LOGGER).isLoggable(System.Logger.Level.DEBUG)) {
            throw new AwsKmsException("the JDK's " + URL_CONNECTION_LOGGER + " logger is enabled at DEBUG/FINE through"
                    + " a logging backend other than java.util.logging; it would log every request header, the STS"
                    + " session token included. Lower that logger to INFO in the logging backend");
        }
    }

    /** The SDK root first, then the loggers created up front. */
    static List<String> silencedLoggerNames() {
        return SILENCER.names();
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
