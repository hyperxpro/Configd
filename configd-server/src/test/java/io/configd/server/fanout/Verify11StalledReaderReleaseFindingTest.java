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
import org.junit.jupiter.params.provider.CsvSource;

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

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Round-11 finding: a client that stops reading is quarantined by the stall rule (RFC 02 W8-6) but its connection is
 * never released, so it keeps its transport queue (up to {@code transportQueueFrames} 1 MiB chunks) and its
 * {@code maxSessions} slot for as long as the peer keeps the TCP connection open.
 *
 * <p>The server admits one session. A client subscribes from cursor 0 to a 16 MiB store with a small receive buffer
 * and reads nothing; the stall rule quarantines it (demoteLimit 1, a 500 ms window). An honest client with another
 * identity must then be admitted within 15 s. The JDK transport over plaintext is the control: closing the socket
 * there unblocks the writer and frees the slot.
 *
 * <p>Mechanisms: Netty's teardown writes the ERROR_CLOSE and closes only in that write's listener
 * ({@code NettyFanOutServer.writeByeThenClose}), and the write never completes behind frames the client does not read.
 * The JDK transport over TLS closes an {@code SSLSocket} whose writer thread is blocked in a write holding the TLS
 * record lock; {@code SSLSocket.close()} without SO_LINGER waits for that lock, so the session thread blocks in
 * teardown for good.
 */
@Tag("verify11-finding")
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class Verify11StalledReaderReleaseFindingTest {

    private static final char[] PASS = "changeit".toCharArray();
    private static final long T0 = 1_700_000_000_000L;

    private static Path dir;
    private static Path serverKs;
    private static Path trustStore;
    private static Path stalledKs;
    private static Path honestKs;

    private FanOutEndpoint server;
    private final List<Socket> clients = new ArrayList<>();

    @BeforeAll
    static void fixture() throws Exception {
        dir = Files.createTempDirectory("configd-v11-release-");
        serverKs = dir.resolve("server.p12");
        trustStore = dir.resolve("trust.p12");
        stalledKs = dir.resolve("stalled.p12");
        honestKs = dir.resolve("honest.p12");
        genKeyPair(serverKs, "server", "CN=localhost,O=configd-test");
        genKeyPair(stalledKs, "client", "CN=edge-stalled,O=configd-test");
        genKeyPair(honestKs, "client", "CN=edge-honest,O=configd-test");
        exportCert(serverKs, "server", dir.resolve("server.pem"));
        exportCert(stalledKs, "client", dir.resolve("stalled.pem"));
        exportCert(honestKs, "client", dir.resolve("honest.pem"));
        importCert(trustStore, "server", dir.resolve("server.pem"));
        importCert(trustStore, "stalled", dir.resolve("stalled.pem"));
        importCert(trustStore, "honest", dir.resolve("honest.pem"));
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
        // Clients first: a reset unblocks a JDK writer stuck in an SSLSocket write, so server.close() can return.
        for (Socket s : clients) {
            try {
                s.setSoLinger(true, 0);
                s.close();
            } catch (IOException ignored) {
            }
        }
        if (server != null) {
            Thread closer = Thread.ofPlatform().daemon().start(server::close);
            try {
                closer.join(10_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @ParameterizedTest(name = "{0} tls={1}")
    @CsvSource({"JDK,false", "JDK,true", "NETTY,false", "NETTY,true"})
    void aQuarantinedStalledReaderReleasesItsSession(String transport, boolean tls) throws Exception {
        AtomicInteger quarantines = new AtomicInteger();
        FanOutSessionMetrics governorMetrics = new FanOutSessionMetrics() {
            @Override public void onNotifyBatch(int n, int bytes) { }
            @Override public void onQueueDepth(int depth) { }
            @Override public void onSlowConsumerWarning() { }
            @Override public void onDemotion(String reason) { }
            @Override public void onSnapshotTransfer() { }
            @Override public void onHeartbeat() { }
            @Override public void onSessionClosed(String reason) { }
            @Override public void onQuarantine() {
                quarantines.incrementAndGet();
            }
        };
        // demoteLimit 1: the first distress event (the stall rule's, a 500 ms window) quarantines.
        SlowConsumerPolicyConfig policy = new SlowConsumerPolicyConfig(
                500L, 1, 10, 60_000L, 600_000L, 3, 3_600_000L, 3_600_000L, 4_096);
        TlsManager tlsManager = tls ? new TlsManager(new TlsConfig(dir.resolve("server.pem"), serverKs, trustStore,
                true, List.of("TLS_AES_256_GCM_SHA384"), List.of("TLSv1.3"), PASS)) : null;
        ConfigSnapshot store = largeStore();
        RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(new MetricsRegistry());
        SlowConsumerGovernor governor = new SlowConsumerGovernor(policy, governorMetrics);
        InetSocketAddress bind = new InetSocketAddress("127.0.0.1", 0);
        server = "JDK".equals(transport)
                ? new FanOutServer(bind, tlsManager, new FanOutBuffer(16), new SnapshotReplaySource(() -> store),
                        FanOutConfig.defaults(), 4, 1, governor, metrics, Clock.system())
                : new NettyFanOutServer(bind, tlsManager, new FanOutBuffer(16), new SnapshotReplaySource(() -> store),
                        FanOutConfig.defaults(), 4, 1, governor, metrics, Clock.system());
        server.start();
        int port = server.localPort();

        Socket stalled = open(port, tls, stalledKs, 16 * 1024);
        stalled.getOutputStream().write(EdgeFrameCodec.encode(
                new EdgeFrame.Subscribe(true, List.of(), 0L, -1L, "edge-stalled")));
        stalled.getOutputStream().flush();
        // ... and never reads.

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (quarantines.get() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertTrue(quarantines.get() > 0, "precondition: the stall rule quarantined the client that reads nothing");

        String lastRefusal = "none";
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            try (Socket honest = open(port, tls, honestKs, 256 * 1024)) {
                honest.setSoTimeout(3_000);
                honest.getOutputStream().write(EdgeFrameCodec.encode(
                        new EdgeFrame.Subscribe(true, List.of(), 0L, -1L, "edge-honest")));
                honest.getOutputStream().flush();
                EdgeFrame first = readFrame(honest.getInputStream());
                if (first instanceof EdgeFrame.SubscribeOk) {
                    return; // the quarantined connection's slot was released
                }
                lastRefusal = "first frame " + first;
            } catch (IOException e) {
                lastRefusal = e.toString();
            }
            Thread.sleep(250);
        }
        String accepted = server instanceof NettyFanOutServer n ? ", channels still accepted " + n.acceptedConnections()
                : "";
        fail("15 s after the stall rule quarantined the client that reads nothing, its connection still holds the only "
                + "session slot: an honest client is refused (" + lastRefusal + ")" + accepted);
    }

    /**
     * The same root cause on the JDK transport's shutdown path: {@code FanOutServer.close()} closes every live socket,
     * and an {@code SSLSocket} whose writer is blocked on a client that reads nothing does not close, so the server's
     * shutdown does not return. No quarantine is involved: the client has only stopped reading.
     */
    @ParameterizedTest(name = "{0} tls={1}")
    @CsvSource({"JDK,false", "JDK,true", "NETTY,false", "NETTY,true"})
    void serverCloseReturnsWhileAClientIsNotReading(String transport, boolean tls) throws Exception {
        TlsManager tlsManager = tls ? new TlsManager(new TlsConfig(dir.resolve("server.pem"), serverKs, trustStore,
                true, List.of("TLS_AES_256_GCM_SHA384"), List.of("TLSv1.3"), PASS)) : null;
        ConfigSnapshot store = largeStore();
        RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(new MetricsRegistry());
        SlowConsumerGovernor governor = new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), metrics);
        InetSocketAddress bind = new InetSocketAddress("127.0.0.1", 0);
        FanOutEndpoint s = "JDK".equals(transport)
                ? new FanOutServer(bind, tlsManager, new FanOutBuffer(16), new SnapshotReplaySource(() -> store),
                        FanOutConfig.defaults(), 4, 16, governor, metrics, Clock.system())
                : new NettyFanOutServer(bind, tlsManager, new FanOutBuffer(16), new SnapshotReplaySource(() -> store),
                        FanOutConfig.defaults(), 4, 16, governor, metrics, Clock.system());
        s.start();
        Socket stalled = open(s.localPort(), tls, stalledKs, 16 * 1024);
        stalled.getOutputStream().write(EdgeFrameCodec.encode(
                new EdgeFrame.Subscribe(true, List.of(), 0L, -1L, "edge-stalled")));
        stalled.getOutputStream().flush();
        Thread.sleep(3_000); // the snapshot fills the socket buffers and the writer blocks

        Thread closer = Thread.ofPlatform().daemon().start(s::close);
        closer.join(10_000);
        boolean returned = !closer.isAlive();
        if (!returned) {
            server = null; // the @AfterEach must not wait on it again; the client reset below frees it
            stalled.setSoLinger(true, 0);
            stalled.close();
        }
        assertTrue(returned, "server.close() did not return within 10 s while a client was not reading");
    }

    private Socket open(int port, boolean tls, Path keyStore, int receiveBuffer) throws Exception {
        Socket s = tls ? clientContext(keyStore).getSocketFactory().createSocket() : new Socket();
        s.setReceiveBufferSize(receiveBuffer);
        s.connect(new InetSocketAddress("127.0.0.1", port), 2_000);
        clients.add(s);
        if (s instanceof SSLSocket ssl) {
            ssl.setSoTimeout(5_000);
            ssl.startHandshake();
            ssl.setSoTimeout(0);
        }
        return s;
    }

    private static EdgeFrame readFrame(InputStream raw) throws IOException {
        DataInputStream in = new DataInputStream(raw);
        int length = in.readInt();
        byte[] header = {(byte) (length >>> 24), (byte) (length >>> 16), (byte) (length >>> 8), (byte) length};
        byte[] frame = new byte[EdgeFrameCodec.peekLength(header)];
        System.arraycopy(header, 0, frame, 0, 4);
        in.readFully(frame, 4, frame.length - 4);
        return EdgeFrameCodec.decode(frame);
    }

    /** 16 MiB in 32 values of 512 KiB: sixteen 1 MiB snapshot chunks, more than the socket buffers and queue hold. */
    private static ConfigSnapshot largeStore() {
        byte[] v = new byte[512 * 1024];
        java.util.Arrays.fill(v, (byte) 'x');
        HamtMap<String, VersionedValue> data = HamtMap.empty();
        for (int i = 0; i < 32; i++) {
            data = data.put("big/" + i, new VersionedValue(v, 1L, T0));
        }
        return new ConfigSnapshot(data, 1L, T0);
    }

    private static SSLContext clientContext(Path keyStore) throws Exception {
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(load(keyStore), PASS);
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
