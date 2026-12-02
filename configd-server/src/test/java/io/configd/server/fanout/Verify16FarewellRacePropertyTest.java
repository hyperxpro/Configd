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
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.DataInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Round-16 property of the O-1 bounded farewell: a farewell written by the teardown on its own {@code edge-farewell}
 * thread never shares the socket with the session writer, so a client that IS reading decodes an intact stream ending
 * in the ERROR_CLOSE. The {@link FanOutServer.TeardownHook} forces the hand-off race on every other connection (it ends
 * the writer in take() before the farewell is handed to it, so the teardown writes it itself); on the others the
 * writer writes the farewell. Fifteen connections per transport, each read to EOF and decoded frame by frame.
 */
@Timeout(value = 240, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class Verify16FarewellRacePropertyTest {

    private static final char[] PASS = "changeit".toCharArray();
    private static final long T0 = 1_700_000_000_000L;
    /** How long after the farewell bound a released slot is waited for: scheduling slack on a slow runner. */
    private static final long SLACK_MS = 3_000L;

    private static Path dir;
    private static Path serverKs;
    private static Path trustStore;
    private static Path clientKs;

    private FanOutServer server;
    private final List<Socket> clients = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void fixture() throws Exception {
        dir = Files.createTempDirectory("configd-v16-farewell-");
        serverKs = dir.resolve("server.p12");
        trustStore = dir.resolve("trust.p12");
        clientKs = dir.resolve("client.p12");
        keytool("-genkeypair", "-alias", "server", "-keyalg", "EC", "-groupname", "secp256r1", "-sigalg",
                "SHA256withECDSA", "-dname", "CN=localhost,O=configd-test", "-ext", "san=dns:localhost,ip:127.0.0.1",
                "-storetype", "PKCS12", "-keystore", serverKs.toString(), "-storepass", "changeit", "-keypass",
                "changeit", "-validity", "1");
        keytool("-genkeypair", "-alias", "client", "-keyalg", "EC", "-groupname", "secp256r1", "-sigalg",
                "SHA256withECDSA", "-dname", "CN=edge-slot,O=configd-test", "-ext", "san=dns:localhost,ip:127.0.0.1",
                "-storetype", "PKCS12", "-keystore", clientKs.toString(), "-storepass", "changeit", "-keypass",
                "changeit", "-validity", "1");
        for (String alias : List.of("server", "client")) {
            Path ks = "server".equals(alias) ? serverKs : clientKs;
            Path pem = dir.resolve(alias + ".pem");
            keytool("-exportcert", "-alias", alias, "-keystore", ks.toString(), "-storepass", "changeit", "-rfc",
                    "-file", pem.toString());
            keytool("-importcert", "-alias", alias, "-file", pem.toString(), "-keystore", trustStore.toString(),
                    "-storepass", "changeit", "-storetype", "PKCS12", "-noprompt");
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
        // Bounded (JUnit's @Timeout does not cover lifecycle methods): closes on a daemon thread, waited 10 s.
        List<Socket> toClose = new ArrayList<>(clients);
        FanOutServer s = server;
        Thread closer = Thread.ofPlatform().daemon().start(() -> {
            for (Socket c : toClose) {
                try {
                    c.setSoTimeout(1); // a TLS close can otherwise read for the close_notify first
                    c.setSoLinger(true, 0);
                    c.close();
                } catch (IOException ignored) {
                }
            }
            if (s != null) {
                s.close();
            }
        });
        closer.join(10_000);
        assertTrue(!closer.isAlive(), "teardown did not finish within 10 s");
    }

    @ParameterizedTest(name = "tls={0}")
    @ValueSource(booleans = {false, true})
    void aReadingClientDecodesAnIntactStreamEndingInTheFarewellWhicheverThreadWritesIt(boolean tls)
            throws Exception {
        server = newServer(tls, new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), quiet(null)), 64, 0);
        AtomicInteger connection = new AtomicInteger();
        AtomicInteger forced = new AtomicInteger();
        AtomicReference<String> hookProblem = new AtomicReference<>();
        server.teardownHookForTest((writer, socket) -> {
            if (connection.get() % 2 == 1) {
                writer.interrupt(); // in take(): it exits without a farewell; the teardown writes it itself
                writer.join(5_000);
                if (writer.isAlive()) {
                    hookProblem.set("the writer did not exit");
                }
                forced.incrementAndGet();
            }
        });
        server.start();
        List<String> problems = new ArrayList<>();
        int n = 15;
        for (int i = 0; i < n; i++) {
            connection.set(i);
            Socket client = open(server.localPort(), tls);
            subscribe(client);
            awaitSubscribed();
            List<EdgeFrame> frames = new CopyOnWriteArrayList<>();
            AtomicReference<Throwable> readFailure = new AtomicReference<>();
            Thread reader = Thread.ofPlatform().daemon().start(() -> {
                try {
                    DataInputStream in = new DataInputStream(client.getInputStream());
                    for (EdgeFrame f; (f = readFrame(in)) != null; ) {
                        frames.add(f);
                    }
                } catch (Throwable t) {
                    readFailure.set(t);
                }
            });
            byte[] corrupt = EdgeFrameCodec.encode(new EdgeFrame.CursorAck(1L));
            corrupt[corrupt.length - 1] ^= 0x5A;
            client.getOutputStream().write(corrupt);
            client.getOutputStream().flush();
            reader.join(15_000);
            EdgeFrame last = frames.isEmpty() ? null : frames.get(frames.size() - 1);
            boolean clean = !reader.isAlive() && readFailure.get() == null && last instanceof EdgeFrame.ErrorClose;
            if (!clean) {
                problems.add("connection " + i + (i % 2 == 1 ? " (forced)" : "") + ": " + frames.size()
                        + " frames, last " + (last == null ? null : last.getClass().getSimpleName()) + ", read "
                        + (reader.isAlive() ? "still running" : "ended with " + readFailure.get()));
            }
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (server.acceptedConnections() > 0 && System.nanoTime() < until) {
                Thread.sleep(10);
            }
        }
        System.out.println("V16 farewell-race tls=" + tls + ": " + n + " connections, " + forced.get()
                + " forced hand-offs, problems " + problems);
        assertEquals(null, hookProblem.get(), "precondition: the race was forced");
        assertTrue(forced.get() >= n / 2, "precondition: the hand-off race was forced " + forced.get() + " times");
        assertTrue(problems.isEmpty(), "every reading client decoded an intact stream ending in ERROR_CLOSE: "
                + problems);
    }

    private static EdgeFrame readFrame(DataInputStream in) throws IOException {
        int length;
        try {
            length = in.readInt();
        } catch (java.io.EOFException eof) {
            return null;
        }
        byte[] header = {(byte) (length >>> 24), (byte) (length >>> 16), (byte) (length >>> 8), (byte) length};
        byte[] frame = new byte[EdgeFrameCodec.peekLength(header)];
        System.arraycopy(header, 0, frame, 0, 4);
        in.readFully(frame, 4, frame.length - 4);
        return EdgeFrameCodec.decode(frame);
    }

    /**
     * Waits until the server has written the subscription's first frames, and a little more: the writer is then in
     * take() but for a heartbeat now and then.
     */
    private void awaitSubscribed() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (server.bytesWrittenToClients() == 0L) {
            if (System.nanoTime() > deadline) {
                fail("the server wrote nothing to the subscribed client");
            }
            Thread.sleep(20);
        }
        Thread.sleep(300);
    }

    private FanOutServer newServer(boolean tls, SlowConsumerGovernor governor, int queueFrames, int halfMiBValues)
            throws Exception {
        TlsManager tlsManager = tls ? new TlsManager(new TlsConfig(dir.resolve("server.pem"), serverKs, trustStore,
                true, List.of("TLS_AES_256_GCM_SHA384"), List.of("TLSv1.3"), PASS)) : null;
        ConfigSnapshot store = store(halfMiBValues);
        RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(new MetricsRegistry());
        return new FanOutServer(new InetSocketAddress("127.0.0.1", 0), tlsManager, new FanOutBuffer(16),
                new SnapshotReplaySource(() -> store), FanOutConfig.defaults(), queueFrames, 16, governor, metrics,
                Clock.system());
    }

    private static void subscribe(Socket client) throws IOException {
        client.getOutputStream().write(EdgeFrameCodec.encode(
                new EdgeFrame.Subscribe(true, List.of(), 0L, -1L, "edge-slot")));
        client.getOutputStream().flush();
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

    private static FanOutSessionMetrics quiet(AtomicLong quarantinedAtNanos) {
        return new FanOutSessionMetrics() {
            @Override public void onNotifyBatch(int n, int bytes) { }
            @Override public void onQueueDepth(int depth) { }
            @Override public void onSlowConsumerWarning() { }
            @Override public void onDemotion(String reason) { }
            @Override public void onSnapshotTransfer() { }
            @Override public void onHeartbeat() { }
            @Override public void onSessionClosed(String reason) { }
            @Override public void onQuarantine() {
                if (quarantinedAtNanos != null) {
                    quarantinedAtNanos.compareAndSet(0L, System.nanoTime());
                }
            }
        };
    }

    /** {@code values} of 512 KiB: two per 1 MiB snapshot chunk. */
    private static ConfigSnapshot store(int values) {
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

    private static void keytool(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        cmd.addAll(List.of(args));
        int rc = new ProcessBuilder(cmd).redirectErrorStream(true).inheritIO().start().waitFor();
        assertTrue(rc == 0, "keytool failed: " + cmd);
    }
}
