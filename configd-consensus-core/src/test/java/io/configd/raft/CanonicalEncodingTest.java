package io.configd.raft;

import io.configd.common.NodeId;
import io.configd.raft.KeyringCodec.Keyring;
import io.configd.raft.KeyringCodec.KeyringEntry;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The consensus-core encoders that write a collection into a frozen format must write it in one
 * canonical order, so the bytes depend on the logical value only: {@link RaftNode#serializeConfigChange}
 * (voter ids ascending) and {@link KeyringCodec#encodeBody} (entries by ascending term).
 * {@code ClusterConfig} stores its voters as {@code Set.copyOf}, whose iteration order is seeded per JVM,
 * so the decisive check runs the encoders in several fresh JVMs and requires identical output.
 */
class CanonicalEncodingTest {

    private static final int FORKS = 3;

    @Test
    void configChangeWritesVoterIdsAscendingWhateverTheSetOrder() {
        byte[] ascending = RaftNode.serializeConfigChange(ClusterConfig.simple(ordered(1, 2, 3, 4, 5)));
        byte[] descending = RaftNode.serializeConfigChange(ClusterConfig.simple(ordered(5, 4, 3, 2, 1)));
        byte[] immutable = RaftNode.serializeConfigChange(ClusterConfig.simple(ids(Set.of(4, 1, 5, 2, 3))));

        byte[] expected = ByteBuffer.allocate(4 + 1 + 4 + 5 * 4)
                .put("RCFG".getBytes(StandardCharsets.US_ASCII)).put((byte) 0)
                .putInt(5).putInt(1).putInt(2).putInt(3).putInt(4).putInt(5).array();
        assertArrayEquals(expected, ascending);
        assertArrayEquals(expected, descending);
        assertArrayEquals(expected, immutable);
    }

    @Test
    void jointConfigChangeSortsBothVoterSets() {
        byte[] a = RaftNode.serializeConfigChange(ClusterConfig.joint(ordered(3, 1, 2), ordered(6, 2, 4)));
        byte[] b = RaftNode.serializeConfigChange(ClusterConfig.joint(ordered(1, 2, 3), ordered(2, 4, 6)));

        byte[] expected = ByteBuffer.allocate(4 + 1 + 4 + 3 * 4 + 4 + 3 * 4)
                .put("RCFG".getBytes(StandardCharsets.US_ASCII)).put((byte) 1)
                .putInt(3).putInt(1).putInt(2).putInt(3)
                .putInt(3).putInt(2).putInt(4).putInt(6).array();
        assertArrayEquals(expected, a);
        assertArrayEquals(expected, b);
    }

    @Test
    void configChangeDecoderStillAcceptsAnyVoterOrder() {
        // A producer before canonicalisation could have written any order; those bytes must still decode.
        byte[] unsorted = ByteBuffer.allocate(4 + 1 + 4 + 3 * 4 + 4 + 2 * 4)
                .put("RCFG".getBytes(StandardCharsets.US_ASCII)).put((byte) 1)
                .putInt(3).putInt(3).putInt(1).putInt(2)
                .putInt(2).putInt(9).putInt(7).array();

        ClusterConfig decoded = RaftNode.deserializeConfigChange(unsorted);

        assertTrue(decoded.isJoint());
        assertEquals(ids(Set.of(1, 2, 3)), decoded.voters());
        assertEquals(ids(Set.of(7, 9)), decoded.newVoters());
    }

    @Test
    void keyringEntriesAreWrittenInTermOrderWhateverTheListOrder() {
        Keyring sorted = keyring(List.of(1, 2, 3));
        Keyring shuffled = keyring(List.of(3, 1, 2));

        byte[] canonical = KeyringCodec.encodeBody(sorted);
        assertArrayEquals(canonical, KeyringCodec.encodeBody(shuffled));
        assertEquals(List.of(1, 2, 3), terms(KeyringCodec.decodeBody(canonical)));
    }

    @Test
    void keyringDecoderStillAcceptsAnyEntryOrder() {
        ByteBuffer body = ByteBuffer.allocate(2 + 8 + 4 + 4 + 2 * (4 + 1 + 1 + 1 + 4 + 1));
        body.putShort((short) KeyringCodec.KEYRING_FORMAT_VERSION).putLong(7).putInt(2).putInt(2);
        for (int term : new int[]{2, 1}) {
            body.putInt(term).put(KeyringCodec.WRAP_ALG_LOCAL_GCM).put((byte) 1).put((byte) term)
                    .putInt(1).put((byte) (0x40 + term));
        }

        Keyring decoded = KeyringCodec.decodeBody(body.array());

        assertEquals(List.of(2, 1), terms(decoded), "decode keeps the order it read");
        assertEquals(2, decoded.activeTerm());
    }

    @Test
    void freshJvmsWithDifferentIterationSeedsWriteIdenticalBytes() throws Exception {
        String here = encodeAllFromSeededCollections();
        for (String forked : forkMain(ForkedEncoder.class)) {
            assertEquals(here, forked, "a JVM with its own Set.of/Set.copyOf seed wrote different bytes");
        }
    }

    /** Runs in a fresh JVM: every input passes through Set.of/Set.copyOf iteration order. */
    static final class ForkedEncoder {
        public static void main(String[] args) {
            System.out.print(encodeAllFromSeededCollections());
        }
    }

    static String encodeAllFromSeededCollections() {
        HexFormat hex = HexFormat.of();
        StringBuilder out = new StringBuilder();
        out.append("simple=").append(hex.formatHex(RaftNode.serializeConfigChange(
                ClusterConfig.simple(ids(Set.of(11, 3, 7, 1, 9, 5)))))).append('\n');
        out.append("joint=").append(hex.formatHex(RaftNode.serializeConfigChange(
                ClusterConfig.joint(ids(Set.of(1, 2, 3, 4)), ids(Set.of(3, 4, 5, 6, 7)))))).append('\n');
        out.append("keyring=").append(hex.formatHex(KeyringCodec.encodeBody(
                keyring(new ArrayList<>(Set.of(4, 2, 5, 1, 3)))))).append('\n');
        return out.toString();
    }

    private static Keyring keyring(List<Integer> termsInListOrder) {
        List<KeyringEntry> entries = new ArrayList<>();
        for (int term : termsInListOrder) {
            entries.add(new KeyringEntry(term, KeyringCodec.WRAP_ALG_LOCAL_GCM,
                    new byte[]{(byte) term}, new byte[]{(byte) (0x40 + term), (byte) 0x7f}));
        }
        return new Keyring(KeyringCodec.KEYRING_FORMAT_VERSION, 7, termsInListOrder.size(), entries);
    }

    private static List<Integer> terms(Keyring k) {
        return k.entries().stream().map(KeyringEntry::term).toList();
    }

    private static Set<NodeId> ordered(int... ids) {
        Set<NodeId> out = new LinkedHashSet<>();
        for (int id : ids) {
            out.add(NodeId.of(id));
        }
        return out;
    }

    private static Set<NodeId> ids(Set<Integer> ids) {
        Set<NodeId> out = new java.util.HashSet<>();
        for (int id : ids) {
            out.add(NodeId.of(id));
        }
        return Set.copyOf(out);
    }

    /** Runs {@code main} in {@value #FORKS} fresh JVMs on this test's classpath and returns their stdout. */
    static List<String> forkMain(Class<?> main) throws IOException, InterruptedException {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        List<String> outputs = new ArrayList<>();
        for (int i = 0; i < FORKS; i++) {
            Process p = new ProcessBuilder(java, "--enable-preview", "-cp", System.getProperty("java.class.path"),
                    main.getName()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(p.waitFor(60, TimeUnit.SECONDS), "forked JVM did not exit");
            assertEquals(0, p.exitValue(), "forked JVM failed; stdout: " + out);
            outputs.add(out);
        }
        return outputs;
    }
}
