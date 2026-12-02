package io.configd.transport;

import io.configd.common.NodeId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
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

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V15-4: the Raft connector's per-dial bound of RFC 06 F13-7 leaves the name lookup out.
 * <p>
 * F13-7: "every dial of the JDK transport runs on one connector thread, so a listener at a peer's address that accepts
 * and then stalls or paces its handshake delays the dial to every other peer by at most the connect timeout plus the
 * handshake timeout (3 s) per dial". {@code TcpRaftTransport.createClientSocket} builds
 * {@code new InetSocketAddress(address.getHostString(), port)} on that thread, which resolves the peer's name with no
 * bound of its own: {@code CONNECT_TIMEOUT_MS} applies to the TCP connect after it. A peer whose name the resolver does
 * not answer for (a resolver timeout is 5 s per attempt and server under glibc's defaults) holds the connector for the
 * whole lookup, on every dial (a failed lookup is cached for only 10 s), and every other peer's dial waits behind it.
 * <p>
 * The test resolver ({@link Verify15SlowDnsResolverProvider}) fails names under {@code .v15-slow.invalid} after 10 s.
 * Peer 2 is such a name; peer 3 is a real node. Expected per F13-7: peer 3 is reached within 3 s + 3 s of slack.
 * Control ({@code slow = false}): peer 2's name fails at once, as an NXDOMAIN does.
 */
@Tag("verify15-finding")
@Timeout(value = 90, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class Verify15RaftConnectorDnsFindingTest {

    private static final char[] PASS = "changeit".toCharArray();

    private static Path dir;

    private final List<TcpRaftTransport> transports = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void fixture() throws Exception {
        dir = Files.createTempDirectory("configd-v15-raft-dns-");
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
        List<TcpRaftTransport> toShut = new ArrayList<>(transports);
        Thread closer = Thread.ofPlatform().daemon().start(() -> toShut.forEach(TcpRaftTransport::close));
        closer.join(10_000);
        assertTrue(!closer.isAlive(), "teardown did not finish within 10 s");
    }

    @ParameterizedTest(name = "slow={0}")
    @ValueSource(booleans = {true, false})
    void aPeerWhoseNameDoesNotResolveDelaysTheDialToAnotherByAtMostTheDialBound(boolean slow) throws Exception {
        String name = "peer2-" + System.nanoTime() + (slow
                ? Verify15SlowDnsResolverProvider.SLOW_SUFFIX : Verify15SlowDnsResolverProvider.FAST_SUFFIX);
        long t0 = System.nanoTime();
        boolean resolverInstalled;
        try {
            InetAddress.getByName("probe-" + System.nanoTime() + Verify15SlowDnsResolverProvider.FAST_SUFFIX);
            resolverInstalled = false;
        } catch (java.net.UnknownHostException expected) {
            resolverInstalled = expected.getMessage().contains("no such name");
        }
        assertTrue(resolverInstalled && System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(2),
                "precondition: the test resolver is installed");

        TlsManager tls = tlsManager();
        CountDownLatch delivered = new CountDownLatch(1);
        TcpRaftTransport three = new TcpRaftTransport(NodeId.of(3), new InetSocketAddress("127.0.0.1", 0), Map.of(),
                tls, msg -> delivered.countDown());
        transports.add(three);
        three.start();
        TcpRaftTransport one = new TcpRaftTransport(NodeId.of(1), new InetSocketAddress("127.0.0.1", 0),
                Map.of(NodeId.of(2), InetSocketAddress.createUnresolved(name, 9),
                        NodeId.of(3), new InetSocketAddress("localhost", three.localPort())),
                tls, msg -> { });
        transports.add(one);
        one.start();
        long dialAt = System.nanoTime();
        one.send(NodeId.of(2), new FrameCodec.Frame(MessageType.APPEND_ENTRIES, 1, 1L, new byte[16]));
        Thread.sleep(200);
        boolean got = false;
        while (!got && System.nanoTime() - dialAt < TimeUnit.SECONDS.toNanos(20)) {
            one.send(NodeId.of(3), new FrameCodec.Frame(MessageType.APPEND_ENTRIES, 1, 1L, new byte[16]));
            got = delivered.await(250, TimeUnit.MILLISECONDS);
        }
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - dialAt);
        long boundMs = TcpRaftTransport.CONNECT_TIMEOUT_MS + TcpRaftTransport.HANDSHAKE_TIMEOUT_MS + 3_000L;
        String detail = "slow=" + slow + ": peer 2 (" + name + ") dialed first; peer 3 " + (got
                ? "reached after " + tookMs + " ms" : "NOT reached within 20 s") + " (F13-7 per-dial bound "
                + (TcpRaftTransport.CONNECT_TIMEOUT_MS + TcpRaftTransport.HANDSHAKE_TIMEOUT_MS) + " ms, + 3 s slack)";
        System.out.println("V15-4 " + detail);
        assertTrue(got && tookMs <= boundMs, "a dial holds the connector at most connect + handshake: " + detail);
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
