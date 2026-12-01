package io.configd.transport;

import io.configd.common.NodeId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A Raft peer that stops reading (a hung process whose kernel still acknowledges, or a path that drops our segments
 * while TCP stays up) leaves this transport's writer blocked in a write. Over TLS that write holds the record lock a
 * graceful {@code SSLSocket.close()} takes to send close_notify, and without SO_LINGER the close waits for it as long
 * as the peer reads nothing. {@link TcpRaftTransport#close()} must return anyway.
 *
 * <p>The fake peer accepts with a 4 KiB receive buffer, completes the TLS handshake and reads nothing. The transport
 * sends 16 KiB AppendEntries frames until its per-peer queue overflows, which happens only once the writer has stopped
 * draining it. Plaintext is the control: closing a plain socket fails the stuck write at once.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TcpRaftTransportStalledPeerCloseTest {

    private static final char[] PASS = "changeit".toCharArray();

    private static Path dir;

    private final List<Socket> peerSide = new CopyOnWriteArrayList<>();
    private final AtomicInteger handshaken = new AtomicInteger();
    private ServerSocket peer;
    private TcpRaftTransport transport;

    @BeforeAll
    static void fixture() throws Exception {
        dir = Files.createTempDirectory("configd-raft-stalled-peer-");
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
        // Peer first: resetting its end fails a write still stuck on it, which frees a close that waited for it.
        for (Socket s : peerSide) {
            try {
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

    @ParameterizedTest(name = "tls={0}")
    @ValueSource(booleans = {false, true})
    void closeReturnsWhileAPeerIsNotReading(boolean tls) throws Exception {
        TlsManager tlsManager = tls ? new TlsManager(new TlsConfig(dir.resolve("node.pem"), dir.resolve("node.p12"),
                dir.resolve("trust.p12"), true, List.of("TLS_AES_256_GCM_SHA384"), List.of("TLSv1.3"), PASS)) : null;
        startNonReadingPeer(tlsManager);
        NodeId stalled = NodeId.of(2);
        transport = new TcpRaftTransport(NodeId.of(1), new InetSocketAddress("127.0.0.1", 0),
                Map.of(stalled, new InetSocketAddress("127.0.0.1", peer.getLocalPort())), tlsManager, msg -> { });
        transport.start();

        FrameCodec.Frame frame = new FrameCodec.Frame(MessageType.APPEND_ENTRIES, 1, 1L, new byte[16 * 1024]);
        transport.send(stalled, frame); // dials the peer
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (handshaken.get() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(1, handshaken.get(), "precondition: the transport connected to the peer");
        boolean stuck = false;
        while (!stuck && System.nanoTime() < deadline) {
            long before = transport.framesDropped();
            for (int i = 0; i <= TcpRaftTransport.OUTBOUND_QUEUE_CAPACITY && transport.framesDropped() == before; i++) {
                transport.send(stalled, frame); // the first drop means the queue is full
            }
            Thread.sleep(1_000);
            long dropped = transport.framesDropped();
            transport.send(stalled, frame);
            stuck = transport.framesDropped() == dropped + 1; // still full: the writer took nothing in that second
        }
        assertTrue(stuck, "precondition: the per-peer queue stayed full for a second, so the writer is stuck");

        // The consensus path never waits on the stuck writer: send() only enqueues.
        long sendStart = System.nanoTime();
        for (int i = 0; i < 1_000; i++) {
            transport.send(stalled, frame);
        }
        long sendMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sendStart);
        assertTrue(sendMs < 5_000, "1000 sends to a peer that reads nothing took " + sendMs + " ms");

        long closeStart = System.nanoTime();
        Thread closer = Thread.ofPlatform().daemon().name("raft-close").start(transport::close);
        closer.join(10_000);
        boolean returned = !closer.isAlive();
        String stack = returned ? "" : stackOf(closer);
        assertTrue(returned, "TcpRaftTransport.close() did not return within 10 s while a peer was not reading"
                + (tls ? " (TLS)" : "") + "; closer stack:\n" + stack);
        long closeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closeStart);
        assertTrue(closeMs < TcpRaftTransport.HANDSHAKE_TIMEOUT_MS + 3_000L, "close() took " + closeMs + " ms");
    }

    private void startNonReadingPeer(TlsManager tlsManager) throws IOException {
        peer = tlsManager != null ? tlsManager.peerContext().getServerSocketFactory().createServerSocket()
                : new ServerSocket();
        if (peer instanceof SSLServerSocket ssl) {
            ssl.setNeedClientAuth(true);
        }
        peer.setReceiveBufferSize(4 * 1024); // inherited by accepted sockets: the window closes early
        peer.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        Thread.ofPlatform().daemon().name("stalled-peer-accept").start(() -> {
            try {
                while (true) {
                    Socket s = peer.accept();
                    peerSide.add(s);
                    if (s instanceof SSLSocket ssl) {
                        ssl.startHandshake(); // the handshake runs; after it, nothing is ever read
                    }
                    handshaken.incrementAndGet();
                }
            } catch (IOException closed) {
                // the test is over
            }
        });
    }

    private static String stackOf(Thread t) {
        StringBuilder sb = new StringBuilder();
        for (StackTraceElement e : t.getStackTrace()) {
            sb.append("    at ").append(e).append('\n');
        }
        return sb.toString();
    }

    private static void keytool(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        cmd.addAll(List.of(args));
        int rc = new ProcessBuilder(cmd).redirectErrorStream(true).inheritIO().start().waitFor();
        assertTrue(rc == 0, "keytool failed: " + cmd);
    }
}
