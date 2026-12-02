package io.configd.server;

import io.configd.common.NodeId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-16 property of the peer-address parse: a peer name that DOES resolve is still kept unresolved, so the transport
 * resolves it on every dial. The existing test parses a name under {@code .invalid}, which an eager
 * {@code new InetSocketAddress(host, port)} also leaves unresolved, so it cannot tell the two apart.
 */
class Verify16ServerConfigPeerPropertyTest {

    @TempDir
    Path tempDir;

    @Test
    void aResolvablePeerNameIsKeptUnresolved() throws Exception {
        InetAddress.getByName("localhost"); // precondition: the name resolves on this host
        ServerConfig config = ServerConfig.parse(new String[]{
                "--node-id", "1",
                "--data-dir", tempDir.toString(),
                "--peers", "2,3",
                "--peer-addresses", "2=localhost:9091"
        });
        var a = config.peerAddresses().get(NodeId.of(2));
        assertTrue(a.isUnresolved(), "a resolvable name is not resolved at boot either: " + a);
        assertEquals("localhost", a.getHostString());
        assertEquals(9091, a.getPort());
    }
}
