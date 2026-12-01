package io.configd.edge.node;

import io.configd.common.Clock;
import io.configd.edge.EdgeClientCore;
import io.configd.edge.StrongReadKeyClass;
import io.configd.observability.MetricsRegistry;
import io.configd.transport.TlsConfig;
import io.configd.transport.TlsManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-12 properties of {@code EdgeStreamClient}'s TLS-over-{@code CountingSocket} layering (#112, 9fc36ed): the
 * layered socket still verifies the server's hostname, sends SNI, honours the configured protocol and cipher suites,
 * and a failed handshake closes the plain socket underneath (no descriptor per retry).
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class Verify12EdgeLayeredTlsPropertyTest {

    private static final char[] PASS = "changeit".toCharArray();
    private static final int NO_SILENCE_DURING_TEST = 400;

    private static Path dir;

    private final List<Socket> serverSide = new CopyOnWriteArrayList<>();
    private final AtomicInteger attempts = new AtomicInteger();
    private final AtomicInteger handshakes = new AtomicInteger();
    private final List<String> seen = new CopyOnWriteArrayList<>();
    private SSLServerSocket server;
    private EdgeStreamClient client;

    @BeforeAll
    static void fixture() throws Exception {
        dir = Files.createTempDirectory("configd-v12-edge-layered-");
        genKeyPair("server", "CN=localhost,O=configd-test",
                "san=dns:localhost,dns:localhost.localdomain,ip:127.0.0.1,ip:::1");
        genKeyPair("wrong", "CN=other.example,O=configd-test", "san=dns:other.example");
        genKeyPair("client", "CN=edge-v12-layered,O=configd-test", "san=dns:localhost,ip:127.0.0.1");
        for (String who : List.of("server", "wrong", "client")) {
            keytool("-exportcert", "-alias", who, "-keystore", dir.resolve(who + ".p12").toString(), "-storepass",
                    "changeit", "-rfc", "-file", dir.resolve(who + ".pem").toString());
            keytool("-importcert", "-alias", who, "-file", dir.resolve(who + ".pem").toString(), "-keystore",
                    dir.resolve("trust.p12").toString(), "-storepass", "changeit", "-storetype", "PKCS12",
                    "-noprompt");
        }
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
        if (client != null) {
            Thread closer = Thread.ofPlatform().daemon().start(client::close);
            closer.join(10_000);
        }
        for (Socket s : serverSide) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
        if (server != null) {
            server.close();
        }
    }

    /**
     * A server whose certificate does not name the endpoint is refused by the edge (HTTPS endpoint identification on
     * the layered socket), and every refused handshake closes the plain socket under it: the edge's descriptors stay
     * flat over the retries. Control: the server's own certificate names 127.0.0.1 and the handshake completes.
     */
    @ParameterizedTest(name = "serverCert={0}")
    @ValueSource(strings = {"server", "wrong"})
    void theLayeredSocketVerifiesTheHostAndClosesOnAFailedHandshake(String serverCert) throws Exception {
        startServer(serverCert, List.of("TLS_AES_256_GCM_SHA384", "TLS_AES_128_GCM_SHA256"));
        long fdsBefore = openSockets();
        startClient("127.0.0.1", List.of("TLS_AES_256_GCM_SHA384"));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        int wantAttempts = "wrong".equals(serverCert) ? 4 : 1;
        while ((attempts.get() < wantAttempts || ("server".equals(serverCert) && handshakes.get() == 0))
                && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        if ("server".equals(serverCert)) {
            assertTrue(handshakes.get() >= 1, "control: the handshake with the endpoint's own certificate completes");
            return;
        }
        assertTrue(attempts.get() >= wantAttempts, "precondition: the edge retried (" + attempts.get() + ")");
        assertEquals(0, handshakes.get(), "a server certificate that does not name 127.0.0.1 must be refused: "
                + seen);
        Thread.sleep(500);
        long grown = openSockets() - fdsBefore;
        // At most the attempt in flight: one edge-side and one server-side socket.
        assertTrue(grown <= 2, "after " + attempts.get() + " refused handshakes the process holds " + grown
                + " more sockets: the plain socket under a failed TLS handshake is not closed");
    }

    /**
     * SNI carries the endpoint's host name, and the configured cipher suite is the one negotiated. The JDK sends SNI
     * only for a dotted host name, so the endpoint is {@code localhost.localdomain} (::1 in this box's hosts file).
     */
    @Test
    void sniAndCipherSuiteSurviveTheLayering() throws Exception {
        InetAddress v6 = InetAddress.getByName("localhost.localdomain");
        startServer("server", List.of("TLS_AES_256_GCM_SHA384", "TLS_AES_128_GCM_SHA256"), v6);
        startClient("localhost.localdomain", List.of("TLS_AES_128_GCM_SHA256"));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (handshakes.get() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(handshakes.get() >= 1, "precondition: handshake completed " + seen);
        assertTrue(seen.get(0).contains("sni=[localhost.localdomain]"), "SNI names the endpoint host: " + seen);
        assertTrue(seen.get(0).contains("cipher=TLS_AES_128_GCM_SHA256"),
                "the edge's configured cipher suite is negotiated over the layered socket: " + seen);
    }

    private void startServer(String cert, List<String> ciphers) throws Exception {
        startServer(cert, ciphers, InetAddress.getByName("127.0.0.1"));
    }

    private void startServer(String cert, List<String> ciphers, InetAddress bind) throws Exception {
        server = (SSLServerSocket) tls(cert, ciphers).currentContext().getServerSocketFactory().createServerSocket();
        server.setNeedClientAuth(true);
        server.bind(new InetSocketAddress(bind, 0));
        Thread.ofPlatform().daemon().name("v12-layered-accept").start(() -> {
            try {
                while (true) {
                    SSLSocket s = (SSLSocket) server.accept();
                    serverSide.add(s);
                    attempts.incrementAndGet();
                    try {
                        s.setSoTimeout(5_000);
                        s.startHandshake();
                        List<String> sni = new ArrayList<>();
                        for (SNIServerName n : ((ExtendedSSLSession) s.getSession()).getRequestedServerNames()) {
                            sni.add(n instanceof SNIHostName h ? h.getAsciiName() : n.toString());
                        }
                        seen.add("sni=" + sni + " cipher=" + s.getSession().getCipherSuite());
                        handshakes.incrementAndGet();
                    } catch (IOException refused) {
                        seen.add("refused: " + refused);
                        s.close();
                        serverSide.remove(s);
                    }
                }
            } catch (IOException closed) {
                // the test is over
            }
        });
    }

    private void startClient(String host, List<String> ciphers) throws Exception {
        EdgeNodeMetrics metrics = new EdgeNodeMetrics(new MetricsRegistry());
        client = new EdgeStreamClient(
                List.of(InetSocketAddress.createUnresolved(host, server.getLocalPort())),
                "edge-v12-layered", List.of(), tls("client", ciphers), 1L, NO_SILENCE_DURING_TEST, Clock.system(),
                metrics, null, () -> { });
        EdgeClientCore core = new EdgeClientCore(Clock.system(), null, metrics.implausibleCounter(),
                StrongReadKeyClass.DEFAULT, client.sink(), EdgeClientCore.DEFAULT_HEARTBEAT_MS,
                NO_SILENCE_DURING_TEST);
        metrics.bind(core);
        client.start(core);
    }

    private static long openSockets() throws IOException {
        long n = 0;
        try (var fds = Files.list(Path.of("/proc/self/fd"))) {
            for (Path p : (Iterable<Path>) fds::iterator) {
                try {
                    if (Files.readSymbolicLink(p).toString().startsWith("socket:")) {
                        n++;
                    }
                } catch (IOException gone) {
                    // closed meanwhile
                }
            }
        }
        return n;
    }

    private static TlsManager tls(String who, List<String> ciphers) throws Exception {
        return new TlsManager(new TlsConfig(dir.resolve(who + ".pem"), dir.resolve(who + ".p12"),
                dir.resolve("trust.p12"), true, ciphers, List.of("TLSv1.3"), PASS));
    }

    private static void genKeyPair(String alias, String dname, String san) throws Exception {
        keytool("-genkeypair", "-alias", alias, "-keyalg", "EC", "-groupname", "secp256r1", "-sigalg",
                "SHA256withECDSA", "-dname", dname, "-ext", san, "-storetype", "PKCS12", "-keystore",
                dir.resolve(alias + ".p12").toString(), "-storepass", "changeit", "-keypass", "changeit",
                "-validity", "1");
    }

    private static void keytool(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        cmd.addAll(List.of(args));
        int rc = new ProcessBuilder(cmd).redirectErrorStream(true).inheritIO().start().waitFor();
        assertTrue(rc == 0, "keytool failed: " + cmd);
    }
}
