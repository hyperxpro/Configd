package io.configd.transport;

import io.configd.common.NodeId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression test for round-15 finding V15-3: on the JDK Raft transport with identity binding enforced, a TLS handshake
 * that does not complete is not a rejected peer identity ({@code configd_raft_peer_identity_mismatch}).
 * <p>
 * A client that connects and sends nothing until the deadline of {@code TlsHandshake.completeWithin} resets it, one
 * that connects and closes at once (a port scanner, a load balancer's TCP health check), and one that completes its
 * side of the handshake without a certificate presented no identity, so none of them moves the security series, as on
 * the Netty transport. A peer whose certificate is refused by the trust manager is still counted
 * ({@code RaftPeerIdentityBindingTest}), as is a CA-valid certificate whose identity is not in the allow-list (the
 * control here).
 */
@Timeout(value = 90, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class Verify15RaftHandshakeTimeoutMetricFindingTest {

    private static final char[] PASS = "changeit".toCharArray();

    private static Path dir;

    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    private final List<TcpRaftTransport> transports = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void fixture() throws Exception {
        dir = Files.createTempDirectory("configd-v15-raft-metric-");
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
    void stop() throws InterruptedException {
        // Bounded (JUnit's @Timeout does not cover lifecycle methods): closes on a daemon thread, waited 10 s.
        List<Socket> toClose = new ArrayList<>(sockets);
        List<TcpRaftTransport> toShut = new ArrayList<>(transports);
        Thread closer = Thread.ofPlatform().daemon().start(() -> {
            for (Socket c : toClose) {
                try {
                    c.setSoLinger(true, 0);
                    c.close();
                } catch (IOException ignored) {
                }
            }
            toShut.forEach(TcpRaftTransport::close);
        });
        closer.join(10_000);
        assertTrue(!closer.isAlive(), "teardown did not finish within 10 s");
    }

    /**
     * @param stall whether the client connects and sends nothing until the handshake deadline resets it (true), or
     *              connects and closes at once, as a TCP health check does (false)
     */
    @ParameterizedTest(name = "stall={0}")
    @ValueSource(booleans = {true, false})
    void anUnfinishedHandshakeIsNotAPeerIdentityMismatch(boolean stall) throws Exception {
        AtomicLong rejected = new AtomicLong();
        TcpRaftTransport node = node(PeerIdentityPolicy.of("CN", Map.of("localhost", NodeId.of(2))), rejected);
        Socket s = new Socket();
        sockets.add(s);
        s.connect(new InetSocketAddress("127.0.0.1", node.localPort()), 2_000);
        if (stall) {
            s.setSoTimeout(TcpRaftTransport.HANDSHAKE_TIMEOUT_MS + 4_000);
            long t0 = System.nanoTime();
            try {
                // The node gives the handshake up at its deadline: alert records (user_canceled, close_notify), then
                // the reset.
                while (s.getInputStream().read() >= 0) {
                    // drain
                }
            } catch (IOException reset) {
                // the deadline's reset
            }
            long heldMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertTrue(heldMs < TcpRaftTransport.HANDSHAKE_TIMEOUT_MS + 3_000L,
                    "precondition: the node gave the handshake up at its deadline (" + heldMs + " ms)");
        } else {
            s.close();
        }
        Thread.sleep(1_000); // let the node's reader finish
        String detail = (stall ? "a client that connected and sent nothing until the handshake deadline"
                : "a client that connected and closed at once") + " moved configd_raft_peer_identity_mismatch by "
                + rejected.get();
        System.out.println("V15-3 " + detail);
        assertEquals(0, rejected.get(), "no certificate was presented, so no identity was rejected: " + detail);
    }

    /** A TLS client that presents no certificate fails the handshake without offering an identity to reject. */
    @Test
    void aClientWithoutACertificateIsNotAPeerIdentityMismatch() throws Exception {
        AtomicLong rejected = new AtomicLong();
        TcpRaftTransport node = node(PeerIdentityPolicy.of("CN", Map.of("localhost", NodeId.of(2))), rejected);
        KeyStore trust = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(dir.resolve("trust.p12"))) {
            trust.load(in, PASS);
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trust);
        SSLContext noCert = SSLContext.getInstance("TLSv1.3");
        noCert.init(null, tmf.getTrustManagers(), null);
        SSLSocket s = (SSLSocket) noCert.getSocketFactory().createSocket();
        sockets.add(s);
        s.connect(new InetSocketAddress("127.0.0.1", node.localPort()), 2_000);
        s.setSoTimeout(TcpRaftTransport.HANDSHAKE_TIMEOUT_MS + 4_000);
        try {
            s.startHandshake();
            // TLS 1.3: the client's side completes before the node has checked the (empty) certificate message; the
            // node's refusal arrives as an alert on the first read.
            while (s.getInputStream().read() >= 0) {
                // drain
            }
        } catch (IOException refused) {
            // the node refused the handshake
        }
        Thread.sleep(1_000); // let the node's reader finish
        assertEquals(0, rejected.get(), "a client without a certificate presented no identity: " + rejected.get());
    }

    /** Control: a CA-valid certificate whose identity is not in the allow-list is a rejected peer identity. */
    @Test
    void controlAnUnauthorizedCertificateIsCounted() throws Exception {
        AtomicLong rejected = new AtomicLong();
        TcpRaftTransport node = node(PeerIdentityPolicy.of("CN", Map.of("someone-else", NodeId.of(2))), rejected);
        TcpRaftTransport peer = new TcpRaftTransport(NodeId.of(2), new InetSocketAddress("127.0.0.1", 0),
                Map.of(NodeId.of(1), new InetSocketAddress("localhost", node.localPort())), tlsManager(), msg -> { });
        transports.add(peer);
        peer.start();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (rejected.get() == 0 && System.nanoTime() < until) {
            peer.send(NodeId.of(1), new FrameCodec.Frame(MessageType.APPEND_ENTRIES, 1, 1L, new byte[16]));
            Thread.sleep(200);
        }
        assertTrue(rejected.get() >= 1, "an unauthorized certificate is counted: " + rejected.get());
    }

    private TcpRaftTransport node(PeerIdentityPolicy policy, AtomicLong rejected) throws Exception {
        RaftTransportMetrics metrics = new RaftTransportMetrics() {
            @Override
            public void onPeerIdentityRejected() {
                rejected.incrementAndGet();
            }
        };
        TcpRaftTransport node = new TcpRaftTransport(NodeId.of(1), new InetSocketAddress("127.0.0.1", 0), Map.of(),
                tlsManager(), msg -> { }, policy, metrics);
        transports.add(node);
        node.start();
        return node;
    }

    private static TlsManager tlsManager() throws Exception {
        return new TlsManager(new TlsConfig(dir.resolve("node.pem"), dir.resolve("node.p12"),
                dir.resolve("trust.p12"), true, List.of("TLS_AES_256_GCM_SHA384"), List.of("TLSv1.3"), PASS));
    }

    private static void keytool(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        cmd.addAll(List.of(args));
        int rc = new ProcessBuilder(cmd).redirectErrorStream(true).inheritIO().start().waitFor();
        assertTrue(rc == 0, "keytool failed: " + cmd);
    }
}
