package io.configd.common.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A security opt-IN flag ({@code configd.raft.encryption.enabled} and its siblings read through
 * {@code anyLayerTrue}) that an operator believes is set never reads as "off" without an error: surrounding
 * whitespace is ignored, an unparseable value is a {@link ConfigException}, and the env mapping does not
 * depend on the JVM's default locale. For an opt-in, a silent false is the insecure answer.
 */
class SecurityFlagsFailClosedTest {

    private static final String KEY = "configd.raft.encryption.enabled";

    private static ConfigSource single(String value) {
        Map<String, String> m = value == null ? Map.of() : Map.of(KEY, value);
        return new ConfigSource() {
            @Override
            public Optional<String> getString(String key) {
                return Optional.ofNullable(m.get(key));
            }

            @Override
            public Set<String> keysWithPrefix(String prefix) {
                return Set.of();
            }
        };
    }

    /** A trailing newline (a Kubernetes {@code value: |} block scalar) or a stray space keeps the flag ON. */
    @ParameterizedTest
    @ValueSource(strings = {"true\n", " true", "true ", "TRUE", "\ttrue\r\n"})
    void surroundingWhitespaceAndCaseDoNotTurnTheFlagOff(String value) {
        assertTrue(single(value).anyLayerTrue(KEY), "'" + value.replace("\n", "\\n") + "' must read as true");
    }

    /** A common boolean spelling that is not true/false refuses the boot rather than reading as off. */
    @ParameterizedTest
    @ValueSource(strings = {"yes", "1", "on", "enabled", "ture", "true true"})
    void anUnparseableValueIsAConfigExceptionNotASilentFalse(String value) {
        assertThrows(ConfigException.class, () -> single(value).anyLayerTrue(KEY));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "\n"})
    void blankStillMeansUnset(String value) {
        assertFalse(single(value).anyLayerTrue(KEY));
        assertFalse(single(null).anyLayerTrue(KEY));
    }

    /** The OR across layers keeps each layer strict: a garbage layer is not skipped as "not true". */
    @Test
    void layeringDoesNotHideAnUnparseableLayer() {
        assertThrows(ConfigException.class, () -> LayeredConfigSource.of(single("false"), single("yes")).anyLayerTrue(KEY));
        assertTrue(LayeredConfigSource.of(single("false"), single(" true\n")).anyLayerTrue(KEY));
        assertFalse(LayeredConfigSource.of(single("false"), single("")).anyLayerTrue(KEY));
    }

    /**
     * The systematic env mapping must not lowercase with the JVM default locale: under tr/az (user.language from
     * LANG=tr_TR.UTF-8) 'I' lowercases to dotless U+0131, so CONFIGD_RAFT_ENCRYPTION_ENABLED maps to
     * "confıgd.raft.encryption.enabled" and every systematic CONFIGD_* variable would be silently dropped -
     * including every CONFIGD_KMS_VAULT_* key this branch renamed precisely so that ENV would work.
     */
    @Test
    void envMappingIsIndependentOfTheDefaultLocale() {
        Locale saved = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            EnvConfigSource env = new EnvConfigSource(Map.of(
                    "CONFIGD_RAFT_ENCRYPTION_ENABLED", "true",
                    "CONFIGD_KMS_VAULT_ADDRESS", "https://vault.internal:8200"));
            assertEquals("true", env.getString("configd.raft.encryption.enabled").orElse(null),
                    "CONFIGD_RAFT_ENCRYPTION_ENABLED is dropped under a Turkish default locale");
            assertEquals("https://vault.internal:8200", env.getString("configd.kms.vault.address").orElse(null),
                    "CONFIGD_KMS_VAULT_ADDRESS is dropped under a Turkish default locale");
        } finally {
            Locale.setDefault(saved);
        }
    }
}
