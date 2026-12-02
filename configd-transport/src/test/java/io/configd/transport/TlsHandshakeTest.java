package io.configd.transport;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link TlsHandshake#completeWithin}: a handshake is bounded in all, however the peer paces it; one that completes
 * cancels its deadline and is never reset afterwards; one that does not is reset and fails with a
 * {@link SocketTimeoutException}; a handshake that fails on its own reports its own failure.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TlsHandshakeTest {

    private static final char[] PASS = "changeit".toCharArray();
    /** Long enough that a deadline the helper failed to cancel is still pending when the test looks. */
    private static final int NEVER_DUE_MS = 60_000;

    private static Path dir;
    private static SSLContext context;

    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    private final List<Thread> threads = new CopyOnWriteArrayList<>();
    private ServerSocket listener;

    @BeforeAll
    static void fixture() throws Exception {
        dir = Files.createTempDirectory("configd-tls-handshake-");
        Path ks = dir.resolve("node.p12");
        keytool("-genkeypair", "-alias", "node", "-keyalg", "EC", "-groupname", "secp256r1", "-sigalg",
                "SHA256withECDSA", "-dname", "CN=localhost,O=configd-test", "-ext", "san=dns:localhost,ip:127.0.0.1",
                "-storetype", "PKCS12", "-keystore", ks.toString(), "-storepass", "changeit", "-keypass", "changeit",
                "-validity", "1");
        keytool("-exportcert", "-alias", "node", "-keystore", ks.toString(), "-storepass", "changeit", "-rfc",
                "-file", dir.resolve("node.pem").toString());
        keytool("-importcert", "-alias", "node", "-file", dir.resolve("node.pem").toString(), "-keystore",
                dir.resolve("trust.p12").toString(), "-storepass", "changeit", "-storetype", "PKCS12", "-noprompt");
        context = new TlsManager(new TlsConfig(dir.resolve("node.pem"), ks, dir.resolve("trust.p12"), false,
                List.of("TLS_AES_256_GCM_SHA384"), List.of("TLSv1.3"), PASS)).currentContext();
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
        ServerSocket l = listener;
        Thread closer = Thread.ofPlatform().daemon().start(() -> {
            toStop.forEach(Thread::interrupt);
            for (Socket s : toClose) {
                try {
                    s.setSoTimeout(0);
                    s.setSoLinger(true, 0);
                    s.close();
                } catch (IOException ignored) {
                }
            }
            if (l != null) {
                try {
                    l.close();
                } catch (IOException ignored) {
                }
            }
        });
        closer.join(10_000);
        assertTrue(!closer.isAlive(), "teardown did not finish within 10 s");
    }

    @Test
    void aHandshakeThatCompletesCancelsItsDeadline() throws Exception {
        startEchoServer();
        for (int i = 0; i < 20; i++) {
            SSLSocket s = dial();
            TlsHandshake.completeWithin(s, NEVER_DUE_MS);
            assertEquals(NEVER_DUE_MS, s.getSoTimeout(), "the read timeout is left at the bound");
            assertTrue(echoes(s), "handshake " + i + " left a working connection");
        }
        assertNoDeadlinePending();
        assertFalse(Thread.currentThread().isInterrupted(), "the caller is not interrupted");
    }

    @Test
    void aCompletedHandshakeIsNotResetWhenItsDeadlineWouldHaveFallenDue() throws Exception {
        startEchoServer();
        SSLSocket s = dial();
        TlsHandshake.completeWithin(s, 300);
        Thread.sleep(900);
        assertFalse(s.isClosed(), "not closed");
        assertTrue(echoes(s), "the connection still works three times the bound after the handshake");
    }

    /**
     * The peer answers the ClientHello with a 16 KiB handshake record a byte every 150 ms, inside the per-read timeout
     * ({@code dribble}), or sends 3 bytes and stalls. Either way the handshake ends at the 1 s bound.
     */
    @ParameterizedTest(name = "dribble={0}")
    @ValueSource(booleans = {false, true})
    void aPeerPacingItsHandshakeIsGivenUpAtTheBound(boolean dribble) throws Exception {
        AtomicLong peerEndedAt = new AtomicLong();
        AtomicLong sent = new AtomicLong();
        startPacingServer(dribble, sent, peerEndedAt);
        SSLSocket s = dial();
        long start = System.nanoTime();
        IOException e = assertThrows(IOException.class, () -> TlsHandshake.completeWithin(s, 1_000));
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        String detail = "dribble=" + dribble + ": " + e + " after " + tookMs + " ms, the peer having sent " + sent.get()
                + " bytes";
        assertInstanceOf(SocketTimeoutException.class, e, detail);
        assertTrue(tookMs >= 900 && tookMs <= 3_000, "given up at the 1 s bound: " + detail);
        if (dribble) {
            assertTrue(sent.get() >= 4, "precondition: the peer kept sending: " + detail);
        }
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (peerEndedAt.get() == 0 && System.nanoTime() < until) {
            Thread.sleep(10);
        }
        assertTrue(peerEndedAt.get() != 0, "the peer sees the connection end: " + detail);
        assertTrue(s.isClosed(), "the socket is closed: " + detail);
        assertFalse(Thread.currentThread().isInterrupted(), "the caller is not interrupted");
    }

    @Test
    void aHandshakeThatFailsOnItsOwnReportsItsOwnFailure() throws Exception {
        listener = new ServerSocket();
        listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        threads.add(Thread.ofPlatform().daemon().start(() -> {
            try {
                Socket raw = listener.accept();
                sockets.add(raw);
                raw.getOutputStream().write("HTTP/1.1 400 Bad Request\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                raw.getOutputStream().flush();
            } catch (IOException over) {
                // the test is over
            }
        }));
        SSLSocket s = dial();
        IOException e = assertThrows(IOException.class, () -> TlsHandshake.completeWithin(s, NEVER_DUE_MS));
        assertFalse(e instanceof SocketTimeoutException, "the handshake's own failure, not a timeout: " + e);
        assertNoDeadlinePending();
    }

    @Test
    void aNonPositiveBoundIsRefused() throws Exception {
        startEchoServer();
        SSLSocket s = dial();
        assertThrows(IllegalArgumentException.class, () -> TlsHandshake.completeWithin(s, 0));
        assertNoDeadlinePending();
    }

    /**
     * Bounds around the handshake's own duration, so the handshake and its deadline finish at about the same instant.
     * Whichever wins, exactly one outcome: the call returns and the connection keeps working once the deadline has
     * passed, or it throws and the socket is closed.
     */
    @Test
    void aHandshakeEndingAsItsDeadlineFallsDueHasExactlyOneOutcome() throws Exception {
        startEchoServer();
        long[] warm = new long[15];
        for (int i = -30; i < warm.length; i++) { // the first 30 only warm up
            SSLSocket s = dial();
            long t0 = System.nanoTime();
            TlsHandshake.completeWithin(s, NEVER_DUE_MS);
            if (i >= 0) {
                warm[i] = System.nanoTime() - t0;
            }
            s.close();
        }
        Arrays.sort(warm);
        int medianMs = (int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(warm[warm.length / 2]));
        long seed = Long.getLong("tlshs.seed", System.nanoTime());
        Random rnd = new Random(seed);
        int completed = 0;
        int timedOut = 0;
        List<String> violations = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            int boundMs = Math.max(1, medianMs / 2 + rnd.nextInt(medianMs + 1));
            SSLSocket s = dial();
            long start = System.nanoTime();
            try {
                TlsHandshake.completeWithin(s, boundMs);
                completed++;
                long dueAt = start + TimeUnit.MILLISECONDS.toNanos(boundMs + 20L);
                while (System.nanoTime() < dueAt) {
                    Thread.sleep(1);
                }
                if (s.isClosed() || !echoes(s)) {
                    violations.add("trial " + i + " (bound " + boundMs + " ms): completed, then reset");
                }
            } catch (IOException e) {
                timedOut++;
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (!s.isClosed() && System.nanoTime() < until) {
                    Thread.sleep(1);
                }
                // The deadline's failure comes with the reset; one the handshake found itself (its read timeout)
                // leaves the close to the caller.
                boolean deadlineFired = e instanceof SocketTimeoutException && e.getMessage() != null
                        && e.getMessage().startsWith("TLS handshake did not complete");
                if (deadlineFired && !s.isClosed()) {
                    violations.add("trial " + i + " (bound " + boundMs + " ms): timed out, socket not reset");
                }
                s.close();
            }
            if (Thread.currentThread().isInterrupted()) {
                violations.add("trial " + i + ": the caller was interrupted");
            }
        }
        String detail = "seed=" + seed + ", median handshake " + medianMs + " ms: " + completed + " completed, "
                + timedOut + " timed out; violations " + violations;
        System.out.println("TlsHandshake race " + detail);
        assertTrue(violations.isEmpty(), detail);
        assertNoDeadlinePending();
    }

    // ----------------------------------------------------------------------------------------------------------

    private SSLSocket dial() throws IOException {
        SSLSocket s = (SSLSocket) context.getSocketFactory().createSocket();
        sockets.add(s);
        s.connect(listener.getLocalSocketAddress(), 2_000);
        return s;
    }

    /** One byte written and the same byte read back, within 2 s. */
    private static boolean echoes(SSLSocket s) {
        try {
            s.setSoTimeout(2_000);
            s.getOutputStream().write(42);
            s.getOutputStream().flush();
            return s.getInputStream().read() == 42;
        } catch (IOException e) {
            return false;
        }
    }

    /** A TLS server that completes each handshake and echoes every byte. */
    private void startEchoServer() throws IOException {
        SSLServerSocket l = (SSLServerSocket) context.getServerSocketFactory().createServerSocket();
        l.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        listener = l;
        threads.add(Thread.ofPlatform().daemon().name("tls-hs-echo-accept").start(() -> {
            try {
                while (true) {
                    Socket a = l.accept();
                    sockets.add(a);
                    Thread.ofVirtual().start(() -> {
                        try (a) {
                            InputStream in = a.getInputStream();
                            OutputStream out = a.getOutputStream();
                            for (int b; (b = in.read()) >= 0; ) {
                                out.write(b);
                                out.flush();
                            }
                        } catch (IOException ended) {
                            // the client gave up or closed
                        }
                    });
                }
            } catch (IOException closed) {
                // the test is over
            }
        }));
    }

    /** Reads the ClientHello and answers with a 16 KiB handshake record, a byte at a time or 3 bytes then nothing. */
    private void startPacingServer(boolean dribble, AtomicLong sent, AtomicLong endedAt) throws IOException {
        listener = new ServerSocket();
        listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        threads.add(Thread.ofPlatform().daemon().name("tls-hs-pacer").start(() -> {
            try {
                Socket raw = listener.accept();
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
                int limit = dribble ? record.length - 1 : 3;
                for (int i = 0; i < limit && endedAt.get() == 0; i++) {
                    out.write(record[i]);
                    out.flush();
                    sent.incrementAndGet();
                    if (dribble) {
                        Thread.sleep(150);
                    }
                }
            } catch (IOException | InterruptedException over) {
                // the test is over
            }
        }));
    }

    private static void assertNoDeadlinePending() throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (TlsHandshake.pendingDeadlines() > 0 && System.nanoTime() < until) {
            Thread.sleep(10);
        }
        assertEquals(0, TlsHandshake.pendingDeadlines(), "every settled handshake's deadline has left the queue");
    }

    private static void keytool(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        cmd.addAll(List.of(args));
        int rc = new ProcessBuilder(cmd).redirectErrorStream(true).inheritIO().start().waitFor();
        assertTrue(rc == 0, "keytool failed: " + cmd);
    }
}
