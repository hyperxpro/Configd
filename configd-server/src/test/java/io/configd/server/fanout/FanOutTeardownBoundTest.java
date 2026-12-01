package io.configd.server.fanout;

import io.configd.common.Clock;
import io.configd.distribution.FanOutBuffer;
import io.configd.distribution.SnapshotReplaySource;
import io.configd.distribution.fanout.FanOutConfig;
import io.configd.distribution.fanout.FanOutSessionMetrics;
import io.configd.distribution.fanout.SlowConsumerGovernor;
import io.configd.distribution.fanout.SlowConsumerPolicyConfig;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.ErrorCode;
import io.configd.observability.MetricsRegistry;
import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import io.configd.store.VersionedValue;
import io.configd.transport.TlsConfig;
import io.configd.transport.TlsManager;
import io.netty.buffer.PoolArenaMetric;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.PooledByteBufAllocatorMetric;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Tearing down a connection whose client is behind (RFC 06 F10-3): the farewell {@code ERROR_CLOSE} queues behind the
 * frames the client has yet to read, so it is best-effort, and the teardown is bounded by
 * {@link FanOutServer#BYE_WRITE_TIMEOUT_MS} rather than by the client.
 *
 * <p>A client that keeps reading still gets the farewell after everything queued before it: the bound is a deadline
 * for the write, not a reason to skip it. On the Netty transport, the frames queued for a client that reads nothing
 * are released when the bound expires, plaintext and over TLS, where the reset bypasses the SslHandler's own close.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class FanOutTeardownBoundTest {

    private static final char[] PASS = "changeit".toCharArray();
    private static final long T0 = 1_700_000_000_000L;

    private static Path dir;
    private static Path serverKs;
    private static Path trustStore;
    private static Path clientKs;

    private FanOutEndpoint server;
    private final List<Socket> clients = new ArrayList<>();

    @BeforeAll
    static void fixture() throws Exception {
        dir = Files.createTempDirectory("configd-teardown-bound-");
        serverKs = dir.resolve("server.p12");
        trustStore = dir.resolve("trust.p12");
        clientKs = dir.resolve("client.p12");
        genKeyPair(serverKs, "server", "CN=localhost,O=configd-test");
        genKeyPair(clientKs, "client", "CN=edge-teardown,O=configd-test");
        exportCert(serverKs, "server", dir.resolve("server.pem"));
        exportCert(clientKs, "client", dir.resolve("client.pem"));
        importCert(trustStore, "server", dir.resolve("server.pem"));
        importCert(trustStore, "client", dir.resolve("client.pem"));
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
    void stop() {
        for (Socket s : clients) {
            try {
                s.setSoLinger(true, 0);
                s.close();
            } catch (IOException ignored) {
            }
        }
        if (server != null) {
            server.close();
        }
    }

    /**
     * The client fills the socket buffers and the transport queue, then sends a corrupt frame, so the server tears the
     * connection down with {@code FRAME_CORRUPT} while frames are still queued for it. Reading as fast as it can, the
     * client gets those frames and then the farewell, well within the bound.
     */
    @ParameterizedTest(name = "{0} tls={1}")
    @CsvSource({"JDK,false", "JDK,true", "NETTY,false", "NETTY,true"})
    void aClientThatKeepsReadingGetsTheFarewellAfterTheQueuedFrames(String transport, boolean tls) throws Exception {
        SlowConsumerGovernor governor = new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), quiet(null));
        server = newServer(transport, tls, governor, 4, 32);
        server.start();
        LongSupplier written = writeCount(server);
        Socket client = open(server.localPort(), tls);
        client.getOutputStream().write(EdgeFrameCodec.encode(
                new EdgeFrame.Subscribe(true, List.of(), 0L, -1L, "edge-teardown")));
        client.getOutputStream().flush();
        awaitStableWriteCount(written);

        byte[] corrupt = EdgeFrameCodec.encode(new EdgeFrame.CursorAck(1L));
        corrupt[corrupt.length - 1] ^= 0x5A;
        client.getOutputStream().write(corrupt);
        client.getOutputStream().flush();

        DataInputStream in = new DataInputStream(client.getInputStream());
        int chunks = 0;
        EdgeFrame last = null;
        while (true) {
            EdgeFrame f;
            try {
                f = readFrame(in);
            } catch (IOException end) {
                break; // EOF or reset: judged by the last frame read
            }
            last = f;
            if (f instanceof EdgeFrame.SnapshotChunk) {
                chunks++;
            }
            if (f instanceof EdgeFrame.ErrorClose) {
                break;
            }
        }
        EdgeFrame.ErrorClose bye = assertInstanceOf(EdgeFrame.ErrorClose.class, last,
                "a client that keeps reading gets the farewell (after " + chunks + " snapshot chunks)");
        assertEquals(ErrorCode.FRAME_CORRUPT, bye.code());
        assertTrue(chunks > 0, "the farewell follows the snapshot frames queued before the teardown");
    }

    /**
     * A client that reads nothing is quarantined; within the bound its connection is reset and the frames queued for
     * it, up to a 64-frame queue of 1 MiB snapshot chunks, go back to the pool.
     */
    @ParameterizedTest(name = "tls={0}")
    @ValueSource(booleans = {false, true})
    void nettyReleasesTheFramesQueuedForAQuarantinedStalledReader(boolean tls) throws Exception {
        AtomicInteger quarantines = new AtomicInteger();
        SlowConsumerPolicyConfig policy = new SlowConsumerPolicyConfig(
                500L, 1, 10, 60_000L, 600_000L, 3, 3_600_000L, 3_600_000L, 4_096);
        SlowConsumerGovernor governor = new SlowConsumerGovernor(policy, quiet(quarantines));
        PooledByteBufAllocator pool = uncachedPool();
        NettyFanOutServer netty = (NettyFanOutServer) newServer("NETTY", tls, governor,
                FanOutServer.DEFAULT_TRANSPORT_QUEUE_FRAMES, 128);
        netty.useAllocator(pool);
        server = netty;
        netty.start();
        long baseline = activeAllocations(pool);
        Socket stalled = open(netty.localPort(), tls);
        stalled.getOutputStream().write(EdgeFrameCodec.encode(
                new EdgeFrame.Subscribe(true, List.of(), 0L, -1L, "edge-teardown")));
        stalled.getOutputStream().flush();

        long peak = baseline;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (quarantines.get() == 0 && System.nanoTime() < deadline) {
            peak = Math.max(peak, activeAllocations(pool));
            Thread.sleep(20);
        }
        assertTrue(quarantines.get() > 0, "precondition: the stall rule quarantined the client that reads nothing");

        // Until the reset, the frames queued for the client wait behind the farewell, so the peak is sampled up to it.
        // The bound runs from the farewell, which the event loop reaches only after it has encoded (and, over TLS,
        // encrypted) every frame already offered, up to the 64 MiB queue: seconds on a slow runner.
        deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(FanOutServer.BYE_WRITE_TIMEOUT_MS + 15_000L);
        while (netty.acceptedConnections() > 0 && System.nanoTime() < deadline) {
            peak = Math.max(peak, activeAllocations(pool));
            Thread.sleep(20);
        }
        assertEquals(0, netty.acceptedConnections(),
                "the quarantined connection is closed within the farewell bound although its client reads nothing");
        long held = peak - baseline;
        assertTrue(held > 0, "precondition: the queued frames hold pooled buffers (" + held + " allocations)");
        long left = activeAllocations(pool) - baseline;
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (left > 0 && System.nanoTime() < deadline) {
            Thread.sleep(20);
            left = activeAllocations(pool) - baseline;
        }
        assertEquals(0L, left, "the closed connection's queued frames were not released: " + left + " of "
                + held + " pooled allocations still active");
    }

    private FanOutEndpoint newServer(String transport, boolean tls, SlowConsumerGovernor governor, int queueFrames,
                                     int halfMiBValues) throws Exception {
        TlsManager tlsManager = tls ? new TlsManager(new TlsConfig(dir.resolve("server.pem"), serverKs, trustStore,
                true, List.of("TLS_AES_256_GCM_SHA384"), List.of("TLSv1.3"), PASS)) : null;
        ConfigSnapshot store = largeStore(halfMiBValues);
        RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(new MetricsRegistry());
        InetSocketAddress bind = new InetSocketAddress("127.0.0.1", 0);
        return "JDK".equals(transport)
                ? new FanOutServer(bind, tlsManager, new FanOutBuffer(16), new SnapshotReplaySource(() -> store),
                        FanOutConfig.defaults(), queueFrames, 16, governor, metrics, Clock.system())
                : new NettyFanOutServer(bind, tlsManager, new FanOutBuffer(16), new SnapshotReplaySource(() -> store),
                        FanOutConfig.defaults(), queueFrames, 16, governor, metrics, Clock.system());
    }

    private static LongSupplier writeCount(FanOutEndpoint endpoint) {
        return endpoint instanceof NettyFanOutServer n ? n::bytesWrittenToClients
                : ((FanOutServer) endpoint)::bytesWrittenToClients;
    }

    /** Waits until the server has written and then stopped: the client's buffers and the transport queue are full. */
    private static void awaitStableWriteCount(LongSupplier written) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        long last = written.getAsLong();
        long stableSince = System.nanoTime();
        while (System.nanoTime() < deadline) {
            Thread.sleep(20);
            long now = written.getAsLong();
            if (now != last) {
                last = now;
                stableSince = System.nanoTime();
            } else if (now > 0 && System.nanoTime() - stableSince >= 500_000_000L) {
                return;
            }
        }
        fail("the server's write count did not settle (last " + last + ")");
    }

    /**
     * A pool of the server's own with no thread caches, so a buffer counts as active exactly until it is released:
     * a cached one would still count, and the shared default pool also counts every other server in the JVM.
     */
    private static PooledByteBufAllocator uncachedPool() {
        return new PooledByteBufAllocator(true, 1, 1, PooledByteBufAllocator.defaultPageSize(),
                PooledByteBufAllocator.defaultMaxOrder(), 0, 0, false);
    }

    /** Buffers allocated from {@code pool} and not yet released, heap and direct. */
    private static long activeAllocations(PooledByteBufAllocator pool) {
        PooledByteBufAllocatorMetric metric = pool.metric();
        long active = 0L;
        for (PoolArenaMetric arena : metric.directArenas()) {
            active += arena.numActiveAllocations();
        }
        for (PoolArenaMetric arena : metric.heapArenas()) {
            active += arena.numActiveAllocations();
        }
        return active;
    }

    private static FanOutSessionMetrics quiet(AtomicInteger quarantines) {
        return new FanOutSessionMetrics() {
            @Override public void onNotifyBatch(int n, int bytes) { }
            @Override public void onQueueDepth(int depth) { }
            @Override public void onSlowConsumerWarning() { }
            @Override public void onDemotion(String reason) { }
            @Override public void onSnapshotTransfer() { }
            @Override public void onHeartbeat() { }
            @Override public void onSessionClosed(String reason) { }
            @Override public void onQuarantine() {
                if (quarantines != null) {
                    quarantines.incrementAndGet();
                }
            }
        };
    }

    private Socket open(int port, boolean tls) throws Exception {
        Socket s = tls ? clientContext().getSocketFactory().createSocket() : new Socket();
        s.setReceiveBufferSize(16 * 1024);
        s.connect(new InetSocketAddress("127.0.0.1", port), 2_000);
        clients.add(s);
        s.setSoTimeout(20_000);
        if (s instanceof SSLSocket ssl) {
            ssl.startHandshake();
        }
        return s;
    }

    private static EdgeFrame readFrame(DataInputStream in) throws IOException {
        int length = in.readInt();
        byte[] header = {(byte) (length >>> 24), (byte) (length >>> 16), (byte) (length >>> 8), (byte) length};
        byte[] frame = new byte[EdgeFrameCodec.peekLength(header)];
        System.arraycopy(header, 0, frame, 0, 4);
        in.readFully(frame, 4, frame.length - 4);
        return EdgeFrameCodec.decode(frame);
    }

    /** {@code values} of 512 KiB: two per 1 MiB snapshot chunk; 128 fill a 64-frame queue. */
    private static ConfigSnapshot largeStore(int values) {
        byte[] v = new byte[512 * 1024];
        java.util.Arrays.fill(v, (byte) 'x');
        HamtMap<String, VersionedValue> data = HamtMap.empty();
        for (int i = 0; i < values; i++) {
            data = data.put("big/" + i, new VersionedValue(v, 1L, T0));
        }
        return new ConfigSnapshot(data, 1L, T0);
    }

    private static SSLContext clientContext() throws Exception {
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(load(clientKs), PASS);
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(load(trustStore));
        SSLContext ctx = SSLContext.getInstance("TLSv1.3");
        ctx.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);
        return ctx;
    }

    private static KeyStore load(Path p) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(p)) {
            ks.load(in, PASS);
        }
        return ks;
    }

    private static void genKeyPair(Path keyStore, String alias, String dname) throws Exception {
        keytool("-genkeypair", "-alias", alias, "-keyalg", "EC", "-groupname", "secp256r1",
                "-sigalg", "SHA256withECDSA", "-dname", dname, "-ext", "san=dns:localhost,ip:127.0.0.1",
                "-storetype", "PKCS12", "-keystore", keyStore.toString(), "-storepass", "changeit",
                "-keypass", "changeit", "-validity", "1");
    }

    private static void exportCert(Path keyStore, String alias, Path out) throws Exception {
        keytool("-exportcert", "-alias", alias, "-keystore", keyStore.toString(), "-storepass", "changeit",
                "-rfc", "-file", out.toString());
    }

    private static void importCert(Path store, String alias, Path cert) throws Exception {
        keytool("-importcert", "-alias", alias, "-file", cert.toString(), "-keystore", store.toString(),
                "-storepass", "changeit", "-storetype", "PKCS12", "-noprompt");
    }

    private static void keytool(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        cmd.addAll(List.of(args));
        int rc = new ProcessBuilder(cmd).redirectErrorStream(true).inheritIO().start().waitFor();
        assertTrue(rc == 0, "keytool failed: " + cmd);
    }
}
