package io.configd.edge.node;

import io.configd.common.Clock;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.ErrorCode;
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
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A server that stops reading (hung with its kernel still acknowledging, or behind a path that drops the edge's
 * segments while TCP stays up) leaves the edge's writer blocked in a write. Over mTLS that write holds the record lock a
 * graceful {@code SSLSocket.close()} takes to send close_notify, and without SO_LINGER the close waits for it as long as
 * the server reads nothing. The edge must still leave that connection for the next one when it ends, and its
 * shutdown must still return.
 *
 * <p>The fake server accepts with a 4 KiB receive buffer, completes the TLS handshake, and then reads nothing. The
 * test offers CURSOR_ACK frames through the edge's sink until no offer has been taken for a second, which
 * happens only once the writer has stopped draining the outbound queue. Plaintext is the control: closing a plain
 * socket fails the stuck write at once.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class EdgeStreamClientStalledServerTest {

    private static final char[] PASS = "changeit".toCharArray();
    /** 100 s: the server's silence does not end the connection while the test fills the edge's queue. */
    private static final int NO_SILENCE_DURING_TEST = 400;

    private static Path dir;
    private static Path serverKs;
    private static Path clientKs;
    private static Path trustStore;

    private final List<Socket> serverSide = new CopyOnWriteArrayList<>();
    private final AtomicInteger connections = new AtomicInteger();
    private ServerSocket server;
    private EdgeStreamClient client;

    @BeforeAll
    static void fixture() throws Exception {
        dir = Files.createTempDirectory("configd-edge-stalled-server-");
        serverKs = dir.resolve("server.p12");
        clientKs = dir.resolve("client.p12");
        trustStore = dir.resolve("trust.p12");
        keytool("-genkeypair", "-alias", "server", "-keyalg", "EC", "-groupname", "secp256r1", "-sigalg",
                "SHA256withECDSA", "-dname", "CN=localhost,O=configd-test", "-ext", "san=dns:localhost,ip:127.0.0.1",
                "-storetype", "PKCS12", "-keystore", serverKs.toString(), "-storepass", "changeit", "-keypass",
                "changeit", "-validity", "1");
        keytool("-genkeypair", "-alias", "client", "-keyalg", "EC", "-groupname", "secp256r1", "-sigalg",
                "SHA256withECDSA", "-dname", "CN=edge-stalled-server,O=configd-test", "-ext",
                "san=dns:localhost,ip:127.0.0.1", "-storetype", "PKCS12", "-keystore", clientKs.toString(),
                "-storepass", "changeit", "-keypass", "changeit", "-validity", "1");
        keytool("-exportcert", "-alias", "server", "-keystore", serverKs.toString(), "-storepass", "changeit", "-rfc",
                "-file", dir.resolve("server.pem").toString());
        keytool("-exportcert", "-alias", "client", "-keystore", clientKs.toString(), "-storepass", "changeit", "-rfc",
                "-file", dir.resolve("client.pem").toString());
        keytool("-importcert", "-alias", "server", "-file", dir.resolve("server.pem").toString(), "-keystore",
                trustStore.toString(), "-storepass", "changeit", "-storetype", "PKCS12", "-noprompt");
        keytool("-importcert", "-alias", "client", "-file", dir.resolve("client.pem").toString(), "-keystore",
                trustStore.toString(), "-storepass", "changeit", "-storetype", "PKCS12", "-noprompt");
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
        if (client != null) {
            Thread closer = Thread.ofPlatform().daemon().start(client::close);
            closer.join(10_000);
        }
    }

    /**
     * The server ends the session (an ERROR_CLOSE, SERVER_SHUTDOWN) while the edge's writer is stuck on it: the session
     * thread must tear the connection down and connect again. Silence and every other reconnect directive take the
     * same teardown; a directive lets the writer get stuck first however long that takes on a loaded machine.
     */
    @ParameterizedTest(name = "tls={0}")
    @ValueSource(booleans = {false, true})
    void aConnectionEndedWhileTheServerIsNotReadingIsLeft(boolean tls) throws Exception {
        startClient(tls, NO_SILENCE_DURING_TEST);
        fillUntilTheWriterIsStuck();
        assertEquals(1, connections.get(), "precondition: still on the first connection");

        OutputStream out = serverSide.get(0).getOutputStream();
        out.write(EdgeFrameCodec.encode(new EdgeFrame.ErrorClose(ErrorCode.SERVER_SHUTDOWN, "going away")));
        out.flush();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (connections.get() < 2 && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertTrue(connections.get() >= 2, "over " + (tls ? "mTLS" : "plaintext") + ", the edge did not connect "
                + "again within 15 s of the server ending the session while it reads nothing");
    }

    /** {@link EdgeStreamClient#close()} returns while the writer is stuck on a server that reads nothing. */
    @ParameterizedTest(name = "tls={0}")
    @ValueSource(booleans = {false, true})
    void closeReturnsWhileTheServerIsNotReading(boolean tls) throws Exception {
        startClient(tls, NO_SILENCE_DURING_TEST);
        fillUntilTheWriterIsStuck();
        assertEquals(1, connections.get(), "precondition: still on the first connection");

        long closeStart = System.nanoTime();
        Thread closer = Thread.ofPlatform().daemon().name("edge-close").start(client::close);
        closer.join(10_000);
        boolean returned = !closer.isAlive();
        String stack = returned ? "" : stackOf(closer);
        assertTrue(returned, "EdgeStreamClient.close() did not return within 10 s while the server was not reading"
                + (tls ? " (mTLS)" : "") + "; closer stack:\n" + stack);
        long closeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closeStart);
        assertTrue(closeMs < 8_000L, "close() took " + closeMs + " ms");
    }

    /** Starts the server and the edge; returns {@link System#nanoTime()} once the edge has connected. */
    private long startClient(boolean tls, int silenceFactor) throws Exception {
        server = tls ? tls("server").currentContext().getServerSocketFactory().createServerSocket() : new ServerSocket();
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
                        ssl.startHandshake(); // the handshake runs; after it, nothing is ever read
                    }
                    connections.incrementAndGet();
                }
            } catch (IOException closed) {
                // the test is over
            }
        });

        EdgeNodeMetrics metrics = new EdgeNodeMetrics(new MetricsRegistry());
        client = new EdgeStreamClient(
                List.of(InetSocketAddress.createUnresolved("127.0.0.1", server.getLocalPort())),
                "edge-stalled-server", List.of(), tls ? tls("client") : null, 50L, silenceFactor, Clock.system(),
                metrics, null, () -> { });
        // The core's own silence rule gets the same window: the server's post-handshake TLS bytes arm it.
        EdgeClientCore core = new EdgeClientCore(Clock.system(), null, metrics.implausibleCounter(),
                StrongReadKeyClass.DEFAULT, client.sink(), EdgeClientCore.DEFAULT_HEARTBEAT_MS, silenceFactor);
        metrics.bind(core);
        client.start(core);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (connections.get() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(1, connections.get(), "precondition: the edge connected");
        return System.nanoTime();
    }

    /**
     * Offers CURSOR_ACKs until none has been taken for a second: the outbound queue is full and the writer is not
     * draining it. Returns how long that took, in milliseconds.
     */
    private long fillUntilTheWriterIsStuck() throws InterruptedException {
        long start = System.nanoTime();
        EdgeClientCore.FrameSink sink = client.sink();
        EdgeFrame.CursorAck ack = new EdgeFrame.CursorAck(1L);
        long lastTaken = System.nanoTime();
        long taken = 0;
        long deadline = start + TimeUnit.SECONDS.toNanos(60);
        while (taken <= EdgeStreamClient.OUTBOUND_QUEUE_FRAMES
                || System.nanoTime() - lastTaken < TimeUnit.SECONDS.toNanos(1)) {
            assertTrue(System.nanoTime() < deadline, "precondition: the writer stopped draining within 60 s");
            if (sink.offer(ack)) {
                taken++;
                lastTaken = System.nanoTime();
            } else {
                Thread.sleep(1);
            }
        }
        return TimeUnit.NANOSECONDS.toMillis(lastTaken - start);
    }

    private static TlsManager tls(String who) throws Exception {
        return new TlsManager(new TlsConfig(dir.resolve(who + ".pem"), dir.resolve(who + ".p12"), trustStore, true,
                List.of("TLS_AES_256_GCM_SHA384"), List.of("TLSv1.3"), PASS));
    }

    private static String stackOf(Thread t) {
        StringBuilder sb = new StringBuilder();
        for (StackTraceElement e : t.getStackTrace()) {
            sb.append("    at ").append(e).append('\n');
        }
        return sb.toString();
    }

    private static void keytool(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        cmd.addAll(List.of(args));
        int rc = new ProcessBuilder(cmd).redirectErrorStream(true).inheritIO().start().waitFor();
        assertTrue(rc == 0, "keytool failed: " + cmd);
    }
}
