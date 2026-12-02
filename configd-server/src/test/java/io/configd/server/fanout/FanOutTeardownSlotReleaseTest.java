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
 * A JDK fan-out connection's session slot is released within the farewell bound of RFC 06 F10-3
 * ({@link FanOutServer#BYE_WRITE_TIMEOUT_MS} without progress, then a reset) whichever thread tears it down, and
 * whether or not its client reads.
 * <ul>
 *   <li>A teardown run by another thread than the reader (here the session's, quarantining a client that reads
 *       nothing) lets the reader, which holds the slot, go as soon as it is done, not after the longest a teardown can
 *       take.</li>
 *   <li>Regression test for round-15 observation O-1: a teardown that finds the session writer gone when it hands it
 *       the farewell (the writer drained its queue and exited after the teardown won the connection) writes the
 *       farewell itself, and a client that reads nothing holds that write no longer than the bound either. The
 *       {@link FanOutServer.TeardownHook} forces the race: it ends the writer there, and fills the socket's buffers as
 *       the frames the writer wrote last would have.</li>
 * </ul>
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class FanOutTeardownSlotReleaseTest {

    private static final char[] PASS = "changeit".toCharArray();
    private static final long T0 = 1_700_000_000_000L;
    /**
     * How long after the farewell bound a released slot is waited for: scheduling slack on a slow runner, kept under
     * the farewell bound itself so that a farewell closed gracefully rather than reset (released about one bound later)
     * fails the test.
     */
    private static final long SLACK_MS = 1_500L;

    private static Path dir;
    private static Path serverKs;
    private static Path trustStore;
    private static Path clientKs;

    private FanOutServer server;
    private final List<Socket> clients = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void fixture() throws Exception {
        dir = Files.createTempDirectory("configd-teardown-slot-");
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

    /**
     * The session quarantines a client that reads nothing and tears its connection down; the reader, which holds the
     * slot, is not the thread that ran the teardown. The slot is free one farewell bound after the quarantine.
     */
    @ParameterizedTest(name = "tls={0}")
    @ValueSource(booleans = {false, true})
    void aTeardownByAnotherThreadThanTheReaderReleasesTheSlotWithinTheBound(boolean tls) throws Exception {
        AtomicLong quarantinedAtNanos = new AtomicLong();
        SlowConsumerPolicyConfig policy = new SlowConsumerPolicyConfig(
                500L, 1, 10, 60_000L, 600_000L, 3, 3_600_000L, 3_600_000L, 4_096);
        server = newServer(tls, new SlowConsumerGovernor(policy, quiet(quarantinedAtNanos)),
                FanOutServer.DEFAULT_TRANSPORT_QUEUE_FRAMES, 128);
        server.start();
        Socket stalled = open(server.localPort(), tls);
        subscribe(stalled);

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (quarantinedAtNanos.get() == 0L && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(quarantinedAtNanos.get() != 0L, "precondition: the stall rule quarantined the client");
        long releasedMs = awaitSlotsReleased(quarantinedAtNanos.get());
        String detail = "tls=" + tls + ": the slot of a quarantined client that reads nothing was released "
                + releasedMs + " ms after the quarantine (farewell bound " + FanOutServer.BYE_WRITE_TIMEOUT_MS + " ms)";
        System.out.println("slot-release " + detail);
        assertEquals(0, server.acceptedConnections(), detail);
        assertTrue(releasedMs <= FanOutServer.BYE_WRITE_TIMEOUT_MS + SLACK_MS, detail);
    }

    /**
     * The client subscribes, takes nothing more, and sends a corrupt frame; the reader tears the connection down. At the
     * hook the writer is ended and the socket's buffers are filled, so the farewell the teardown then writes itself
     * cannot be taken. The connection is reset, and its slot released, one farewell bound later.
     */
    @ParameterizedTest(name = "tls={0}")
    @ValueSource(booleans = {false, true})
    void aFarewellTheWriterNeverTookIsBoundedToo(boolean tls) throws Exception {
        // An empty store: the writer takes the few frames of the subscription and then waits in take().
        server = newServer(tls, new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), quiet(null)), 8, 0);
        AtomicInteger hookRuns = new AtomicInteger();
        AtomicReference<String> hookProblem = new AtomicReference<>();
        AtomicLong handedOffAtNanos = new AtomicLong();
        server.teardownHookForTest((writer, socket) -> {
            hookRuns.incrementAndGet();
            writer.interrupt(); // in take(): it exits without a farewell, as one that found its queue drained does
            writer.join(5_000);
            if (writer.isAlive()) {
                hookProblem.set("the writer did not exit");
            } else if (!fillUntilStuck(socket)) {
                hookProblem.set("the socket's buffers did not fill");
            }
            handedOffAtNanos.set(System.nanoTime());
        });
        server.start();
        Socket client = open(server.localPort(), tls);
        subscribe(client);
        awaitSubscribed();

        byte[] corrupt = EdgeFrameCodec.encode(new EdgeFrame.CursorAck(1L));
        corrupt[corrupt.length - 1] ^= 0x5A;
        client.getOutputStream().write(corrupt);
        client.getOutputStream().flush();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (handedOffAtNanos.get() == 0L && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(1, hookRuns.get(), "precondition: the teardown reached the hook");
        assertEquals(null, hookProblem.get(), "precondition: the race was forced");
        long releasedMs = awaitSlotsReleased(handedOffAtNanos.get());
        String detail = "tls=" + tls + ": a farewell written by the teardown to a client that reads nothing; the slot "
                + "was released " + releasedMs + " ms after the hand-off (farewell bound "
                + FanOutServer.BYE_WRITE_TIMEOUT_MS + " ms)";
        System.out.println("farewell-race " + detail);
        assertEquals(0, server.acceptedConnections(), detail);
        assertTrue(releasedMs <= FanOutServer.BYE_WRITE_TIMEOUT_MS + SLACK_MS, detail);
    }

    /** Waits, up to the bound and 8 s more, for every slot to be released; returns the ms since {@code fromNanos}. */
    private long awaitSlotsReleased(long fromNanos) throws InterruptedException {
        long deadline = fromNanos + TimeUnit.MILLISECONDS.toNanos(FanOutServer.BYE_WRITE_TIMEOUT_MS + 8_000L);
        while (server.acceptedConnections() > 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - fromNanos);
    }

    /** Writes from the server's side until a write has not returned for 500 ms: the client reads nothing. */
    private static boolean fillUntilStuck(Socket socket) throws InterruptedException {
        AtomicLong written = new AtomicLong();
        Thread.ofVirtual().name("slot-test-filler").start(() -> {
            byte[] chunk = new byte[16 * 1024];
            try {
                OutputStream out = socket.getOutputStream();
                while (true) {
                    out.write(chunk);
                    out.flush();
                    written.addAndGet(chunk.length);
                }
            } catch (IOException resetOrClosed) {
                // the teardown's reset fails the stuck write
            }
        });
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        long last = -1;
        long stableSince = System.nanoTime();
        while (System.nanoTime() < deadline) {
            Thread.sleep(20);
            long now = written.get();
            if (now != last) {
                last = now;
                stableSince = System.nanoTime();
            } else if (now > 0 && System.nanoTime() - stableSince >= 500_000_000L) {
                return true;
            }
        }
        return false;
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
        Thread.sleep(500);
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
