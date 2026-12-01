package io.configd.transport;

import io.configd.common.NodeId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-12 property: {@link TcpRaftTransport#close()} releases an outbound connection whose writer is stuck on a peer
 * that reads nothing, by resetting it within the bound. {@code TcpRaftTransportStalledPeerCloseTest} only proves that
 * {@code close()} returns; if {@code close()} did not take the connection's socket at all ({@code PeerConnection.close()}
 * returning null), it would still return, and the socket, its fd and its writer thread would stay for as long as the
 * peer reads nothing.
 *
 * <p>Over TLS (plaintext closes at once and gracefully, so the peer gets the queued bytes and then EOF either way)
 * the peer reads nothing until {@code close()} plus the bound has passed; its first read must then fail with a
 * reset. A connection still open would hand it the bytes the stuck writer had queued.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class Verify12RaftCloseResetsStalledPeerPropertyTest {

    private static final char[] PASS = "changeit".toCharArray();

    private static Path dir;

    private final List<Socket> peerSide = new CopyOnWriteArrayList<>();
    private ServerSocket peer;
    private TcpRaftTransport transport;

    @BeforeAll
    static void fixture() throws Exception {
        dir = Files.createTempDirectory("configd-v12-raft-reset-");
        Path ks = dir.resolve("node.p12");
        keytool("-genkeypair", "-alias", "node", "-keyalg", "EC", "-groupname", "secp256r1", "-sigalg",
                "SHA256withECDSA", "-dname", "CN=localhost,O=configd-test", "-ext", "san=dns:localhost,ip:127.0.0.1",
                "-storetype", "PKCS12", "-keystore", ks.toString(), "-storepass", "changeit", "-keypass", "changeit",
                "-validity", "1");
        keytool("-exportcert", "-alias", "node", "-keystore", ks.toString(), "-storepass", "changeit", "-rfc",
                "-file", dir.resolve("node.pem").toString());
        keytool("-importcert", "-alias", "node", "-file", dir.resolve("node.pem").toString(), "-keystore",
                dir.resolve("trust.p12").toString(), "-storepass", "changeit", "-storetype", "PKCS12", "-noprompt");
    }

    @AfterAll
    static void dropFixture() throws IOException {
        if (dir == null) {
            return;
        }
        try (var paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        }
    }

    @AfterEach
    void stop() throws Exception {
        for (Socket s : peerSide) {
            try {
                s.setSoTimeout(0);
                s.setSoLinger(true, 0);
                s.close();
            } catch (IOException ignored) {
            }
        }
        if (peer != null) {
            peer.close();
        }
        if (transport != null) {
            Thread closer = Thread.ofPlatform().daemon().start(transport::close);
            closer.join(10_000);
        }
    }

    @Test
    void closeResetsATlsConnectionStuckOnAPeerThatReadsNothing() throws Exception {
        TlsManager tlsManager = new TlsManager(new TlsConfig(dir.resolve("node.pem"), dir.resolve("node.p12"),
                dir.resolve("trust.p12"), true, List.of("TLS_AES_256_GCM_SHA384"), List.of("TLSv1.3"), PASS));
        peer = tlsManager.peerContext().getServerSocketFactory().createServerSocket();
        ((SSLServerSocket) peer).setNeedClientAuth(true);
        peer.setReceiveBufferSize(4 * 1024);
        peer.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        Thread.ofPlatform().daemon().name("v12-stalled-peer").start(() -> {
            try {
                while (true) {
                    Socket s = peer.accept();
                    if (s instanceof SSLSocket ssl) {
                        ssl.startHandshake();
                    }
                    peerSide.add(s);
                }
            } catch (IOException closed) {
                // the test is over
            }
        });
        NodeId stalled = NodeId.of(2);
        transport = new TcpRaftTransport(NodeId.of(1), new InetSocketAddress("127.0.0.1", 0),
                Map.of(stalled, new InetSocketAddress("127.0.0.1", peer.getLocalPort())), tlsManager, msg -> { });
        transport.start();
        FrameCodec.Frame frame = new FrameCodec.Frame(MessageType.APPEND_ENTRIES, 1, 1L, new byte[16 * 1024]);
        transport.send(stalled, frame);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (peerSide.isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(1, peerSide.size(), "precondition: the transport connected to the peer");
        boolean stuck = false;
        while (!stuck && System.nanoTime() < deadline) {
            long before = transport.framesDropped();
            for (int i = 0; i <= TcpRaftTransport.OUTBOUND_QUEUE_CAPACITY && transport.framesDropped() == before; i++) {
                transport.send(stalled, frame);
            }
            Thread.sleep(1_000);
            long dropped = transport.framesDropped();
            transport.send(stalled, frame);
            stuck = transport.framesDropped() == dropped + 1;
        }
        assertTrue(stuck, "precondition: the writer is stuck on the peer");

        Thread closer = Thread.ofPlatform().daemon().start(transport::close);
        closer.join(10_000);
        assertTrue(!closer.isAlive(), "precondition: close() returned");
        transport = null;
        Thread.sleep(TcpRaftTransport.HANDSHAKE_TIMEOUT_MS + 1_000L);

        Socket s = peerSide.get(0);
        s.setSoTimeout(5_000);
        String outcome;
        try {
            int n = s.getInputStream().read(new byte[64 * 1024]);
            outcome = n < 0 ? "EOF" : "read " + n + " bytes: the connection is still open";
        } catch (IOException e) {
            outcome = "reset: " + e;
        }
        assertTrue(outcome.startsWith("reset"), "TLS: " + (TcpRaftTransport.HANDSHAKE_TIMEOUT_MS + 1_000L)
                + " ms after close(), the first read of the peer that read nothing saw " + outcome);
    }

    private static void keytool(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        cmd.addAll(List.of(args));
        int rc = new ProcessBuilder(cmd).redirectErrorStream(true).inheritIO().start().waitFor();
        assertTrue(rc == 0, "keytool failed: " + cmd);
    }
}
