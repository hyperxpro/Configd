package io.configd.raft;

import io.configd.common.NodeId;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Deterministic generator for the frozen v1 config-change fixtures replayed by
 * {@link ConfigChangeWireCompatTest}: the {@code RCFG} encoding that {@link RaftNode} writes into the
 * WAL as a membership-change command and into every snapshot as its cluster config. One simple and one
 * joint configuration, written by the production {@link RaftNode#serializeConfigChange}. The checked-in
 * bytes under {@code src/test/resources/config-change-fixtures/v1/} were produced by {@link #main} and
 * are frozen.
 */
final class FrozenConfigChangeFixtures {

    static final String RESOURCE_ROOT = "config-change-fixtures/v1";

    /** File name to the configuration it encodes. */
    static final Map<String, ClusterConfig> FIXTURES = fixtures();

    private FrozenConfigChangeFixtures() {}

    private static Map<String, ClusterConfig> fixtures() {
        Map<String, ClusterConfig> m = new LinkedHashMap<>();
        m.put("simple.bin", ClusterConfig.simple(ids(1, 2, 3)));
        // C_old = {1,2,3} -> C_new = {3,4,5}: two voters replaced in one joint step.
        m.put("joint.bin", ClusterConfig.joint(ids(1, 2, 3), ids(3, 4, 5)));
        return m;
    }

    static byte[] read(String name) {
        String resource = RESOURCE_ROOT + "/" + name;
        try (InputStream in = FrozenConfigChangeFixtures.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("frozen fixture missing from the test classpath: " + resource);
            }
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Seeds a NEW format-version directory, e.g. {@code src/test/resources/config-change-fixtures/v1}.
     * Refuses a directory that already exists: a released version's fixtures are never regenerated.
     */
    public static void main(String[] args) throws IOException {
        if (args.length != 1) {
            throw new IllegalArgumentException("usage: FrozenConfigChangeFixtures <versionDir>");
        }
        Path dir = Path.of(args[0]);
        if (Files.exists(dir)) {
            throw new IllegalStateException(dir + " already exists; frozen fixtures are never regenerated");
        }
        Files.createDirectories(dir);
        for (Map.Entry<String, ClusterConfig> e : FIXTURES.entrySet()) {
            Files.write(dir.resolve(e.getKey()), RaftNode.serializeConfigChange(e.getValue()));
        }
        System.out.println("wrote " + dir);
    }

    private static Set<NodeId> ids(int... ids) {
        NodeId[] out = new NodeId[ids.length];
        for (int i = 0; i < ids.length; i++) {
            out[i] = NodeId.of(ids[i]);
        }
        return Set.of(out);
    }
}
