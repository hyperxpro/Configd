package io.configd.edge;

import io.configd.distribution.wire.EdgeSnapshotCodec;
import io.configd.store.CommandCodec;
import io.configd.store.ConfigSnapshot;
import io.configd.store.ConfigStateMachine;
import io.configd.store.ReadResult;
import io.configd.store.VersionedConfigStore;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the per-key version an edge read ({@code X-Configd-Version}) returns for a key it hydrated from a snapshot
 * (RFC 04 D6-2a): the edge snapshot body carries no per-key versions, so the edge gives every key the snapshot's
 * sequence, which is at least the sequence of the key's last write. The bytes take the path an edge's SNAPSHOT
 * frames take: serialized and chunked by the serving node, reassembled and parsed as {@code EdgeClientCore} does,
 * then loaded into the read store.
 */
class HydratedKeyVersionTest {

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void aHydratedKeyReportsAtLeastItsLastWriteSequence() {
        ConfigStateMachine server = new ConfigStateMachine(new VersionedConfigStore());
        server.apply(1, 1, CommandCodec.encodePut("a", bytes("1")));
        server.apply(2, 1, CommandCodec.encodePut("b", bytes("1")));
        server.apply(3, 1, CommandCodec.encodePut("a", bytes("2")));
        server.apply(4, 1, CommandCodec.encodePut("c", bytes("1")));
        ConfigSnapshot served = server.store().snapshot();
        assertEquals(3L, served.data().get("a").version(), "precondition: the server keeps per-key versions");
        assertEquals(2L, served.data().get("b").version());

        byte[] body = EdgeSnapshotCodec.serialize(served);
        byte[] received = EdgeSnapshotCodec.reassemble(EdgeSnapshotCodec.chunk(body, 7));
        ConfigSnapshot hydrated = EdgeSnapshotCodec.deserializeWithTrailer(received).snapshot();
        LocalConfigStore edge = new LocalConfigStore();
        edge.loadSnapshot(hydrated);

        for (String key : new String[]{"a", "b", "c"}) {
            long lastWrite = served.data().get(key).version();
            ReadResult read = edge.get(key);
            assertTrue(read.found(), key + " is hydrated");
            assertTrue(read.version() >= lastWrite,
                    key + ": an edge version must be at least the key's last write " + lastWrite + ", was "
                            + read.version());
            assertEquals(served.version(), read.version(),
                    key + ": hydration gives the key the snapshot's sequence (RFC 04 D6-2a)");
        }
    }
}
