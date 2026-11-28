package io.configd.common.config;

import java.util.Map;

/**
 * Test-jar bridge to the package-private {@link EnvConfigSource#EnvConfigSource(Map)} constructor, so a
 * module outside {@code io.configd.common.config} can prove its keys are reachable from the environment by
 * feeding the real env-name mapping an explicit map instead of the live process environment.
 */
public final class EnvShapedConfig {

    private EnvShapedConfig() {
    }

    /** A {@link ConfigSource} built exactly as the server builds its env layer, from {@code env}. */
    public static ConfigSource fromEnv(Map<String, String> env) {
        return new EnvConfigSource(env);
    }
}
