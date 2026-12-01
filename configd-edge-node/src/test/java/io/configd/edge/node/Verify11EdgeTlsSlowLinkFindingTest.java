package io.configd.edge.node;

import io.configd.common.Clock;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.EdgeSnapshotCodec;
import io.configd.edge.EdgeClientCore;
import io.configd.edge.StrongReadKeyClass;
import io.configd.observability.MetricsRegistry;
import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import io.configd.store.VersionedValue;
import io.configd.transport.TlsConfig;
import io.configd.transport.TlsManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.SSLServerSocket;
import java.io.DataInputStream;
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
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Round-11 finding: the edge node's read-idle deadline (RFC 06 F6-8, "no server→client bytes arrive" for
 * {@code silenceFactor} heartbeat intervals, 2 s) counts the bytes its frame decoder reads, which over mTLS are
 * DECRYPTED bytes. An {@code SSLSocket} hands up nothing until a whole TLS record (16 KiB of plaintext from either
 * reference server) has arrived, so on a link under about 8 KB/s the edge counts no byte for longer than the deadline
 * while ciphertext arrives without pause, abandons the snapshot chunk, reconnects and is sent it again, forever.
 *
 * <p>A scripted server sends SUBSCRIBE_OK, a snapshot of one ~48 KiB chunk (three full TLS records) and its end through
 * a proxy that paces server-to-client bytes at 5 KB/s in 250-byte pieces. Over plaintext (the control) the edge applies
 * it; over mTLS it must too: the bytes arrive at the same pace.
 */
@Tag("verify11-finding")
@Timeout(90)
class Verify11EdgeTlsSlowLinkFindingTest {

    private static final long SNAPSHOT_SEQ = 7L;
    private static final long LINK_BYTES_PER_SECOND = 5_000L;
    private static final int PIECE_BYTES = 250;
    private static final char[] PASS = "changeit".toCharArray();

    private static Path dir;
    private static Path serverKs;
    private static Path clientKs;
    private static Path trustStore;

    private final List<AutoCloseable> closeables = new CopyOnWriteArrayList<>();
    private final LinkedBlockingQueue<Socket> serverSide = new LinkedBlockingQueue<>();
    private final AtomicInteger connections = new AtomicInteger();
    private EdgeStreamClient client;

    @BeforeAll
    static void fixture() throws Exception {
        dir = Files.createTempDirectory("configd-v11-edge-tls-");
        serverKs = dir.resolve("server.p12");
        clientKs = dir.resolve("client.p12");
        trustStore = dir.resolve("trust.p12");
        keytool("-genkeypair", "-alias", "server", "-keyalg", "EC", "-groupname", "secp256r1", "-sigalg",
                "SHA256withECDSA", "-dname", "CN=localhost,O=configd-test", "-ext", "san=dns:localhost,ip:127.0.0.1",
                "-storetype", "PKCS12", "-keystore", serverKs.toString(), "-storepass", "changeit", "-keypass",
                "changeit", "-validity", "1");
        keytool("-genkeypair", "-alias", "client", "-keyalg", "EC", "-groupname", "secp256r1", "-sigalg",
                "SHA256withECDSA", "-dname", "CN=edge-slow-tls,O=configd-test", "-ext",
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
    void tearDown() {
        if (client != null) {
            client.close();
        }
        for (AutoCloseable c : closeables) {
            try {
                c.close();
            } catch (Exception ignored) {
            }
        }
    }

    @ParameterizedTest(name = "tls={0}")
    @ValueSource(booleans = {false, true})
    void aSnapshotArrivingAt5KBpsIsApplied(boolean tls) throws Exception {
        ServerSocket upstream = tls ? serverTls().currentContext().getServerSocketFactory()
                .createServerSocket(0, 50, InetAddress.getLoopbackAddress())
                : new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        if (upstream instanceof SSLServerSocket ssl) {
            ssl.setNeedClientAuth(true);
        }
        closeables.add(upstream);
        daemon("v11-upstream-accept", () -> {
            while (true) {
                Socket s = upstream.accept();
                closeables.add(s);
                serverSide.add(s);
            }
        });
        int proxyPort = startPacingProxy(upstream.getLocalPort());

        EdgeNodeMetrics metrics = new EdgeNodeMetrics(new MetricsRegistry());
        client = new EdgeStreamClient(
                List.of(InetSocketAddress.createUnresolved("127.0.0.1", proxyPort)),
                "edge-slow-tls", List.of(), tls ? clientTls() : null, 50L,
                EdgeNodeConfig.DEFAULT_HEARTBEAT_SILENCE_FACTOR, Clock.system(), metrics, null, () -> { });
        EdgeClientCore core = new EdgeClientCore(Clock.system(), null, metrics.implausibleCounter(),
                StrongReadKeyClass.DEFAULT, client.sink(), EdgeClientCore.DEFAULT_HEARTBEAT_MS,
                EdgeClientCore.DEFAULT_SILENCE_FACTOR);
        metrics.bind(core);
        client.start(core);

        Socket s = serverSide.poll(20, TimeUnit.SECONDS);
        if (s == null) {
            fail("the edge did not connect");
        }
        readFrame(new DataInputStream(s.getInputStream())); // SUBSCRIBE
        byte[] body = EdgeSnapshotCodec.serialize(store(48 * 1024));
        List<EdgeFrame.SnapshotChunk> chunks = EdgeSnapshotCodec.chunk(body, EdgeFrameCodec.MAX_SNAPSHOT_CHUNK_BYTES);
        assertEquals(1, chunks.size(), "precondition: one chunk");
        OutputStream out = s.getOutputStream();
        out.write(EdgeFrameCodec.encode(new EdgeFrame.SubscribeOk(SNAPSHOT_SEQ, EdgeFrame.Mode.SNAPSHOT_FIRST, false)));
        out.write(EdgeFrameCodec.encode(new EdgeFrame.SnapshotBegin(SNAPSHOT_SEQ, 1, body.length)));
        out.write(EdgeFrameCodec.encode(chunks.get(0)));
        out.write(EdgeFrameCodec.encode(new EdgeFrame.SnapshotEnd(SNAPSHOT_SEQ)));
        out.flush();
        long started = System.nanoTime();

        long expectedMs = (body.length + 200L) * 1_000L / LINK_BYTES_PER_SECOND;
        long deadline = started + TimeUnit.MILLISECONDS.toNanos(expectedMs + 15_000L);
        while (System.nanoTime() < deadline && core.currentVersion() != SNAPSHOT_SEQ) {
            Thread.sleep(50);
        }
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertEquals(SNAPSHOT_SEQ, core.currentVersion(), "over " + (tls ? "mTLS" : "plaintext") + ", a "
                + body.length + "-byte snapshot arriving without pause at " + LINK_BYTES_PER_SECOND + " B/s was not "
                + "applied in " + tookMs + " ms; the edge opened " + connections.get() + " connections (it left the "
                + "server mid-chunk " + (connections.get() - 1) + " times)");
        assertEquals(1, connections.get(), "the edge reconnected while the snapshot was still arriving");
        assertTrue(tookMs > 2 * EdgeClientCore.DEFAULT_SILENCE_FACTOR * EdgeClientCore.DEFAULT_HEARTBEAT_MS,
                "precondition: the transfer took longer than the deadline: " + tookMs + " ms");
    }

    /** Forwards edge-to-server bytes as they come and server-to-edge bytes at {@link #LINK_BYTES_PER_SECOND}. */
    private int startPacingProxy(int upstreamPort) throws IOException {
        ServerSocket proxy = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        closeables.add(proxy);
        daemon("v11-proxy-accept", () -> {
            while (true) {
                Socket edge = proxy.accept();
                connections.incrementAndGet();
                Socket up = new Socket();
                up.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), upstreamPort), 2_000);
                closeables.add(edge);
                closeables.add(up);
                daemon("v11-proxy-up", () -> pump(edge.getInputStream(), up.getOutputStream(), 0L));
                daemon("v11-proxy-down", () -> pump(up.getInputStream(), edge.getOutputStream(),
                        LINK_BYTES_PER_SECOND));
            }
        });
        return proxy.getLocalPort();
    }

    private static void pump(InputStream in, OutputStream out, long bytesPerSecond) throws Exception {
        byte[] buf = new byte[bytesPerSecond == 0 ? 64 * 1024 : PIECE_BYTES];
        long sent = 0;
        long start = System.nanoTime();
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            out.flush();
            if (bytesPerSecond > 0) {
                sent += n;
                long wait = start + sent * 1_000_000_000L / bytesPerSecond - System.nanoTime();
                if (wait > 0) {
                    TimeUnit.NANOSECONDS.sleep(wait);
                }
            }
        }
        out.close();
    }

    private interface Body {
        void run() throws Exception;
    }

    private static void daemon(String name, Body body) {
        Thread t = new Thread(() -> {
            try {
                body.run();
            } catch (Exception ignored) {
                // a closed socket ends the thread
            }
        }, name);
        t.setDaemon(true);
        t.start();
    }

    private static TlsManager serverTls() throws Exception {
        return new TlsManager(new TlsConfig(dir.resolve("server.pem"), serverKs, trustStore, true,
                List.of("TLS_AES_256_GCM_SHA384"), List.of("TLSv1.3"), PASS));
    }

    private static TlsManager clientTls() throws Exception {
        return new TlsManager(new TlsConfig(dir.resolve("client.pem"), clientKs, trustStore, true,
                List.of("TLS_AES_256_GCM_SHA384"), List.of("TLSv1.3"), PASS));
    }

    private static ConfigSnapshot store(int valueBytes) {
        byte[] v = new byte[valueBytes];
        java.util.Arrays.fill(v, (byte) 'x');
        return new ConfigSnapshot(HamtMap.<String, VersionedValue>empty()
                .put("big/0", new VersionedValue(v, SNAPSHOT_SEQ, 0L)), SNAPSHOT_SEQ, 0L);
    }

    private static void readFrame(DataInputStream in) throws IOException {
        int length = in.readInt();
        byte[] header4 = {(byte) (length >>> 24), (byte) (length >>> 16), (byte) (length >>> 8), (byte) length};
        in.readFully(new byte[EdgeFrameCodec.peekLength(header4) - 4]);
    }

    private static void keytool(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        cmd.addAll(List.of(args));
        int rc = new ProcessBuilder(cmd).redirectErrorStream(true).inheritIO().start().waitFor();
        assertTrue(rc == 0, "keytool failed: " + cmd);
    }
}
