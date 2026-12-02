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
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression test for round-14 finding V14-3 (edge node): {@code EdgeStreamClient.createClientSocket} bounds the whole
 * TLS handshake by {@value EdgeStreamClient#HANDSHAKE_TIMEOUT_MS} ms, however the upstream paces it, so the edge fails
 * over from an upstream stuck in its handshake. The handshake runs through {@code TlsHandshake.completeWithin}, which
 * keeps the per-read timeout and resets the socket once the bound has passed; a per-read timeout alone would let an
 * upstream that sends its handshake record a byte at a time, each within the timeout, hold the edge's one session
 * thread, which tries the endpoints in turn, indefinitely.
 *
 * <p>Endpoints: [a listener that answers with a 16 KiB handshake record dribbled at one byte per 1.2 s, a real TLS
 * server]. Expected: the edge gives the first up at the handshake bound and completes a handshake with the second
 * within the bound + 4 s. Control ({@code dribble = false}): the first sends 3 bytes then stalls; the edge fails over.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class Verify14EdgeClientHandshakeDribbleFindingTest {

    private static final char[] PASS = "changeit".toCharArray();
    private static final long DRIBBLE_MS = 1_200L;
    private static final int NO_SILENCE_DURING_TEST = 400;

    private static Path dir;

    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    private final List<Thread> threads = new CopyOnWriteArrayList<>();
    private final AtomicLong healthyHandshakeAtNanos = new AtomicLong();
    private ServerSocket stuck;
    private SSLServerSocket healthy;
    private EdgeStreamClient client;

    @BeforeAll
    static void fixture() throws Exception {
        dir = Files.createTempDirectory("configd-v14-edge-dribble-");
        for (String who : List.of("server", "client")) {
            keytool("-genkeypair", "-alias", who, "-keyalg", "EC", "-groupname", "secp256r1", "-sigalg",
                    "SHA256withECDSA", "-dname", "CN=" + (who.equals("server") ? "localhost" : "edge-v14") + ",O=t",
                    "-ext", "san=dns:localhost,ip:127.0.0.1", "-storetype", "PKCS12", "-keystore",
                    dir.resolve(who + ".p12").toString(), "-storepass", "changeit", "-keypass", "changeit",
                    "-validity", "1");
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
    void stop() throws InterruptedException {
        // Bounded (JUnit's @Timeout does not cover lifecycle methods): closes on a daemon thread, waited 10 s.
        List<Socket> toClose = new ArrayList<>(sockets);
        List<Thread> toStop = new ArrayList<>(threads);
        EdgeStreamClient c = client;
        ServerSocket a = stuck;
        ServerSocket b = healthy;
        Thread closer = Thread.ofPlatform().daemon().start(() -> {
            toStop.forEach(Thread::interrupt);
            for (Socket s : toClose) {
                try {
                    s.setSoLinger(true, 0);
                    s.close();
                } catch (IOException ignored) {
                }
            }
            for (ServerSocket ss : new ServerSocket[]{a, b}) {
                try {
                    if (ss != null) {
                        ss.close();
                    }
                } catch (IOException ignored) {
                }
            }
            if (c != null) {
                c.close();
            }
        });
        closer.join(10_000);
        assertTrue(!closer.isAlive(), "teardown did not finish within 10 s");
    }

    @ParameterizedTest(name = "dribble={0}")
    @ValueSource(booleans = {false, true})
    void aDribblingUpstreamDoesNotHoldOffFailover(boolean dribble) throws Exception {
        AtomicLong stuckSent = new AtomicLong();
        AtomicLong stuckEndedAt = new AtomicLong();
        startStuck(dribble, stuckSent, stuckEndedAt);
        startHealthy();

        EdgeNodeMetrics metrics = new EdgeNodeMetrics(new MetricsRegistry());
        long start = System.nanoTime();
        client = new EdgeStreamClient(
                List.of(InetSocketAddress.createUnresolved("localhost", stuck.getLocalPort()),
                        InetSocketAddress.createUnresolved("localhost", healthy.getLocalPort())),
                "edge-v14", List.of(), tls("client"), 1L, NO_SILENCE_DURING_TEST, Clock.system(),
                metrics, null, () -> { });
        EdgeClientCore core = new EdgeClientCore(Clock.system(), null, metrics.implausibleCounter(),
                StrongReadKeyClass.DEFAULT, client.sink(), EdgeClientCore.DEFAULT_HEARTBEAT_MS,
                NO_SILENCE_DURING_TEST);
        metrics.bind(core);
        client.start(core);

        long until = start + TimeUnit.SECONDS.toNanos(16);
        while (healthyHandshakeAtNanos.get() == 0 && System.nanoTime() < until) {
            Thread.sleep(50);
        }
        long at = healthyHandshakeAtNanos.get();
        long boundMs = EdgeStreamClient.HANDSHAKE_TIMEOUT_MS + 4_000L;
        String detail = "edge node, dribble=" + dribble + ": the first endpoint sent " + stuckSent.get()
                + " bytes of a handshake record at one per " + DRIBBLE_MS + " ms and "
                + (stuckEndedAt.get() == 0 ? "still holds the edge's handshake" : "was given up "
                + TimeUnit.NANOSECONDS.toMillis(stuckEndedAt.get() - start) + " ms in")
                + "; the healthy second endpoint " + (at == 0 ? "saw no handshake within 16 s"
                : "completed a handshake " + TimeUnit.NANOSECONDS.toMillis(at - start) + " ms in")
                + " (handshake bound " + EdgeStreamClient.HANDSHAKE_TIMEOUT_MS + " ms)";
        System.out.println("V14-3 " + detail);
        assertTrue(at != 0 && at - start <= TimeUnit.MILLISECONDS.toNanos(boundMs),
                "the edge fails over from an upstream stuck in its handshake within the handshake bound + 4 s: "
                        + detail);
    }

    /** Accepts connections, drains each ClientHello, answers with a 16 KiB handshake record a byte at a time. */
    private void startStuck(boolean keepDribbling, AtomicLong sent, AtomicLong endedAt) throws IOException {
        stuck = new ServerSocket();
        stuck.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        threads.add(Thread.ofPlatform().daemon().name("v14-stuck-upstream").start(() -> {
            try {
                Socket raw = stuck.accept(); // the first attempt only: what the test measures
                sockets.add(raw);
                InputStream in = raw.getInputStream();
                OutputStream out = raw.getOutputStream();
                threads.add(Thread.ofPlatform().daemon().start(() -> {
                    try {
                        while (in.read() >= 0) {
                            // the ClientHello
                        }
                    } catch (IOException reset) {
                        // given up
                    }
                    endedAt.compareAndSet(0, System.nanoTime());
                }));
                byte[] record = new byte[5 + 16_384];
                record[0] = 0x16;
                record[1] = 0x03;
                record[2] = 0x03;
                record[3] = 0x40;
                record[5] = 0x02;
                int limit = keepDribbling ? record.length - 1 : 3;
                for (int i = 0; i < limit && endedAt.get() == 0; i++) {
                    out.write(record[i]);
                    out.flush();
                    sent.incrementAndGet();
                    if (keepDribbling) {
                        Thread.sleep(DRIBBLE_MS);
                    }
                }
                while (true) {
                    Socket later = stuck.accept(); // later attempts: hold silently
                    sockets.add(later);
                }
            } catch (IOException | InterruptedException over) {
                // the test is over
            }
        }));
    }

    private void startHealthy() throws Exception {
        healthy = (SSLServerSocket) tls("server").currentContext().getServerSocketFactory().createServerSocket();
        healthy.setNeedClientAuth(true);
        healthy.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        threads.add(Thread.ofPlatform().daemon().name("v14-healthy-upstream").start(() -> {
            try {
                while (true) {
                    SSLSocket s = (SSLSocket) healthy.accept();
                    sockets.add(s);
                    try {
                        s.setSoTimeout(5_000);
                        s.startHandshake();
                        healthyHandshakeAtNanos.compareAndSet(0, System.nanoTime());
                    } catch (IOException refused) {
                        s.close();
                    }
                }
            } catch (IOException closed) {
                // the test is over
            }
        }));
    }

    private static TlsManager tls(String who) throws Exception {
        return new TlsManager(new TlsConfig(dir.resolve(who + ".pem"), dir.resolve(who + ".p12"),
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
