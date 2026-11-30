package io.configd.kms.azure;

import com.azure.core.util.Configuration;
import com.microsoft.aad.msal4j.ManagedIdentityApplication;

import io.configd.common.kms.SdkLoggerSilencer;

import reactor.core.publisher.Mono;

import java.util.List;

/**
 * Switches the Azure SDK's own logging off. azure-core logs an exception before throwing it, and the message of an
 * HTTP failure carries the response body: an endpoint that echoes the request would put the custody material (or
 * the bearer token) into a WARNING or ERROR log line even though the provider's own failure is clean. msal4j logs
 * endpoint URLs and token-request details at INFO.
 *
 * <p>The loggers are named after the SDK's classes, which in the shaded jar are relocated under
 * {@code io.configd.kms.azure.shaded}, so the names are derived from the classes actually loaded: this silences
 * this provider's copy and nothing else in the JVM.
 */
final class AzureSdkLogging {

    /**
     * The three roots, and every logger beneath one that has a level of its own (java.util.logging lets such a child
     * override an OFF parent, which is what a configuration line like {@code com.azure.core.level = FINE} creates).
     */
    private static final SdkLoggerSilencer SILENCER = new SdkLoggerSilencer(List.of(
            packageRoot(Configuration.class, ".core.util"),
            ManagedIdentityApplication.class.getPackageName(),
            packageRoot(Mono.class, ".core.publisher")), List.of());

    private AzureSdkLogging() {
    }

    /**
     * Idempotent; applied before and after the client's warm-up (a fresh JVM creates the SDK's loggers there, with
     * their configured levels) and on each operation's worker thread, so neither a later logging reconfiguration nor
     * a logger created since the last call can switch the SDK back on.
     */
    static void silence() {
        SILENCER.silence();
    }

    /** The SDK root first, then the identity library's and reactor's. */
    static List<String> silencedLoggerNames() {
        return SILENCER.names();
    }

    private static String packageRoot(Class<?> type, String suffix) {
        String pkg = type.getPackageName();
        if (!pkg.endsWith(suffix)) {
            throw new IllegalStateException("unexpected package " + pkg + " for " + type.getSimpleName());
        }
        return pkg.substring(0, pkg.length() - suffix.length());
    }
}
