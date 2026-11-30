package io.configd.kms.vault;

import io.configd.common.config.ConfigException;
import io.configd.common.kms.JdkHttpClientSwitches;
import io.configd.common.kms.KmsBootContext;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * From the independent review (round 2, PLAUSIBLE), inverted once fixed. Besides
 * {@code jdk.httpclient.HttpClient.log} ({@link JdkHttpClientSwitches#LOG}) the JDK has a SECOND, independent
 * header-trace switch that prints request header names AND values for HTTP/2 connections:
 * {@code -Djdk.internal.httpclient.hpack.log.level=NORMAL} (or {@code EXTRA}). It makes
 * {@code jdk.internal.net.http.hpack.Encoder#header} log {@code encoding ('<name>', '<value>', sensitive: ...)} and,
 * because the HPACK logger's effective errLevel is DEBUG, the message is printed directly to {@code System.err}
 * even without {@code jdk.internal.httpclient.hpack.debug} being set.
 *
 * <p>Unpinned, {@link VaultTransitClient}'s {@code java.net.http.HttpClient} would default to HTTP/2 and negotiate h2
 * with any Vault that offers it, so the switch would print the {@code X-Vault-Token} to stderr. Both halves are now
 * closed: the client is pinned to HTTP/1.1 ({@code VaultConfigTest}), and the guard counts the HPACK trace as header
 * logging, so the provider refuses to build under it for a non-loopback Vault, exactly as it refuses
 * {@code jdk.httpclient.HttpClient.log=headers}.
 */
class VaultHpackHeaderLoggingTest {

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
    void theSwitchGuardCoversTheHttp2HpackHeaderTraceProperty() {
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

        // 1. The guard that drives the refusal sees the HTTP/2 header-trace property.
        assertTrue(JdkHttpClientSwitches.secretLoggingEnabled(withHpack),
                "secretLoggingEnabled must consider the HPACK property");

        // 2. Consequently the Vault Transit provider refuses to build with the HTTP/2 header-trace switch in force,
        //    for an https non-loopback Vault, as it refuses HttpClient.log=headers.
        String msg = assertThrows(ConfigException.class,
                () -> VaultConfig.parse(new MapConfig(minimal()), CTX, withHpack)).getMessage();
        assertTrue(msg.contains(HPACK) && msg.contains("X-Vault-Token"), msg);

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
