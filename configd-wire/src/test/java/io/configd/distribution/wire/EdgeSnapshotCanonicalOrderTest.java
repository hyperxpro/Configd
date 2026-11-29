package io.configd.distribution.wire;

import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import io.configd.store.VersionedValue;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link EdgeSnapshotCodec#serialize} writes entries in the canonical
 * {@link io.configd.store.SnapshotEntries} order, so the edge snapshot body depends on the snapshot's
 * contents and not on how its HAMT was built (colliding keys iterate in insertion order).
 */
class EdgeSnapshotCanonicalOrderTest {

    /** The first six keys share one {@code String.hashCode()}. */
    static final List<String> KEYS = List.of(
            "Aa", "BB", "AaAa", "AaBB", "BBAa", "BBBB", "svc/�", "svc/😀", "svc/a", "z");

    @Test
    void insertionOrderDoesNotReachTheBytes() {
        List<String> reversed = new ArrayList<>(KEYS);
        Collections.reverse(reversed);

        byte[] a = EdgeSnapshotCodec.serialize(snapshot(KEYS));
        byte[] b = EdgeSnapshotCodec.serialize(snapshot(reversed));

        assertArrayEquals(a, b);
        List<byte[]> keys = keysOf(a);
        for (int i = 1; i < keys.size(); i++) {
            assertTrue(Arrays.compareUnsigned(keys.get(i - 1), keys.get(i)) < 0, "entry " + i + " out of order");
        }
    }

    @Test
    void theDecoderAcceptsAnyEntryOrder() {
        List<String> reversed = new ArrayList<>(KEYS);
        Collections.reverse(reversed);
        ByteBuffer body = ByteBuffer.allocate(64 * 1024);
        body.putLong(9).putInt(reversed.size());
        for (String k : reversed) {
            byte[] kb = k.getBytes(StandardCharsets.UTF_8);
            byte[] vb = value(k);
            body.putInt(kb.length).put(kb).putInt(vb.length).put(vb);
        }

        ConfigSnapshot decoded = EdgeSnapshotCodec.deserialize(Arrays.copyOf(body.array(), body.position()));

        assertEquals(KEYS.size(), decoded.size());
        for (String k : KEYS) {
            assertArrayEquals(value(k), decoded.get(k));
        }
        assertArrayEquals(EdgeSnapshotCodec.serialize(snapshot(KEYS)), EdgeSnapshotCodec.serialize(decoded));
    }

    @Test
    void freshJvmsWithDifferentIterationSeedsWriteIdenticalBodies() throws Exception {
        String here = bodyFromSeededOrder();
        for (String forked : forkMain(ForkedBody.class)) {
            assertEquals(here, forked, "a JVM with its own Set.of seed wrote a different edge snapshot body");
        }
    }

    static final class ForkedBody {
        public static void main(String[] args) {
            System.out.print(bodyFromSeededOrder());
        }
    }

    static String bodyFromSeededOrder() {
        return HexFormat.of().formatHex(EdgeSnapshotCodec.serialize(snapshot(new ArrayList<>(Set.copyOf(KEYS)))))
                + "\n";
    }

    private static ConfigSnapshot snapshot(List<String> insertionOrder) {
        HamtMap<String, VersionedValue> data = HamtMap.empty();
        for (String k : insertionOrder) {
            data = data.put(k, new VersionedValue(value(k), 9, 0));
        }
        return new ConfigSnapshot(data, 9, 0);
    }

    private static byte[] value(String key) {
        return ("v:" + key).getBytes(StandardCharsets.UTF_8);
    }

    private static List<byte[]> keysOf(byte[] body) {
        ByteBuffer buf = ByteBuffer.wrap(body);
        buf.getLong();
        int n = buf.getInt();
        List<byte[]> keys = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            byte[] k = new byte[buf.getInt()];
            buf.get(k);
            keys.add(k);
            int valueLen = buf.getInt();
            buf.position(buf.position() + valueLen);
        }
        return keys;
    }

    private static List<String> forkMain(Class<?> main) throws IOException, InterruptedException {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        List<String> outputs = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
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
