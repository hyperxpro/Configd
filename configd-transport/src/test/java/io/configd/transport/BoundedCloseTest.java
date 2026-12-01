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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link BoundedClose}: graceful where the peer reads, so it gets everything written and a clean end of stream (a
 * TLS close_notify), and a reset only when the graceful close has not finished within its bound.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BoundedCloseTest {

    private static final char[] PASS = "changeit".toCharArray();

    private static Path dir;
    private static SSLContext context;

    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    private ServerSocket listener;

    @BeforeAll
    static void fixture() throws Exception {
        dir = Files.createTempDirectory("configd-bounded-close-");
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

    /**
     * Bounded, unlike the class timeout, which JUnit does not apply to lifecycle methods: these resets are the code
     * under test, so each runs on a thread of its own and is waited for a bounded time, and a broken one fails the run
     * rather than holding it.
     */
    @AfterEach
    @Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void stop() throws Exception {
        List<Thread> resets = new ArrayList<>();
        for (Socket s : sockets) {
            try {
                s.setSoTimeout(0); // else an SSLSocket close waits up to SO_TIMEOUT for a byte from a silent peer
            } catch (IOException alreadyClosed) {
                // nothing to wait for
            }
            resets.add(Thread.ofPlatform().daemon().start(() -> BoundedClose.reset(s)));
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        for (Thread t : resets) {
            t.join(Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
        }
        if (listener != null) {
            listener.close();
        }
        for (Thread t : resets) {
            assertTrue(!t.isAlive(), "BoundedClose.reset did not return within 10 s");
        }
    }

    @ParameterizedTest(name = "tls={0}")
    @ValueSource(booleans = {false, true})
    void aReadingPeerGetsEverythingWrittenThenACleanEnd(boolean tls) throws Exception {
        Socket[] pair = connect(tls, 0);
        Socket local = pair[0];
        Socket peer = pair[1];
        byte[] sent = new byte[256 * 1024];
        Arrays.fill(sent, (byte) 7);
        CompletableFuture<byte[]> received = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try (InputStream in = peer.getInputStream()) {
                byte[] all = in.readNBytes(sent.length);
                received.complete(in.read() == -1 ? all : null);
            } catch (IOException e) {
                received.completeExceptionally(e);
            }
        });
        OutputStream out = local.getOutputStream();
        out.write(sent);
        out.flush();

        BoundedClose.closeWithin(local, 2_000);

        assertTrue(local.isClosed(), "closed");
        byte[] got = received.get(10, TimeUnit.SECONDS); // a reset would fail the read instead
        assertArrayEquals(sent, got, "the peer read every byte, then the end of the stream");
    }

    @Test
    void aWriterStuckOnAPeerThatReadsNothingIsFailedWithinTheBound() throws Exception {
        Socket[] pair = connect(true, 4 * 1024);
        Socket local = pair[0];
        CompletableFuture<IOException> writerFailed = new CompletableFuture<>();
        AtomicLong writes = new AtomicLong();
        Thread.ofPlatform().daemon().start(() -> {
            byte[] chunk = new byte[16 * 1024];
            try {
                OutputStream out = local.getOutputStream();
                while (true) {
                    out.write(chunk);
                    writes.incrementAndGet();
                }
            } catch (IOException e) {
                writerFailed.complete(e);
            }
        });
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        long seen = -1;
        long seenAt = System.nanoTime();
        while (System.nanoTime() - seenAt < TimeUnit.SECONDS.toNanos(1)) {
            assertTrue(System.nanoTime() < deadline, "precondition: the writer blocked within 30 s");
            if (writes.get() != seen) {
                seen = writes.get();
                seenAt = System.nanoTime();
            }
            Thread.sleep(10);
        }
        assertTrue(!writerFailed.isDone(), "precondition: the writer is blocked in a write, not failed");

        long start = System.nanoTime();
        BoundedClose.closeWithin(local, 500);
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertTrue(tookMs < 5_000, "closeWithin(500) took " + tookMs + " ms");
        assertTrue(local.isClosed(), "the socket is reset once the graceful close has not finished within the bound");
        writerFailed.get(10, TimeUnit.SECONDS); // the stuck write fails
    }

    @Test
    void aPlainSocketClosesWithoutAThread() throws Exception {
        Socket[] pair = connect(false, 0);
        assertNull(BoundedClose.startClose(pair[0]));
        assertTrue(pair[0].isClosed());
        assertNull(BoundedClose.startClose(null));
        BoundedClose.closeWithin(null, 1);
        BoundedClose.reset(null);
    }

    /** Returns {local, peer}, the TLS handshake done on both ends when {@code tls}. */
    private Socket[] connect(boolean tls, int peerReceiveBuffer) throws Exception {
        listener = tls ? context.getServerSocketFactory().createServerSocket() : new ServerSocket();
        if (peerReceiveBuffer > 0) {
            listener.setReceiveBufferSize(peerReceiveBuffer);
        }
        listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        CompletableFuture<Socket> accepted = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try {
                Socket s = listener.accept();
                sockets.add(s);
                if (s instanceof SSLSocket ssl) {
                    ssl.startHandshake();
                }
                accepted.complete(s);
            } catch (IOException e) {
                accepted.completeExceptionally(e);
            }
        });
        Socket local = tls ? context.getSocketFactory().createSocket() : new Socket();
        sockets.add(local);
        local.connect(listener.getLocalSocketAddress(), 2_000);
        if (local instanceof SSLSocket ssl) {
            ssl.startHandshake();
        }
        Socket peer = accepted.get(10, TimeUnit.SECONDS);
        if (listener instanceof SSLServerSocket) {
            assertTrue(peer instanceof SSLSocket);
        }
        return new Socket[] {local, peer};
    }

    private static void keytool(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        cmd.addAll(List.of(args));
        int rc = new ProcessBuilder(cmd).redirectErrorStream(true).inheritIO().start().waitFor();
        assertTrue(rc == 0, "keytool failed: " + cmd);
    }
}
