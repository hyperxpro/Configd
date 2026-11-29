package io.configd.kms.azure;

import io.configd.common.kms.JdkHttpClientSwitches;

import java.util.List;
import java.util.Map;

/** JDK HttpClient switch sources with fixed values, so tests never set the real, read-once properties. */
record FixedSwitches(List<String> launch, Map<String, String> live, Map<String, String> net)
        implements JdkHttpClientSwitches.Sources {

    static FixedSwitches none() {
        return new FixedSwitches(List.of(), Map.of(), Map.of());
    }

    static FixedSwitches live(String name, String value) {
        return new FixedSwitches(List.of(), Map.of(name, value), Map.of());
    }

    static FixedSwitches launchedWith(String arg) {
        return new FixedSwitches(List.of(arg), Map.of(), Map.of());
    }

    @Override
    public String liveProperty(String name) {
        return live.get(name);
    }

    @Override
    public List<String> launchArguments() {
        return launch;
    }

    @Override
    public String netProperty(String name) {
        return net.get(name);
    }
}
