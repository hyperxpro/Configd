package io.configd.transport;

import io.configd.common.NodeId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.SSLEngine;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression test for round-14 finding V14-2: {@link TcpRaftTransport}'s TLS handshakes, inbound and outbound, are
 * bounded in all by {@value TcpRaftTransport#HANDSHAKE_TIMEOUT_MS} ms (RFC 06 F13-7), however the other party paces its
 * bytes. Each runs through {@code TlsHandshake.completeWithin}, which keeps the per-read timeout and resets the socket
 * once the bound has passed; a per-read timeout alone would let a party sending its handshake one byte at a time, each
 * within the timeout, hold the handshake indefinitely.
 *
 * <ul>
 *   <li><b>Inbound</b> ({@code handleInboundConnection}): every accepted TLS connection's handshake is forced and
 *       bounded, with identity binding enforced or not, so unauthenticated clients cannot hold the
 *       {@code configd.raft.maxInboundConnections} slots, which are counted from the accept, and lock real peers
 *       out.</li>
 *   <li><b>Outbound</b> ({@code createClientSocket}): every dial runs on the one {@code configd-transport-connector}
 *       thread. A listener at one peer's address that answers the ClientHello with a handshake record dribbled a byte
 *       at a time holds that thread for at most the connect timeout plus the handshake bound per dial, and then the
 *       dial to another peer goes ahead.</li>
 * </ul>
 *
 * <p>The Netty Raft transport sets {@code SslHandler.setHandshakeTimeoutMillis(HANDSHAKE_TIMEOUT_MS)}, the same bound.
 * Control ({@code dribble = false}): the same parties send a few bytes then stall.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class Verify14RaftHandshakeDribbleFindingTest {

    private static final char[] PASS = "changeit".toCharArray();
    private static final long DRIBBLE_MS = 1_200L;
    private static final PeerIdentityPolicy ENFORCED = PeerIdentityPolicy.of("CN",
            Map.of("localhost", NodeId.of(2)));

    private static Path dir;
    private static String priorMax;

    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    private final List<Thread> threads = new CopyOnWriteArrayList<>();
    private final List<TcpRaftTransport> transports = new CopyOnWriteArrayList<>();
    private ServerSocket fakePeer;

    @BeforeAll
    static void fixture() throws Exception {
        dir = Files.createTempDirectory("configd-v14-raft-dribble-");
        Path ks = dir.resolve("node.p12");
        keytool("-genkeypair", "-alias", "node", "-keyalg", "EC", "-groupname", "secp256r1", "-sigalg",
                "SHA256withECDSA", "-dname", "CN=localhost,O=configd-test", "-ext", "san=dns:localhost,ip:127.0.0.1",
                "-storetype", "PKCS12", "-keystore", ks.toString(), "-storepass", "changeit", "-keypass", "changeit",
                "-validity", "1");
        keytool("-exportcert", "-alias", "node", "-keystore", ks.toString(), "-storepass", "changeit", "-rfc",
                "-file", dir.resolve("node.pem").toString());
        keytool("-importcert", "-alias", "node", "-file", dir.resolve("node.pem").toString(), "-keystore",
                dir.resolve("trust.p12").toString(), "-storepass", "changeit", "-storetype", "PKCS12", "-noprompt");
        priorMax = System.setProperty(RaftWireProtocol.MAX_INBOUND_CONNECTIONS_PROP, "2");
    }

    @AfterAll
    static void dropFixture() throws IOException {
        if (priorMax == null) {
            System.clearProperty(RaftWireProtocol.MAX_INBOUND_CONNECTIONS_PROP);
        } else {
            System.setProperty(RaftWireProtocol.MAX_INBOUND_CONNECTIONS_PROP, priorMax);
        }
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
        List<Thread> toStop = new ArrayList<>(threads);
        List<TcpRaftTransport> toShut = new ArrayList<>(transports);
        ServerSocket fp = fakePeer;
        Thread closer = Thread.ofPlatform().daemon().start(() -> {
            toStop.forEach(Thread::interrupt);
            for (Socket c : toClose) {
                try {
                    c.setSoLinger(true, 0);
                    c.close();
                } catch (IOException ignored) {
                }
            }
            if (fp != null) {
                try {
                    fp.close();
                } catch (IOException ignored) {
                }
            }
            toShut.forEach(TcpRaftTransport::close);
        });
        closer.join(10_000);
        assertTrue(!closer.isAlive(), "teardown did not finish within 10 s");
    }

    /**
     * Two unauthenticated clients dribble a ClientHello into a node whose inbound cap is 2; a real peer dials it 8 s
     * in. Expected: the clients are released within the handshake bound + 4 s and the peer's frame is delivered.
     *
     * @param enforced whether the node enforces peer identity binding, which forces the handshake to read the peer's
     *                 certificate; unenforced, the handshake is forced all the same so that it is bounded
     */
    @ParameterizedTest(name = "enforced={0} dribble={1}")
    @CsvSource({"true,false", "true,true", "false,false", "false,true"})
    void inboundHandshakeDribblersDoNotHoldTheInboundCap(boolean enforced, boolean dribble) throws Exception {
        TlsManager tls = tlsManager();
        PeerIdentityPolicy policy = enforced ? ENFORCED : PeerIdentityPolicy.unenforced();
        CountDownLatch delivered = new CountDownLatch(1);
        TcpRaftTransport node = new TcpRaftTransport(NodeId.of(1), new InetSocketAddress("127.0.0.1", 0), Map.of(),
                tls, msg -> delivered.countDown(), policy, RaftTransportMetrics.NOOP);
        transports.add(node);
        node.start();
        int port = node.localPort();
        byte[] hello = clientHello(tls, port);

        Hold a = dribbleIn(port, hello, dribble);
        Hold b = dribbleIn(port, hello, dribble);
        Thread.sleep(8_000L);

        TcpRaftTransport peer = new TcpRaftTransport(NodeId.of(2), new InetSocketAddress("127.0.0.1", 0),
                Map.of(NodeId.of(1), new InetSocketAddress("localhost", port)), tls, msg -> { },
                policy, RaftTransportMetrics.NOOP);
        transports.add(peer);
        peer.start();
        long dialAt = System.nanoTime();
        boolean got = false;
        while (!got && System.nanoTime() - dialAt < TimeUnit.SECONDS.toNanos(6)) {
            peer.send(NodeId.of(1), new FrameCodec.Frame(MessageType.APPEND_ENTRIES, 1, 1L, new byte[16]));
            got = delivered.await(500, TimeUnit.MILLISECONDS);
        }
        long boundMs = TcpRaftTransport.HANDSHAKE_TIMEOUT_MS + 4_000L;
        String detail = "inbound, enforced=" + enforced + ", dribble=" + dribble + " (one ClientHello byte per " + DRIBBLE_MS + " ms of "
                + hello.length + "): client A " + a.describe() + "; client B " + b.describe()
                + "; a real peer dialing 8 s in " + (got ? "was delivered" : "was NOT delivered within 6 s")
                + "; inbound connections refused: " + node.inboundConnectionsRefused()
                + " (handshake bound " + TcpRaftTransport.HANDSHAKE_TIMEOUT_MS + " ms, maxInboundConnections 2)";
        System.out.println("V14-2 " + detail);
        assertTrue(a.heldMs() <= boundMs && b.heldMs() <= boundMs,
                "an unauthenticated client is released within the handshake bound + 4 s however it paces its bytes: "
                        + detail);
        assertTrue(got, "clients still in their handshake do not lock real peers out: " + detail);
    }

    /**
     * A listener at peer 2's address answers the ClientHello with a handshake record dribbled a byte at a time; peer 3
     * is a real node. Expected: peer 3 is dialed and its frame delivered while peer 2's dial is stuck.
     */
    @ParameterizedTest(name = "dribble={0}")
    @ValueSource(booleans = {false, true})
    void oneDribblingPeerDoesNotBlockTheDialToAnother(boolean dribble) throws Exception {
        TlsManager tls = tlsManager();
        CountDownLatch delivered = new CountDownLatch(1);
        TcpRaftTransport three = new TcpRaftTransport(NodeId.of(3), new InetSocketAddress("127.0.0.1", 0), Map.of(),
                tls, msg -> delivered.countDown());
        transports.add(three);
        three.start();
        Hold stuck = startDribblingServer(dribble);

        TcpRaftTransport one = new TcpRaftTransport(NodeId.of(1), new InetSocketAddress("127.0.0.1", 0),
                Map.of(NodeId.of(2), new InetSocketAddress("localhost", fakePeer.getLocalPort()),
                        NodeId.of(3), new InetSocketAddress("localhost", three.localPort())),
                tls, msg -> { });
        transports.add(one);
        one.start();
        one.send(NodeId.of(2), new FrameCodec.Frame(MessageType.APPEND_ENTRIES, 1, 1L, new byte[16]));
        Thread.sleep(500);
        long dialAt = System.nanoTime();
        boolean got = false;
        while (!got && System.nanoTime() - dialAt < TimeUnit.SECONDS.toNanos(12)) {
            one.send(NodeId.of(3), new FrameCodec.Frame(MessageType.APPEND_ENTRIES, 1, 1L, new byte[16]));
            got = delivered.await(500, TimeUnit.MILLISECONDS);
        }
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - dialAt);
        String detail = "outbound, dribble=" + dribble + ": the listener at peer 2 " + stuck.describe()
                + "; peer 3 " + (got ? "was delivered after " + tookMs + " ms" : "was NOT delivered within 12 s")
                + " (handshake bound " + TcpRaftTransport.HANDSHAKE_TIMEOUT_MS + " ms; one connector thread)";
        System.out.println("V14-2 " + detail);
        assertTrue(got && tookMs <= TcpRaftTransport.HANDSHAKE_TIMEOUT_MS + 4_000L,
                "a peer stuck in its handshake delays the dial to another by at most the handshake bound + 4 s: "
                        + detail);
    }

    // ----------------------------------------------------------------------------------------------------------

    private static final class Hold {
        final long startNanos = System.nanoTime();
        final AtomicLong endedAtNanos = new AtomicLong();
        final AtomicLong bytesSent = new AtomicLong();

        long heldMs() {
            long r = endedAtNanos.get();
            return TimeUnit.NANOSECONDS.toMillis((r == 0 ? System.nanoTime() : r) - startNanos);
        }

        String describe() {
            return (endedAtNanos.get() == 0 ? "still held after " : "released after ") + heldMs() + " ms, "
                    + bytesSent.get() + " bytes sent";
        }
    }

    private Hold dribbleIn(int port, byte[] hello, boolean keepDribbling) throws IOException {
        Socket s = new Socket();
        s.connect(new InetSocketAddress("127.0.0.1", port), 2_000);
        sockets.add(s);
        Hold h = new Hold();
        pump(s, hello, keepDribbling ? hello.length - 1 : 5, keepDribbling, h);
        return h;
    }

    /** Accepts one connection, reads its ClientHello, then sends a 16 KiB handshake record a byte at a time. */
    private Hold startDribblingServer(boolean keepDribbling) throws IOException {
        fakePeer = new ServerSocket();
        fakePeer.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        Hold h = new Hold();
        threads.add(Thread.ofPlatform().daemon().name("v14-fake-peer").start(() -> {
            try {
                Socket raw = fakePeer.accept();
                sockets.add(raw);
                byte[] record = new byte[5 + 16_384];
                record[0] = 0x16; // handshake
                record[1] = 0x03;
                record[2] = 0x03;
                record[3] = 0x40; // length 16384
                record[4] = 0x00;
                record[5] = 0x02; // ServerHello ...
                pump(raw, record, keepDribbling ? record.length - 1 : 3, keepDribbling, h);
            } catch (IOException ignored) {
                // the test is over
            }
        }));
        return h;
    }

    private void pump(Socket s, byte[] bytes, int limit, boolean paced, Hold h) throws IOException {
        InputStream in = s.getInputStream();
        OutputStream out = s.getOutputStream();
        threads.add(Thread.ofPlatform().daemon().name("v14-dribble-reader").start(() -> {
            try {
                while (in.read() >= 0) {
                    // drain whatever the other side sends (a ClientHello, on the fake peer)
                }
            } catch (IOException endedByOtherSide) {
                // reset
            }
            h.endedAtNanos.compareAndSet(0, System.nanoTime());
        }));
        threads.add(Thread.ofPlatform().daemon().name("v14-dribble-writer").start(() -> {
            try {
                for (int i = 0; i < limit && h.endedAtNanos.get() == 0; i++) {
                    out.write(bytes[i]);
                    out.flush();
                    h.bytesSent.incrementAndGet();
                    if (paced) {
                        Thread.sleep(DRIBBLE_MS);
                    }
                }
            } catch (IOException | InterruptedException stopped) {
                // the other side closed it, or the test is over
            }
        }));
    }

    private static byte[] clientHello(TlsManager tls, int port) throws Exception {
        SSLEngine engine = tls.peerContext().createSSLEngine("localhost", port);
        engine.setUseClientMode(true);
        engine.beginHandshake();
        ByteBuffer net = ByteBuffer.allocate(engine.getSession().getPacketBufferSize());
        engine.wrap(ByteBuffer.allocate(0), net);
        net.flip();
        byte[] hello = Arrays.copyOf(net.array(), net.limit());
        assertTrue(hello.length > 100 && hello[0] == 0x16, "precondition: a ClientHello record (" + hello.length + ")");
        return hello;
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
