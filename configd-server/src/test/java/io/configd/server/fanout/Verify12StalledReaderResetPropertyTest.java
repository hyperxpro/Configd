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
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-12 property: the release of a quarantined client that reads nothing is a reset (SO_LINGER 0), not a graceful
 * close. A graceful close would leave the unread bytes (up to the send buffer, megabytes) in the kernel, retransmitted
 * into a zero window for minutes after the fd is gone, and the client would read them and then a clean EOF, as if
 * the server had ended normally. Killed by dropping the SO_LINGER line in {@code NettyFanOutServer.reset}, which no
 * other test notices.
 *
 * <p>After the server has released the connection, the client drains: it must end with a reset, not EOF.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class Verify12StalledReaderResetPropertyTest {

    private static final char[] PASS = "changeit".toCharArray();
    private static final long T0 = 1_700_000_000_000L;

    private static Path dir;

    private FanOutEndpoint server;
    private final List<Socket> clients = new ArrayList<>();

    @BeforeAll
    static void fixture() throws Exception {
        dir = Files.createTempDirectory("configd-v12-reset-");
        for (String who : List.of("server", "client")) {
            keytool("-genkeypair", "-alias", who, "-keyalg", "EC", "-groupname", "secp256r1", "-sigalg",
                    "SHA256withECDSA", "-dname", "CN=" + (who.equals("server") ? "localhost" : "edge-v12") + ",O=t",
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
        for (Socket s : clients) {
            try {
                s.setSoTimeout(0);
                s.setSoLinger(true, 0);
                s.close();
            } catch (IOException ignored) {
            }
        }
        if (server != null) {
            // On a thread of its own and waited for a bounded time: close() is under test here, and one that hangs
            // must fail the run rather than hold it.
            Thread closer = Thread.ofPlatform().daemon().start(server::close);
            closer.join(10_000);
            assertTrue(!closer.isAlive(), "server.close() did not return within 10 s");
        }
    }

    @ParameterizedTest(name = "{0} tls={1}")
    @CsvSource({"JDK,false", "JDK,true", "NETTY,false", "NETTY,true"})
    void aQuarantinedStalledReaderIsReset(String transport, boolean tls) throws Exception {
        AtomicInteger quarantines = new AtomicInteger();
        SlowConsumerPolicyConfig policy = new SlowConsumerPolicyConfig(
                500L, 1, 10, 60_000L, 600_000L, 3, 3_600_000L, 3_600_000L, 4_096);
        TlsManager tlsManager = tls ? new TlsManager(new TlsConfig(dir.resolve("server.pem"),
                dir.resolve("server.p12"), dir.resolve("trust.p12"), true, List.of("TLS_AES_256_GCM_SHA384"),
                List.of("TLSv1.3"), PASS)) : null;
        ConfigSnapshot store = largeStore(32);
        RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(new MetricsRegistry());
        SlowConsumerGovernor governor = new SlowConsumerGovernor(policy, counting(quarantines));
        InetSocketAddress bind = new InetSocketAddress("127.0.0.1", 0);
        server = "JDK".equals(transport)
                ? new FanOutServer(bind, tlsManager, new FanOutBuffer(16), new SnapshotReplaySource(() -> store),
                        FanOutConfig.defaults(), 8, 4, governor, metrics, Clock.system())
                : new NettyFanOutServer(bind, tlsManager, new FanOutBuffer(16), new SnapshotReplaySource(() -> store),
                        FanOutConfig.defaults(), 8, 4, governor, metrics, Clock.system());
        server.start();
        Socket s = tls ? clientContext().getSocketFactory().createSocket() : new Socket();
        s.setReceiveBufferSize(16 * 1024);
        s.connect(new InetSocketAddress("127.0.0.1", server.localPort()), 2_000);
        clients.add(s);
        if (s instanceof SSLSocket ssl) {
            ssl.startHandshake();
        }
        s.getOutputStream().write(EdgeFrameCodec.encode(
                new EdgeFrame.Subscribe(true, List.of(), 0L, -1L, "edge-v12-reset")));
        s.getOutputStream().flush();
        // ... and reads nothing until the server has released it.

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (quarantines.get() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(quarantines.get() > 0, "precondition: the stall rule quarantined the client");
        if (server instanceof NettyFanOutServer n) {
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (n.acceptedConnections() > 0 && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertTrue(n.acceptedConnections() == 0, "precondition: the server released the connection");
        }
        Thread.sleep(FanOutServer.BYE_WRITE_TIMEOUT_MS + 2_000L);

        long read = 0;
        String end;
        byte[] buf = new byte[64 * 1024];
        s.setSoTimeout(10_000);
        try {
            InputStream in = s.getInputStream();
            while (true) {
                int r = in.read(buf);
                if (r < 0) {
                    end = "EOF";
                    break;
                }
                read += r;
            }
        } catch (SocketTimeoutException open) {
            end = "still open";
        } catch (IOException reset) {
            end = "reset (" + reset + ")";
        }
        String detail = transport + " tls=" + tls + ": the released client then read " + read + " bytes and saw "
                + end;
        System.out.println("V12-reset " + detail);
        assertTrue(end.startsWith("reset"), "the release of a stalled reader must be a reset: " + detail);
    }

    private static FanOutSessionMetrics counting(AtomicInteger quarantines) {
        return new FanOutSessionMetrics() {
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
    }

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
        kmf.init(load(dir.resolve("client.p12")), PASS);
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(load(dir.resolve("trust.p12")));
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

    private static void keytool(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        cmd.addAll(List.of(args));
        int rc = new ProcessBuilder(cmd).redirectErrorStream(true).inheritIO().start().waitFor();
        assertTrue(rc == 0, "keytool failed: " + cmd);
    }
}
