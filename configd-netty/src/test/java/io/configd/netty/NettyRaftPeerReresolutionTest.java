package io.configd.netty;

import io.configd.common.NodeId;
import io.configd.transport.FrameCodec;
import io.configd.transport.MessageType;
import io.configd.transport.TlsConfig;
import io.configd.transport.TlsManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every dial of the Netty Raft transport resolves the peer's configured host name afresh: a peer that moves to a new
 * address (a rescheduled pod behind a headless service) is reached there, not at the address its name had when the
 * node started.
 * <p>
 * The test resolver ({@link NettySlowDnsResolverProvider}) maps {@code peer-3.test} to 127.0.0.1, where peer 3
 * listens, and the node connects to it. Peer 3 then stops, the name moves to 127.0.0.2 and peer 3 starts there on the
 * same port; the node reaches it within the reconnect backoff plus a margin. The node is given the peer as
 * {@code new InetSocketAddress(name, port)}, resolved when it is built, as the server configuration used to do: the
 * transport used to dial the address resolved then for good. Over TLS the certificate names {@code peer-3.test} and no
 * address, so the moved peer is verified by the configured name.
 */
@Timeout(value = 90, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class NettyRaftPeerReresolutionTest {

    private static final char[] PASS = "changeit".toCharArray();
    private static final String NAME = "peer-3.test";
    /** Reconnect backoff accrued while the peer moves (well under 2 s), plus connect, handshake and scheduling slack. */
    private static final long REACH_BOUND_MS = 6_000L;

    private static Path dir;

    private final List<NettyRaftTransport> transports = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void fixture() throws Exception {
        dir = Files.createTempDirectory("configd-netty-reresolve-");
        Path ks = dir.resolve("node.p12");
        keytool("-genkeypair", "-alias", "node", "-keyalg", "EC", "-groupname", "secp256r1", "-sigalg",
                "SHA256withECDSA", "-dname", "CN=localhost,O=configd-test", "-ext", "san=dns:localhost,dns:" + NAME,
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
        List<NettyRaftTransport> toShut = new ArrayList<>(transports);
        Thread closer = Thread.ofPlatform().daemon().start(() -> toShut.forEach(NettyRaftTransport::close));
        closer.join(10_000);
        assertTrue(!closer.isAlive(), "teardown did not finish within 10 s");
    }

    @ParameterizedTest(name = "tls={0}")
    @ValueSource(booleans = {false, true})
    void aPeerThatMovesIsDialedAtItsNewAddress(boolean tls) throws Exception {
        InetAddress first = InetAddress.getByName("127.0.0.1");
        InetAddress second = InetAddress.getByName("127.0.0.2");
        NettySlowDnsResolverProvider.map(NAME, first);
        CountDownLatch reachedFirst = new CountDownLatch(1);
        NettyRaftTransport peerAtFirst = new NettyRaftTransport(NodeId.of(3), new InetSocketAddress(first, 0), Map.of(),
                tls(tls), msg -> reachedFirst.countDown());
        transports.add(peerAtFirst);
        peerAtFirst.start();
        int port = peerAtFirst.localPort();

        NettyRaftTransport node = new NettyRaftTransport(NodeId.of(1), new InetSocketAddress("127.0.0.1", 0),
                Map.of(NodeId.of(3), new InetSocketAddress(NAME, port)), tls(tls), msg -> { });
        transports.add(node);
        node.start();
        assertTrue(sendUntil(node, reachedFirst, 20_000L), "precondition: the node reached peer 3 at " + first);

        peerAtFirst.close();
        NettySlowDnsResolverProvider.map(NAME, second);
        assertEquals(second, InetAddress.getByName(NAME), "precondition: the moved name is not answered from a cache");
        CountDownLatch reachedSecond = new CountDownLatch(1);
        NettyRaftTransport peerAtSecond = new NettyRaftTransport(NodeId.of(3), new InetSocketAddress(second, port),
                Map.of(), tls(tls), msg -> reachedSecond.countDown());
        transports.add(peerAtSecond);
        peerAtSecond.start();

        long movedAt = System.nanoTime();
        boolean reached = sendUntil(node, reachedSecond, 20_000L);
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - movedAt);
        String detail = "tls=" + tls + ": peer 3 moved from " + first.getHostAddress() + " to "
                + second.getHostAddress() + " and was " + (reached ? "reached there after " + tookMs + " ms"
                : "NOT reached there within 20 s") + " (bound " + REACH_BOUND_MS + " ms)";
        System.out.println("reresolve-netty " + detail);
        assertTrue(reached && tookMs <= REACH_BOUND_MS, detail);
    }

    private static boolean sendUntil(NettyRaftTransport node, CountDownLatch reached, long withinMs)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(withinMs);
        while (System.nanoTime() < deadline) {
            node.send(NodeId.of(3), new FrameCodec.Frame(MessageType.APPEND_ENTRIES, 1, 1L, new byte[16]));
            if (reached.await(100, TimeUnit.MILLISECONDS)) {
                return true;
            }
        }
        return false;
    }

    private static TlsManager tls(boolean tls) throws Exception {
        return tls ? new TlsManager(new TlsConfig(dir.resolve("node.pem"), dir.resolve("node.p12"),
                dir.resolve("trust.p12"), true, List.of("TLS_AES_256_GCM_SHA384"), List.of("TLSv1.3"), PASS)) : null;
    }

    private static void keytool(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        cmd.addAll(List.of(args));
        int rc = new ProcessBuilder(cmd).redirectErrorStream(true).inheritIO().start().waitFor();
        assertTrue(rc == 0, "keytool failed: " + cmd);
    }
}
