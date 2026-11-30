package io.configd.kms.vault;

import io.configd.common.config.ConfigException;
import io.configd.common.kms.JdkHttpClientSwitches;
import io.configd.common.kms.KmsBootContext;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Independent review PoC (PLAUSIBLE). The JVM-wide header-logging refusal only considers
 * {@code jdk.httpclient.HttpClient.log} ({@link JdkHttpClientSwitches#LOG}). The JDK has a SECOND, independent
 * header-trace switch that prints request header names AND values for HTTP/2 connections:
 * {@code -Djdk.internal.httpclient.hpack.log.level=NORMAL} (or {@code EXTRA}). It makes
 * {@code jdk.internal.net.http.hpack.Encoder#header} log {@code encoding ('<name>', '<value>', sensitive: ...)} and,
 * because the HPACK logger's effective errLevel is DEBUG, the message is printed directly to {@code System.err}
 * even without {@code jdk.internal.httpclient.hpack.debug} being set.
 *
 * <p>{@link VaultTransitClient} builds its {@code java.net.http.HttpClient} without pinning the HTTP version, so it
 * defaults to HTTP/2 and negotiates h2 with any Vault that offers it. Over h2 the {@code X-Vault-Token} header is
 * HPACK-encoded, so the switch would print it to stderr. The provider does NOT refuse to build under this switch:
 * this test shows the guard never looks at the property, and that config parsing succeeds with it set, where it
 * would refuse {@code jdk.httpclient.HttpClient.log=headers}.
 *
 * <p>Not proven end to end here: an in-process HTTP/2 Vault to capture the stderr line (com.sun HttpsServer is
 * HTTP/1.1 only). The Encoder log site and the DebugLogger errLevel wiring are cited in the report from the JDK
 * source.
 */
class VaultHpackHeaderLoggingGapTest {

    private static final KmsBootContext CTX = new KmsBootContext("node-A");
    private static final String HPACK = "jdk.internal.httpclient.hpack.log.level";

    private static Map<String, String> minimal() {
        return new java.util.HashMap<>(Map.of(
                "configd.kms.vault.address", "https://vault.internal:8200/",
                "configd.kms.vault.transit.key.name", "configd-root-kek",
                "configd.kms.vault.auth.approle.role.id", "role-abc",
                "configd.kms.vault.auth.approle.secret.id", "secret-xyz"));
    }

    @Test
    void theSwitchGuardDoesNotCoverTheHttp2HpackHeaderTraceProperty() {
        JdkHttpClientSwitches.Sources withHpack = new JdkHttpClientSwitches.Sources() {
            @Override
            public String liveProperty(String name) {
                return null;
            }

            @Override
            public List<String> launchArguments() {
                return List.of("-D" + HPACK + "=NORMAL");
            }

            @Override
            public String netProperty(String name) {
                return null;
            }
        };

        // 1. The guard that drives the refusal only knows jdk.httpclient.HttpClient.log; the HTTP/2 header-trace
        //    property is invisible to it.
        assertFalse(JdkHttpClientSwitches.secretLoggingEnabled(withHpack),
                "secretLoggingEnabled unexpectedly considered the HPACK property");

        // 2. Consequently the Vault Transit provider builds happily with the HTTP/2 header-trace switch in force,
        //    for an https non-loopback Vault, even though its JDK client defaults to HTTP/2 and would HPACK-log the
        //    X-Vault-Token to stderr. (Contrast: HttpClient.log=headers is refused for the same config.)
        VaultConfig.parse(new MapConfig(minimal()), CTX, withHpack); // does not throw -> the gap

        // Control: the covered property IS refused for the same (non-loopback https) config.
        JdkHttpClientSwitches.Sources withHttpClientLog = new JdkHttpClientSwitches.Sources() {
            @Override
            public String liveProperty(String name) {
                return null;
            }

            @Override
            public List<String> launchArguments() {
                return List.of("-D" + JdkHttpClientSwitches.LOG + "=headers");
            }

            @Override
            public String netProperty(String name) {
                return null;
            }
        };
        org.junit.jupiter.api.Assertions.assertThrows(ConfigException.class,
                () -> VaultConfig.parse(new MapConfig(minimal()), CTX, withHttpClientLog));
    }
}
