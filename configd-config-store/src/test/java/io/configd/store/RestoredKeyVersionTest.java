package io.configd.store;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the per-key version a read returns after a snapshot restore (RFC 04 D6-2a, known-limitations "Per-key
 * versions after a snapshot restore"). A snapshot carries no per-key versions, so the restored node gives every key
 * the snapshot's sequence: at least the sequence of the key's last write, and higher for a key written earlier. A
 * write after the restore gets its own sequence again. If snapshots start carrying per-key versions (a new, gated
 * format), the equality below changes and the documents change with it; the lower bound must keep holding.
 */
class RestoredKeyVersionTest {

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void aRestoredKeyReportsAtLeastItsLastWriteSequence() {
        ConfigStateMachine source = new ConfigStateMachine(new VersionedConfigStore());
        long index = 0;
        for (String[] put : new String[][]{{"a", "1"}, {"b", "1"}, {"a", "2"}, {"c", "1"}, {"b", "2"}}) {
            source.apply(++index, 1, CommandCodec.encodePut(put[0], bytes(put[1])));
        }
        source.apply(++index, 1, CommandCodec.encodeDelete("c"));
        source.apply(++index, 1, CommandCodec.encodePut("d", bytes("1")));
        Map<String, Long> lastWrite = new LinkedHashMap<>();
        for (String key : new String[]{"a", "b", "d"}) {
            lastWrite.put(key, source.store().get(key).version());
        }
        assertEquals(Map.of("a", 3L, "b", 5L, "d", 7L), lastWrite, "precondition: each key's last write sequence");
        long snapshotSequence = source.sequenceCounter();

        ConfigStateMachine restored = new ConfigStateMachine(new VersionedConfigStore());
        restored.restoreSnapshot(source.snapshot());

        for (Map.Entry<String, Long> e : lastWrite.entrySet()) {
            ReadResult read = restored.store().get(e.getKey());
            assertTrue(read.found(), e.getKey() + " is restored");
            assertTrue(read.version() >= e.getValue(),
                    e.getKey() + ": a restored version must be at least the key's last write " + e.getValue()
                            + ", was " + read.version());
            assertEquals(snapshotSequence, read.version(),
                    e.getKey() + ": the restore gives the key the snapshot's sequence (RFC 04 D6-2a)");
        }
        assertEquals(3L, source.store().get("a").version(), "the source keeps the key's own write sequence");

        restored.apply(++index, 2, CommandCodec.encodePut("a", bytes("3")));
        assertEquals(snapshotSequence + 1, restored.store().get("a").version(),
                "a write after the restore carries its own sequence");
        assertEquals(snapshotSequence, restored.store().get("b").version(), "an unwritten key keeps the raised version");
    }
}
