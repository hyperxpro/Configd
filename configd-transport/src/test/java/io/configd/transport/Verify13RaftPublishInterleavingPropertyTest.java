package io.configd.transport;

import io.configd.common.NodeId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.io.InputStream;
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
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-13 property tests for the #113 {@code PeerConnection} publish/close protocol of {@link TcpRaftTransport}.
 *
 * <ul>
 *   <li>Whatever point of an outbound dial {@code close()} lands on (before the TCP accept, inside a TLS handshake of
 *       random length, after the reader and writer started), {@code close()} returns within its bound and the peer
 *       sees the end of every connection the transport opened to it.</li>
 *   <li>{@code close()} racing concurrent {@code send()} storms from several threads never deadlocks and never lets
 *       a connection outlive it.</li>
 *   <li>The publish guard does not break the honest path: after the peer restarts on the same port, the surviving
 *       transport reconnects and delivers again.</li>
 * </ul>
 */
@Timeout(value = 300, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class Verify13RaftPublishInterleavingPropertyTest {

    private static final char[] PASS = "changeit".toCharArray();
    private static final long SEED = Long.getLong("v13.seed", 0x13C0FFEEL);

    private static Path dir;

    private final List<Socket> peerSide = new CopyOnWriteArrayList<>();
    private final List<ServerSocket> peers = new CopyOnWriteArrayList<>();
    private final List<TcpRaftTransport> transports = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void fixture() throws Exception {
        dir = Files.createTempDirectory("configd-v13-raft-");
        Path ks = dir.resolve("node.p12");
        keytool("-genkeypair", "-alias", "node", "-keyalg", "EC", "-groupname", "secp256r1", "-sigalg",
                "SHA256withECDSA", "-dname", "CN=localhost,O=configd-test", "-ext", "san=dns:localhost,ip:127.0.0.1",
                "-storetype", "PKCS12", "-keystore", ks.toString(), "-storepass", "changeit", "-keypass", "changeit",
                "-validity", "2");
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
        // Bounded: everything closes on one daemon thread waited for at most 15 s (@Timeout does not cover this).
        Thread closer = Thread.ofPlatform().daemon().start(() -> {
            for (Socket s : peerSide) {
                try {
                    s.setSoLinger(true, 0);
                    s.close();
                } catch (IOException ignored) {
                }
            }
            for (ServerSocket p : peers) {
                try {
                    p.close();
                } catch (IOException ignored) {
                }
            }
            for (TcpRaftTransport t : transports) {
                t.close();
            }
        });
        closer.join(15_000);
        assertTrue(!closer.isAlive(), "teardown did not finish within 15 s");
    }

    /**
     * 16 trials: a fake TLS peer answers the handshake after a random 0..1200 ms; {@code close()} runs a random
     * 0..1500 ms after the dial. Each connection the peer accepted must end within the handshake bound plus the close
     * bound plus slack, and {@code close()} must return within its bound.
     */
    @Test
    void closeAtAnyPointOfTheDialEndsEveryConnection() throws Exception {
        Random rnd = new Random(SEED);
        TlsManager tls = tls();
        for (int trial = 0; trial < 16; trial++) {
            int handshakeDelayMs = rnd.nextInt(1_201);
            int closeAfterMs = rnd.nextInt(1_501);
            List<CompletableFuture<String>> seen = new CopyOnWriteArrayList<>();
            ServerSocket peer = startPeer(tls, handshakeDelayMs, seen);
            NodeId target = NodeId.of(2);
            TcpRaftTransport t = new TcpRaftTransport(NodeId.of(1), new InetSocketAddress("127.0.0.1", 0),
                    Map.of(target, new InetSocketAddress("127.0.0.1", peer.getLocalPort())), tls, msg -> { });
            transports.add(t);
            t.start();
            t.send(target, frame());
            Thread.sleep(closeAfterMs);
            long closeStart = System.nanoTime();
            Thread closer = Thread.ofPlatform().daemon().start(t::close);
            closer.join(8_000);
            long closeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closeStart);
            String where = "trial " + trial + " (seed " + SEED + "): handshake delay " + handshakeDelayMs
                    + " ms, close " + closeAfterMs + " ms after the dial";
            assertTrue(!closer.isAlive(), where + ": close() did not return within 8 s");
            // The connect thread finishes a handshake close() did not interrupt: allow its 2 s handshake bound and the
            // 2 s close bound after it.
            Thread.sleep(200);
            for (CompletableFuture<String> f : seen) {
                String outcome = f.get(12, TimeUnit.SECONDS);
                assertTrue(outcome.startsWith("end"), where + " (close took " + closeMs + " ms): " + outcome);
            }
            peer.close();
        }
    }

    /**
     * {@code close()} races four threads sending as fast as they can to two peers that accept and read. It returns,
     * no send throws, and both peers see the end of every connection.
     */
    @Test
    void closeRacingSendStormsLeavesNothingOpen() throws Exception {
        Random rnd = new Random(SEED ^ 0x5EED);
        for (int trial = 0; trial < 8; trial++) {
            List<CompletableFuture<String>> seen = new CopyOnWriteArrayList<>();
            ServerSocket p2 = startPeer(null, 0, seen);
            ServerSocket p3 = startPeer(null, 0, seen);
            TcpRaftTransport t = new TcpRaftTransport(NodeId.of(1), new InetSocketAddress("127.0.0.1", 0),
                    Map.of(NodeId.of(2), new InetSocketAddress("127.0.0.1", p2.getLocalPort()),
                            NodeId.of(3), new InetSocketAddress("127.0.0.1", p3.getLocalPort())), null, msg -> { });
            transports.add(t);
            t.start();
            AtomicReference<Throwable> thrown = new AtomicReference<>();
            CountDownLatch go = new CountDownLatch(1);
            List<Thread> senders = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                NodeId target = NodeId.of(2 + (i % 2));
                senders.add(Thread.ofPlatform().daemon().start(() -> {
                    try {
                        go.await();
                        long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1_500);
                        while (System.nanoTime() < until) {
                            t.send(target, frame());
                        }
                    } catch (Throwable e) {
                        thrown.compareAndSet(null, e);
                    }
                }));
            }
            go.countDown();
            Thread.sleep(rnd.nextInt(800));
            Thread closer = Thread.ofPlatform().daemon().start(t::close);
            closer.join(8_000);
            assertTrue(!closer.isAlive(), "trial " + trial + ": close() did not return within 8 s");
            for (Thread s : senders) {
                s.join(5_000);
                assertTrue(!s.isAlive(), "trial " + trial + ": a sender is stuck in send()");
            }
            assertNull(thrown.get(), "trial " + trial + ": send() threw");
            for (CompletableFuture<String> f : seen) {
                String outcome = f.get(12, TimeUnit.SECONDS);
                assertTrue(outcome.startsWith("end"), "trial " + trial + ": " + outcome);
            }
            p2.close();
            p3.close();
        }
    }

    /** A peer that restarts on the same port is reconnected to, and frames reach it again. */
    @Test
    void anHonestPeerRestartIsReconnected() throws Exception {
        AtomicInteger firstGot = new AtomicInteger();
        TcpRaftTransport b = new TcpRaftTransport(NodeId.of(2), new InetSocketAddress("127.0.0.1", 0),
                Map.of(NodeId.of(1), new InetSocketAddress("127.0.0.1", 1)), null, msg -> firstGot.incrementAndGet());
        transports.add(b);
        b.start();
        int port = b.localPort();
        TcpRaftTransport a = new TcpRaftTransport(NodeId.of(1), new InetSocketAddress("127.0.0.1", 0),
                Map.of(NodeId.of(2), new InetSocketAddress("127.0.0.1", port)), null, msg -> { });
        transports.add(a);
        a.start();
        AtomicReference<Boolean> sending = new AtomicReference<>(true);
        Thread ticker = Thread.ofPlatform().daemon().start(() -> {
            while (sending.get()) {
                a.send(NodeId.of(2), frame());
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        try {
            awaitCount(firstGot, 5, 10_000, "first incarnation receives");
            b.close();
            Thread.sleep(300);
            AtomicInteger secondGot = new AtomicInteger();
            TcpRaftTransport b2 = new TcpRaftTransport(NodeId.of(2), new InetSocketAddress("127.0.0.1", port),
                    Map.of(NodeId.of(1), new InetSocketAddress("127.0.0.1", 1)), null,
                    msg -> secondGot.incrementAndGet());
            transports.add(b2);
            b2.start();
            assertEquals(port, b2.localPort());
            awaitCount(secondGot, 5, 20_000, "the restarted peer receives again (reconnect after teardown)");
        } finally {
            sending.set(false);
            ticker.join(2_000);
        }
    }

    private static void awaitCount(AtomicInteger c, int atLeast, long ms, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms);
        while (c.get() < atLeast && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(c.get() >= atLeast, what + ": got " + c.get() + " frames in " + ms + " ms");
    }

    private static FrameCodec.Frame frame() {
        return new FrameCodec.Frame(MessageType.APPEND_ENTRIES, 1, 1L, new byte[64]);
    }

    /**
     * Accepts every connection; with {@code tls}, answers its handshake after {@code delayMs}. Each accepted
     * connection adds a future completing "end ..." once it sees the end of the stream, or "open ..." if it stays up
     * 10 s with nothing arriving.
     */
    private ServerSocket startPeer(TlsManager tls, int delayMs, List<CompletableFuture<String>> seen)
            throws IOException {
        ServerSocket peer = new ServerSocket();
        peer.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        peers.add(peer);
        Thread.ofPlatform().daemon().name("v13-peer").start(() -> {
            while (!peer.isClosed()) {
                Socket raw;
                try {
                    raw = peer.accept();
                } catch (IOException e) {
                    return;
                }
                peerSide.add(raw);
                CompletableFuture<String> saw = new CompletableFuture<>();
                seen.add(saw);
                Thread.ofPlatform().daemon().start(() -> serve(raw, tls, delayMs, saw));
            }
        });
        return peer;
    }

    private void serve(Socket raw, TlsManager tls, int delayMs, CompletableFuture<String> saw) {
        try {
            Socket s = raw;
            if (tls != null) {
                Thread.sleep(delayMs);
                SSLSocket ssl = (SSLSocket) tls.peerContext().getSocketFactory()
                        .createSocket(raw, null, raw.getPort(), true);
                peerSide.add(ssl);
                ssl.setUseClientMode(false);
                ssl.setNeedClientAuth(true);
                ssl.setSoTimeout(10_000);
                ssl.startHandshake();
                s = ssl;
            }
            s.setSoTimeout(10_000);
            InputStream in = s.getInputStream();
            byte[] buf = new byte[8192];
            try {
                while (true) {
                    if (in.read(buf) < 0) {
                        saw.complete("end: EOF");
                        return;
                    }
                }
            } catch (SocketTimeoutException open) {
                saw.complete("open: no end of stream for 10 s (the transport's socket leaked)");
            } catch (IOException e) {
                saw.complete("end: " + e);
            }
        } catch (Exception e) {
            saw.complete("end: before/at handshake " + e);
        }
    }

    private static TlsManager tls() throws Exception {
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
