package io.configd.transport;

import io.configd.common.NodeId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-12 finding V12-3: {@link TcpRaftTransport#close()} racing an outbound connect whose TLS handshake is still in
 * flight leaves the connected socket open for good.
 *
 * <p>{@code close()} marks each {@code PeerConnection} closed and takes the socket it has published, which is none
 * while the handshake runs, then shuts both executors down. The connect thread (a platform thread: an interrupt does
 * not end its blocking handshake read) finishes the handshake, publishes the socket and submits its reader and writer
 * to the shut-down executor; the {@code RejectedExecutionException} escapes {@code connectAndStartWriter}, which
 * catches only {@code IOException}, and nothing closes the socket. The fd stays open and the connection ESTABLISHED:
 * the peer, which would otherwise see the end of the stream, never does.
 *
 * <p>The fake peer answers the TLS handshake {@code handshakeDelayMs} after the TCP accept. Finding: 1 000 ms, with
 * {@code close()} called 300 ms after the dial, so it lands inside the handshake. Control: 0 ms, so the connection
 * is up (reader and writer running) when {@code close()} runs, and the peer sees the end of the stream.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class Verify12RaftCloseDuringHandshakeFindingTest {

    private static final char[] PASS = "changeit".toCharArray();

    private static Path dir;

    private final List<Socket> peerSide = new CopyOnWriteArrayList<>();
    private ServerSocket peer;
    private TcpRaftTransport transport;

    @BeforeAll
    static void fixture() throws Exception {
        dir = Files.createTempDirectory("configd-v12-raft-close-");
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
                s.setSoLinger(true, 0);
                s.close();
            } catch (IOException ignored) {
            }
        }
        if (peer != null) {
            peer.close();
        }
        if (transport != null) {
            // Bounded: close() is under test here, and one that hangs must fail the run rather than hold it.
            Thread closer = Thread.ofPlatform().daemon().start(transport::close);
            closer.join(10_000);
            assertTrue(!closer.isAlive(), "TcpRaftTransport.close() did not return within 10 s");
        }
    }

    @ParameterizedTest(name = "handshakeDelayMs={0}")
    @ValueSource(ints = {0, 1_000})
    void thePeerSeesTheEndOfAConnectionTheTransportClosed(int handshakeDelayMs) throws Exception {
        TlsManager tlsManager = new TlsManager(new TlsConfig(dir.resolve("node.pem"), dir.resolve("node.p12"),
                dir.resolve("trust.p12"), true, List.of("TLS_AES_256_GCM_SHA384"), List.of("TLSv1.3"), PASS));
        CompletableFuture<String> peerSaw = startSlowHandshakePeer(tlsManager, handshakeDelayMs);
        NodeId target = NodeId.of(2);
        transport = new TcpRaftTransport(NodeId.of(1), new InetSocketAddress("127.0.0.1", 0),
                Map.of(target, new InetSocketAddress("127.0.0.1", peer.getLocalPort())), tlsManager, msg -> { });
        transport.start();

        transport.send(target, new FrameCodec.Frame(MessageType.APPEND_ENTRIES, 1, 1L, new byte[64])); // dials
        Thread.sleep(handshakeDelayMs == 0 ? 1_000 : 300);
        transport.close();

        String outcome = peerSaw.get(20, TimeUnit.SECONDS);
        assertTrue(outcome.startsWith("end"), "handshake delay " + handshakeDelayMs + " ms: after "
                + "TcpRaftTransport.close() the peer's end of the transport's outbound connection is still open: "
                + outcome);
    }

    /**
     * Accepts one connection, answers its TLS handshake after {@code delayMs}, then reads: the future completes with
     * "end ..." once it sees the end of the stream (EOF or reset), or "open ..." if 8 s pass with the connection
     * still up and silent.
     */
    private CompletableFuture<String> startSlowHandshakePeer(TlsManager tlsManager, int delayMs) throws IOException {
        peer = new ServerSocket();
        peer.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        CompletableFuture<String> saw = new CompletableFuture<>();
        Thread.ofPlatform().daemon().name("slow-handshake-peer").start(() -> {
            try {
                Socket raw = peer.accept();
                peerSide.add(raw);
                Thread.sleep(delayMs);
                SSLSocket ssl = (SSLSocket) tlsManager.peerContext().getSocketFactory()
                        .createSocket(raw, null, raw.getPort(), true);
                peerSide.add(ssl);
                ssl.setUseClientMode(false);
                ssl.setNeedClientAuth(true);
                ssl.setSoTimeout(8_000);
                ssl.startHandshake();
                try {
                    while (true) {
                        int b = ssl.getInputStream().read();
                        if (b < 0) {
                            saw.complete("end: EOF");
                            return;
                        }
                    }
                } catch (SocketTimeoutException open) {
                    saw.complete("open: no end of stream 8 s after the handshake (the transport's socket leaked)");
                } catch (IOException e) {
                    saw.complete("end: " + e);
                }
            } catch (Exception e) {
                saw.complete("end: before/at handshake " + e);
            }
        });
        return saw;
    }

    private static void keytool(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        cmd.addAll(List.of(args));
        int rc = new ProcessBuilder(cmd).redirectErrorStream(true).inheritIO().start().waitFor();
        assertTrue(rc == 0, "keytool failed: " + cmd);
    }
}
