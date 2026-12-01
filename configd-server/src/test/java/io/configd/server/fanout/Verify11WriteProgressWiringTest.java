package io.configd.server.fanout;

import io.configd.common.Clock;
import io.configd.distribution.FanOutBuffer;
import io.configd.distribution.SnapshotReplaySource;
import io.configd.distribution.fanout.FanOutConfig;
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
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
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
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Round-11 wiring property of the Netty transport's write progress (RFC 02 W8-6): {@code bytesWritten} counts what the
 * socket is given, TLS records and handshake included, because the counter is the pipeline's first handler, below the
 * {@code SslHandler}. A pass-through proxy counts the bytes the server puts on the wire; once a subscriber has read a
 * snapshot and the stream is quiet between heartbeats, the server's count equals the proxy's exactly. A counter above
 * the {@code SslHandler} would count plaintext frames, a frame at a time, and never match over mTLS.
 */
@Timeout(120)
class Verify11WriteProgressWiringTest {

    private static final char[] PASS = "changeit".toCharArray();
    private static final long T0 = 1_700_000_000_000L;

    private static Path dir;
    private static Path serverKs;
    private static Path clientKs;
    private static Path trustStore;

    private NettyFanOutServer server;
    private final List<AutoCloseable> closeables = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void fixture() throws Exception {
        dir = Files.createTempDirectory("configd-v11-wiring-");
        serverKs = dir.resolve("server.p12");
        clientKs = dir.resolve("client.p12");
        trustStore = dir.resolve("trust.p12");
        keytool("-genkeypair", "-alias", "server", "-keyalg", "EC", "-groupname", "secp256r1", "-sigalg",
                "SHA256withECDSA", "-dname", "CN=localhost,O=configd-test", "-ext", "san=dns:localhost,ip:127.0.0.1",
                "-storetype", "PKCS12", "-keystore", serverKs.toString(), "-storepass", "changeit", "-keypass",
                "changeit", "-validity", "1");
        keytool("-genkeypair", "-alias", "client", "-keyalg", "EC", "-groupname", "secp256r1", "-sigalg",
                "SHA256withECDSA", "-dname", "CN=edge-wiring,O=configd-test", "-storetype", "PKCS12", "-keystore",
                clientKs.toString(), "-storepass", "changeit", "-keypass", "changeit", "-validity", "1");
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
    void stop() {
        for (AutoCloseable c : closeables) {
            try {
                c.close();
            } catch (Exception ignored) {
            }
        }
        if (server != null) {
            server.close();
        }
    }

    @ParameterizedTest(name = "tls={0}")
    @ValueSource(booleans = {false, true})
    void theCountIsWhatTheSocketWasGiven(boolean tls) throws Exception {
        TlsManager tlsManager = tls ? new TlsManager(new TlsConfig(dir.resolve("server.pem"), serverKs, trustStore,
                true, List.of("TLS_AES_256_GCM_SHA384"), List.of("TLSv1.3"), PASS)) : null;
        ConfigSnapshot store = store();
        RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(new MetricsRegistry());
        server = new NettyFanOutServer(new InetSocketAddress("127.0.0.1", 0), tlsManager, new FanOutBuffer(16),
                new SnapshotReplaySource(() -> store), FanOutConfig.defaults(), FanOutServer.DEFAULT_TRANSPORT_QUEUE_FRAMES,
                FanOutServer.DEFAULT_MAX_SESSIONS, new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), metrics),
                metrics, Clock.system());
        server.start();
        AtomicLong onTheWire = new AtomicLong();
        int proxyPort = countingProxy(server.localPort(), onTheWire);

        Socket client = tls ? clientContext().getSocketFactory().createSocket() : new Socket();
        client.connect(new InetSocketAddress("127.0.0.1", proxyPort), 2_000);
        closeables.add(client);
        client.setSoTimeout(20_000);
        OutputStream out = client.getOutputStream();
        out.write(EdgeFrameCodec.encode(new EdgeFrame.Subscribe(true, List.of(), 0L, -1L, "edge-wiring")));
        out.flush();
        DataInputStream in = new DataInputStream(client.getInputStream());
        EdgeFrame f;
        do {
            f = readFrame(in);
        } while (!(f instanceof EdgeFrame.SnapshotEnd));
        Thread drain = Thread.ofPlatform().daemon().start(() -> {
            try {
                while (true) {
                    readFrame(in); // heartbeats, read as they come
                }
            } catch (IOException ignored) {
                // closed
            }
        });
        closeables.add(drain::interrupt);

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        long counted = -1;
        long wire = -1;
        while (System.nanoTime() < deadline) {
            wire = onTheWire.get();
            counted = server.bytesWrittenToClients();
            if (counted == wire && onTheWire.get() == wire) {
                return;
            }
            Thread.sleep(5);
        }
        fail("over " + (tls ? "mTLS" : "plaintext") + " the transport's write count never matched the bytes it put "
                + "on the wire: counted " + counted + ", on the wire " + wire);
    }

    /** A proxy that forwards both ways and counts the server-to-client bytes it forwards. */
    private int countingProxy(int upstreamPort, AtomicLong downBytes) throws IOException {
        ServerSocket proxy = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
        closeables.add(proxy);
        Thread.ofPlatform().daemon().start(() -> {
            try {
                Socket edge = proxy.accept();
                Socket up = new Socket();
                up.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), upstreamPort), 2_000);
                closeables.add(edge);
                closeables.add(up);
                Thread.ofPlatform().daemon().start(() -> pump(edge, up, null));
                pump(up, edge, downBytes);
            } catch (IOException ignored) {
                // closed
            }
        });
        return proxy.getLocalPort();
    }

    private static void pump(Socket from, Socket to, AtomicLong count) {
        byte[] buf = new byte[64 * 1024];
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            int n;
            while ((n = in.read(buf)) > 0) {
                if (count != null) {
                    count.addAndGet(n);
                }
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException ignored) {
            // closed
        }
    }

    private static EdgeFrame readFrame(DataInputStream in) throws IOException {
        int length = in.readInt();
        byte[] header = {(byte) (length >>> 24), (byte) (length >>> 16), (byte) (length >>> 8), (byte) length};
        byte[] frame = new byte[EdgeFrameCodec.peekLength(header)];
        System.arraycopy(header, 0, frame, 0, 4);
        in.readFully(frame, 4, frame.length - 4);
        return EdgeFrameCodec.decode(frame);
    }

    /** About 600 KiB: one snapshot chunk, about 37 TLS records. */
    private static ConfigSnapshot store() {
        byte[] v = new byte[200 * 1024];
        java.util.Arrays.fill(v, (byte) 'y');
        HamtMap<String, VersionedValue> data = HamtMap.empty();
        for (int i = 0; i < 3; i++) {
            data = data.put("w/" + i, new VersionedValue(v, 1L, T0));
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

    private static void keytool(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        cmd.addAll(List.of(args));
        int rc = new ProcessBuilder(cmd).redirectErrorStream(true).inheritIO().start().waitFor();
        assertTrue(rc == 0, "keytool failed: " + cmd);
    }
}
