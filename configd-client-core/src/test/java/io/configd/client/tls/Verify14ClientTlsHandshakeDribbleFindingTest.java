package io.configd.client.tls;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression test for round-14 finding V14-3 (driver): {@link ClientTls#connect} bounds the whole TLS handshake by
 * {@code handshakeTimeoutMs} ({@code HostileServerLimits.handshakeTimeoutMs}), however the server paces it. The handshake
 * runs through {@code TlsHandshake.completeWithin}, which keeps the per-read timeout and resets the socket once the
 * bound has passed; a per-read timeout alone would let a hostile server that sends its handshake record a byte at a
 * time, each within the timeout, hold the driver's connect indefinitely.
 *
 * <p>Server: answers the ClientHello with a 16 KiB handshake record at one byte per 1.2 s. Expected: {@code connect}
 * fails within {@code handshakeTimeoutMs} (2 s) + 4 s. Control ({@code dribble = false}): 3 bytes, then a stall; it
 * fails at the timeout.
 */
@Timeout(value = 90, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class Verify14ClientTlsHandshakeDribbleFindingTest {

    private static final char[] PASS = "changeit".toCharArray();
    private static final long DRIBBLE_MS = 1_200L;
    private static final int HANDSHAKE_TIMEOUT_MS = 2_000;

    private static Path dir;

    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    private final List<Thread> threads = new CopyOnWriteArrayList<>();
    private ServerSocket server;

    @BeforeAll
    static void fixture() throws Exception {
        dir = Files.createTempDirectory("configd-v14-clienttls-");
        keytool("-genkeypair", "-alias", "server", "-keyalg", "EC", "-groupname", "secp256r1", "-sigalg",
                "SHA256withECDSA", "-dname", "CN=localhost,O=t", "-ext", "san=dns:localhost,ip:127.0.0.1",
                "-storetype", "PKCS12", "-keystore", dir.resolve("server.p12").toString(), "-storepass", "changeit",
                "-keypass", "changeit", "-validity", "1");
        keytool("-exportcert", "-alias", "server", "-keystore", dir.resolve("server.p12").toString(), "-storepass",
                "changeit", "-rfc", "-file", dir.resolve("server.pem").toString());
        keytool("-importcert", "-alias", "server", "-file", dir.resolve("server.pem").toString(), "-keystore",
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
        List<Thread> toStop = new ArrayList<>(threads);
        ServerSocket ss = server;
        Thread closer = Thread.ofPlatform().daemon().start(() -> {
            toStop.forEach(Thread::interrupt);
            for (Socket s : toClose) {
                try {
                    s.setSoLinger(true, 0);
                    s.close();
                } catch (IOException ignored) {
                }
            }
            try {
                if (ss != null) {
                    ss.close();
                }
            } catch (IOException ignored) {
            }
        });
        closer.join(10_000);
        assertTrue(!closer.isAlive(), "teardown did not finish within 10 s");
    }

    @ParameterizedTest(name = "dribble={0}")
    @ValueSource(booleans = {false, true})
    void aHostileServerCannotStretchTheHandshakePastItsTimeout(boolean dribble) throws Exception {
        AtomicLong sent = new AtomicLong();
        startServer(dribble, sent);
        ClientTls tls = ClientTls.trustOnly(dir.resolve("trust.p12"), PASS);
        long start = System.nanoTime();
        CompletableFuture<String> outcome = new CompletableFuture<>();
        threads.add(Thread.ofPlatform().daemon().name("v14-driver-connect").start(() -> {
            try {
                Socket s = tls.connect("localhost", server.getLocalPort(), 1_000, HANDSHAKE_TIMEOUT_MS);
                sockets.add(s);
                outcome.complete("connected");
            } catch (IOException e) {
                outcome.complete("failed: " + e);
            }
        }));
        String result;
        try {
            result = outcome.get(16, TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException stillIn) {
            result = "still in the handshake";
        }
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        String detail = "driver ClientTls.connect, dribble=" + dribble + ": " + result + " after " + tookMs
                + " ms, the server having sent " + sent.get() + " bytes at one per " + DRIBBLE_MS
                + " ms (handshakeTimeoutMs " + HANDSHAKE_TIMEOUT_MS + ")";
        System.out.println("V14-3 " + detail);
        assertTrue(result.startsWith("failed") && tookMs <= HANDSHAKE_TIMEOUT_MS + 4_000L,
                "connect gives up a handshake within handshakeTimeoutMs + 4 s however the server paces it: "
                        + detail);
    }

    private void startServer(boolean keepDribbling, AtomicLong sent) throws IOException {
        server = new ServerSocket();
        server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        threads.add(Thread.ofPlatform().daemon().name("v14-hostile-server").start(() -> {
            try {
                Socket raw = server.accept();
                sockets.add(raw);
                InputStream in = raw.getInputStream();
                OutputStream out = raw.getOutputStream();
                AtomicLong ended = new AtomicLong();
                threads.add(Thread.ofPlatform().daemon().start(() -> {
                    try {
                        while (in.read() >= 0) {
                            // the ClientHello
                        }
                    } catch (IOException reset) {
                        // given up
                    }
                    ended.set(1);
                }));
                byte[] record = new byte[5 + 16_384];
                record[0] = 0x16;
                record[1] = 0x03;
                record[2] = 0x03;
                record[3] = 0x40;
                record[5] = 0x02;
                int limit = keepDribbling ? record.length - 1 : 3;
                for (int i = 0; i < limit && ended.get() == 0; i++) {
                    out.write(record[i]);
                    out.flush();
                    sent.incrementAndGet();
                    if (keepDribbling) {
                        Thread.sleep(DRIBBLE_MS);
                    }
                }
            } catch (IOException | InterruptedException over) {
                // the test is over
            }
        }));
    }

    private static void keytool(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        cmd.addAll(List.of(args));
        int rc = new ProcessBuilder(cmd).redirectErrorStream(true).inheritIO().start().waitFor();
        assertTrue(rc == 0, "keytool failed: " + cmd);
    }
}
