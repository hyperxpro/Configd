package io.configd.store;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ConfigStateMachine#snapshot()} and the {@code configd_state_machine_hash} digest must be a
 * function of the logical state alone. The HAMT iterates keys whose {@code hashCode()} collide in
 * insertion order, so before canonicalisation two nodes holding identical state could write, and hash,
 * different bytes.
 */
class ConfigStateMachineCanonicalSnapshotTest {

    /**
     * Every key in the first group shares one {@code String.hashCode()}. {@code "�"} sorts after
     * the supplementary-plane key in UTF-8 but before it in UTF-16, pinning that the order is by bytes.
     */
    static final List<String> KEYS = List.of(
            "Aa", "BB", "AaAa", "AaBB", "BBAa", "BBBB",
            "cfg/�", "cfg/😀", "cfg/z", "_acl/roles/admin", "a");

    @Test
    void collidingKeysReallyIterateInInsertionOrderInTheHamt() {
        // Guards the premise: if this ever stops holding, the test below would pass vacuously.
        assertEquals("Aa".hashCode(), "BB".hashCode());
        assertNotEquals(firstKey(build(List.of("Aa", "BB"))), firstKey(build(List.of("BB", "Aa"))));
    }

    @Test
    void sameStateAppliedInDifferentOrdersSnapshotsAndHashesIdentically() {
        List<String> reversed = new ArrayList<>(KEYS);
        java.util.Collections.reverse(reversed);
        ConfigStateMachine a = machine(KEYS);
        ConfigStateMachine b = machine(reversed);

        assertArrayEquals(a.snapshot(), b.snapshot());
        assertEquals(a.stateMachineHashHex(), b.stateMachineHashHex());
        assertEquals(sha256HexOfPayload(a.snapshot()), a.stateMachineHashHex(),
                "the restore-conformance contract: hash == sha256(snapshot()[12:])");
    }

    @Test
    void snapshotEntriesAscendByUnsignedUtf8KeyBytes() {
        List<byte[]> keys = entryKeys(machine(KEYS).snapshot());

        assertEquals(KEYS.size(), keys.size());
        for (int i = 1; i < keys.size(); i++) {
            assertTrue(Arrays.compareUnsigned(keys.get(i - 1), keys.get(i)) < 0,
                    "entry " + i + " is out of canonical order");
        }
    }

    @Test
    void aSnapshotInAnyEntryOrderRestoresAndResnapshotsCanonically() {
        byte[] canonical = machine(KEYS).snapshot();
        byte[] reordered = reverseEntries(canonical);
        assertNotEquals(HexFormat.of().formatHex(canonical), HexFormat.of().formatHex(reordered));

        ConfigStateMachine restored = new ConfigStateMachine(new VersionedConfigStore());
        restored.restoreSnapshot(reordered);

        assertArrayEquals(canonical, restored.snapshot(), "restore is order-insensitive; re-snapshot is canonical");
    }

    @Test
    void restoredAndReplayedNodesAgreeOnTheStateHash() {
        // The restore-conformance invariant across nodes: one node replays the writes, one replays them in
        // another order, one is restored from the first node's snapshot. All three must report one hash.
        ConfigStateMachine replayed = machine(KEYS);
        List<String> shuffled = new ArrayList<>(KEYS);
        java.util.Collections.rotate(shuffled, 4);
        ConfigStateMachine replayedOtherOrder = machine(shuffled);
        ConfigStateMachine restored = new ConfigStateMachine(new VersionedConfigStore());
        restored.restoreSnapshot(replayedOtherOrder.snapshot());

        assertEquals(replayed.stateMachineHashHex(), replayedOtherOrder.stateMachineHashHex());
        assertEquals(replayed.stateMachineHashHex(), restored.stateMachineHashHex());
    }

    @Test
    void freshJvmsWithDifferentIterationSeedsWriteIdenticalSnapshots() throws Exception {
        String here = snapshotFromSeededOrder();
        for (String forked : forkMain(ForkedSnapshot.class)) {
            assertEquals(here, forked, "a JVM with its own Set.of seed wrote a different snapshot");
        }
    }

    static final class ForkedSnapshot {
        public static void main(String[] args) {
            System.out.print(snapshotFromSeededOrder());
        }
    }

    /** Applies the keys in {@code Set.of} iteration order, which is seeded per JVM. */
    static String snapshotFromSeededOrder() {
        ConfigStateMachine sm = machine(new ArrayList<>(Set.copyOf(KEYS)));
        return HexFormat.of().formatHex(sm.snapshot()) + "\n" + sm.stateMachineHashHex() + "\n";
    }

    private static ConfigStateMachine machine(List<String> keyOrder) {
        ConfigStateMachine sm = new ConfigStateMachine(new VersionedConfigStore());
        long index = 1;
        for (String key : keyOrder) {
            sm.apply(index++, 1, CommandCodec.encodePut(key, ("v:" + key).getBytes(StandardCharsets.UTF_8)));
        }
        return sm;
    }

    private static HamtMap<String, VersionedValue> build(List<String> keys) {
        HamtMap<String, VersionedValue> m = HamtMap.empty();
        for (String k : keys) {
            m = m.put(k, new VersionedValue(new byte[0], 1, 0));
        }
        return m;
    }

    private static String firstKey(HamtMap<String, VersionedValue> m) {
        List<String> order = new ArrayList<>();
        m.forEach((k, v) -> order.add(k));
        return order.getFirst();
    }

    private static List<byte[]> entryKeys(byte[] snapshot) {
        ByteBuffer buf = ByteBuffer.wrap(snapshot);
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

    /** Rewrites a snapshot with its entries in reverse order, keeping header and trailer. */
    private static byte[] reverseEntries(byte[] snapshot) {
        ByteBuffer buf = ByteBuffer.wrap(snapshot);
        long seq = buf.getLong();
        int n = buf.getInt();
        List<byte[]> records = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            int start = buf.position();
            buf.position(start + 4 + buf.getInt(start));
            buf.position(buf.position() + 4 + buf.getInt(buf.position()));
            records.add(Arrays.copyOfRange(snapshot, start, buf.position()));
        }
        byte[] trailer = Arrays.copyOfRange(snapshot, buf.position(), snapshot.length);
        ByteBuffer out = ByteBuffer.allocate(snapshot.length);
        out.putLong(seq).putInt(n);
        for (int i = n - 1; i >= 0; i--) {
            out.put(records.get(i));
        }
        out.put(trailer);
        return out.array();
    }

    static String sha256HexOfPayload(byte[] snapshot) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(Arrays.copyOfRange(snapshot, 12, snapshot.length)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static List<String> forkMain(Class<?> main) throws IOException, InterruptedException {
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
