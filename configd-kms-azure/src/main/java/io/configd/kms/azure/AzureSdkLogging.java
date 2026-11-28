package io.configd.kms.azure;

import com.azure.core.util.Configuration;
import com.microsoft.aad.msal4j.ManagedIdentityApplication;

import reactor.core.publisher.Mono;

import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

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

    /** Held strongly: java.util.logging keeps only weak references, and a collected logger forgets its level. */
    private static final List<Logger> SILENCED = List.of(
            Logger.getLogger(packageRoot(Configuration.class, ".core.util")),
            Logger.getLogger(ManagedIdentityApplication.class.getPackageName()),
            Logger.getLogger(packageRoot(Mono.class, ".core.publisher")));

    private AzureSdkLogging() {
    }

    /** Idempotent; re-applied per operation so a later logging reconfiguration cannot switch the SDK back on. */
    static void silence() {
        for (Logger l : SILENCED) {
            l.setLevel(Level.OFF);
        }
    }

    static List<String> silencedLoggerNames() {
        return SILENCED.stream().map(Logger::getName).toList();
    }

    private static String packageRoot(Class<?> type, String suffix) {
        String pkg = type.getPackageName();
        if (!pkg.endsWith(suffix)) {
            throw new IllegalStateException("unexpected package " + pkg + " for " + type.getSimpleName());
        }
        return pkg.substring(0, pkg.length() - suffix.length());
    }
}
