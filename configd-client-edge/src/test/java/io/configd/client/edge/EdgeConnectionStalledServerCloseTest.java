package io.configd.client.edge;

import io.configd.client.HostileServerLimits;
import io.configd.client.ServerAddress;
import io.configd.client.UnavailableException;
import io.configd.client.edge.session.EdgeConnection;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A write blocked on a server that stops reading holds, over TLS, the record lock a graceful {@code SSLSocket.close()}
 * takes to send close_notify; without SO_LINGER the close waits for it as long as the server reads nothing. The write
 * deadline that would reset such a connection stands down once a close or a terminal has begun, so the connection's
 * {@link EdgeConnection#close()} and {@link EdgeConnection#fail} must not wait on the write themselves.
 *
 * <p>The fake server accepts with a 4 KiB receive buffer, completes the TLS handshake and reads nothing. A writer thread
 * sends CURSOR_ACKs until one send has not returned for a second. The read-idle deadline is a minute, so the write
 * deadline does not act during the test. Plaintext is the control: closing a plain socket fails the stuck write at once.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class EdgeConnectionStalledServerCloseTest {

    @TempDir
    static Path certDir;
    static CertFixtures certs;

    private final List<Socket> serverSide = new CopyOnWriteArrayList<>();
    private ServerSocket server;
    private EdgeConnection conn;

    @BeforeAll
    static void generateCerts() throws Exception {
        certs = new CertFixtures(certDir);
    }

    @AfterEach
    void stop() throws Exception {
        // Server first: resetting its end fails a write still stuck on it, which frees a close that waited for it.
        for (Socket s : serverSide) {
            try {
                s.setSoLinger(true, 0);
                s.close();
            } catch (IOException ignored) {
            }
        }
        if (server != null) {
            server.close();
        }
        if (conn != null) {
            Thread closer = Thread.ofPlatform().daemon().start(conn::close);
            closer.join(10_000);
        }
    }

    @ParameterizedTest(name = "{0} tls={1}")
    @CsvSource({"close,false", "close,true", "fail,false", "fail,true"})
    void endingTheConnectionReturnsWhileAWriteIsStuck(String how, boolean tls) throws Exception {
        startNonReadingServer(tls);
        HostileServerLimits d = HostileServerLimits.defaults();
        HostileServerLimits limits = new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(),
                d.handshakeTimeoutMs(), 60_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks());
        conn = connectRetrying(tls, limits);

        AtomicLong sent = new AtomicLong();
        CompletableFuture<IOException> writerEnded = new CompletableFuture<>();
        Thread.ofPlatform().daemon().name("stalled-server-writer").start(() -> {
            EdgeFrame.CursorAck ack = new EdgeFrame.CursorAck(1L);
            try {
                while (true) {
                    conn.send(ack, EdgeFrameCodec.EDGE_WIRE_VERSION_V2);
                    sent.incrementAndGet();
                }
            } catch (IOException e) {
                writerEnded.complete(e);
            }
        });
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        long seen = -1;
        long seenAt = System.nanoTime();
        while (System.nanoTime() - seenAt < TimeUnit.SECONDS.toNanos(1)) {
            assertTrue(System.nanoTime() < deadline, "precondition: a send blocked within 30 s");
            long now = sent.get();
            if (now != seen) {
                seen = now;
                seenAt = System.nanoTime();
            }
            Thread.sleep(10);
        }
        assertTrue(!writerEnded.isDone(), "precondition: the writer is blocked in a send, not ended");

        long start = System.nanoTime();
        Runnable end = "close".equals(how) ? conn::close
                : () -> conn.fail(new UnavailableException("the test ends the connection"));
        Thread ender = Thread.ofPlatform().daemon().name("stalled-server-" + how).start(end);
        ender.join(10_000);
        boolean returned = !ender.isAlive();
        String stack = returned ? "" : stackOf(ender);
        assertTrue(returned, "EdgeConnection." + how + "() did not return within 10 s while a write was stuck on a "
                + "server that reads nothing" + (tls ? " (TLS)" : "") + "; stack:\n" + stack);
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(tookMs < 3L * limits.handshakeTimeoutMs() + 2_000L, how + "() took " + tookMs + " ms");
        writerEnded.get(10, TimeUnit.SECONDS); // the stuck send is released too
    }

    /**
     * Connects as the edge session does, retrying a handshake that timed out: the fake server handshakes on its one
     * accept thread, and on a cold, loaded JVM an honest first handshake can miss the 2 s production bound.
     */
    private EdgeConnection connectRetrying(boolean tls, HostileServerLimits limits) throws Exception {
        for (int attempt = 1; ; attempt++) {
            EdgeConnection c = new EdgeConnection(new ServerAddress("127.0.0.1", server.getLocalPort()),
                    tls ? certs.clientMutualTls() : null, limits, new InboundFrameHandler() {
                    }, "stalled-server-close-test");
            try {
                c.connect();
                return c;
            } catch (UnavailableException e) {
                c.close();
                if (attempt == 3 || !(e.getCause() instanceof SocketTimeoutException)) {
                    throw e;
                }
            }
        }
    }

    private void startNonReadingServer(boolean tls) throws Exception {
        server = tls ? certs.serverContext(false).getServerSocketFactory().createServerSocket() : new ServerSocket();
        if (server instanceof SSLServerSocket ssl) {
            ssl.setNeedClientAuth(true);
        }
        server.setReceiveBufferSize(4 * 1024); // inherited by accepted sockets: the window closes early
        server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        Thread.ofPlatform().daemon().name("stalled-server-accept").start(() -> {
            try {
                while (true) {
                    Socket s = server.accept();
                    serverSide.add(s);
                    if (s instanceof SSLSocket ssl) {
                        try {
                            ssl.startHandshake(); // the handshake runs; after it, nothing is ever read
                        } catch (IOException clientGaveUp) {
                            // the client's handshake bound passed first; it connects again
                        }
                    }
                }
            } catch (IOException closed) {
                // the test is over
            }
        });
    }

    private static String stackOf(Thread t) {
        StringBuilder sb = new StringBuilder();
        for (StackTraceElement e : t.getStackTrace()) {
            sb.append("    at ").append(e).append('\n');
        }
        return sb.toString();
    }
}
