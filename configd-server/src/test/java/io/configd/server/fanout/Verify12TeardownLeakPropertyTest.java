package io.configd.server.fanout;

import com.sun.management.HotSpotDiagnosticMXBean;
import io.configd.common.Clock;
import io.configd.common.auth.AuthResult;
import io.configd.common.auth.Authenticator;
import io.configd.common.auth.AuthenticatorChain;
import io.configd.common.auth.Credential;
import io.configd.common.auth.DenyReason;
import io.configd.common.auth.Principal;
import io.configd.distribution.CommitNotificationSource;
import io.configd.distribution.FanOutBuffer;
import io.configd.distribution.ReplaySource;
import io.configd.distribution.SnapshotReplaySource;
import io.configd.distribution.fanout.FanOutConfig;
import io.configd.distribution.fanout.FanOutSessionMetrics;
import io.configd.distribution.fanout.ShardResolver;
import io.configd.distribution.fanout.SlowConsumerGovernor;
import io.configd.distribution.fanout.SlowConsumerPolicyConfig;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.WatchCursor;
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

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-12 properties of the #111/#112 teardown: nothing leaks under quarantine churn, and the JDK transport's
 * {@code close()} returns within about one bye bound however many TLS clients have stopped reading.
 *
 * <p>Churn: waves of clients, each a distinct token identity (so no quarantine refusal short-circuits the cycle),
 * subscribe to an 8 MiB store, read nothing, are quarantined by a fast stall rule and torn down (a reset of the stuck
 * writer: {@code BoundedClose.reset} on JDK, {@code writeByeThenClose}'s deadline on Netty). After the churn and the
 * client ends are closed, the process's open descriptors and the virtual threads of the teardown machinery
 * ({@code socket-close}, {@code edge-writer-*}, {@code edge-session-*}, {@code edge-expiry-teardown}) are back where
 * they started.
 */
@Timeout(value = 600, unit = TimeUnit.SECONDS)
class Verify12TeardownLeakPropertyTest {

    private static final char[] PASS = "changeit".toCharArray();
    private static final long T0 = 1_700_000_000_000L;
    private static final ShardResolver SINGLE_SHARD = t -> new int[]{0};
    private static final Pattern TEARDOWN_THREAD = Pattern.compile(
            "\"name\": \"(socket-close|edge-writer-[^\"]*|edge-session-[^\"]*|edge-expiry-teardown)\"");

    private static Path dir;

    private FanOutEndpoint server;
    private final List<Socket> clients = new ArrayList<>();

    @BeforeAll
    static void fixture() throws Exception {
        dir = Files.createTempDirectory("configd-v12-leak-");
        keytool("-genkeypair", "-alias", "server", "-keyalg", "EC", "-groupname", "secp256r1",
                "-sigalg", "SHA256withECDSA", "-dname", "CN=localhost,O=configd-test",
                "-ext", "san=dns:localhost,ip:127.0.0.1", "-validity", "1", "-storetype", "PKCS12",
                "-keystore", dir.resolve("server.p12").toString(), "-storepass", "changeit", "-keypass", "changeit");
        keytool("-exportcert", "-alias", "server", "-keystore", dir.resolve("server.p12").toString(),
                "-storepass", "changeit", "-rfc", "-file", dir.resolve("server.pem").toString());
        keytool("-importcert", "-alias", "server", "-file", dir.resolve("server.pem").toString(),
                "-keystore", dir.resolve("trust.p12").toString(), "-storepass", "changeit", "-storetype", "PKCS12",
                "-noprompt");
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
        closeClients();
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
    void quarantineChurnLeavesNoDescriptorsOrTeardownThreads(String transport, boolean tls) throws Exception {
        String only = System.getProperty("v12.only"); // e.g. "JDK,true": a long soak of one combination
        org.junit.jupiter.api.Assumptions.assumeTrue(only == null || only.equals(transport + "," + tls));
        int waves = Integer.getInteger("v12.waves", 10);
        int perWave = Integer.getInteger("v12.perWave", 10);
        AtomicInteger quarantines = new AtomicInteger();
        SlowConsumerPolicyConfig policy = new SlowConsumerPolicyConfig(
                500L, 1, 10, 60_000L, 1L, 1_000_000, 3_600_000L, 1L, 100_000);
        server = newServer(transport, tls, new SlowConsumerGovernor(policy, counting(quarantines)), 8, 16);
        server.start();
        int port = server.localPort();

        // One warm-up wave: first-use class loading, pools and caches are not leaks.
        int id = 0;
        id = wave(port, tls, perWave, id, quarantines);
        settle(transport);
        long fdBase = openFds();
        int threadsBase = teardownThreads();
        assertCensusSeesATeardownThread(threadsBase);
        List<String> trace = new ArrayList<>();
        for (int w = 0; w < waves; w++) {
            id = wave(port, tls, perWave, id, quarantines);
            trace.add("wave " + (w + 1) + ": fds " + openFds());
        }
        settle(transport);
        long fdAfter = openFds();
        int threadsAfter = teardownThreads();
        String detail = transport + " tls=" + tls + ": " + (waves * perWave) + " stalled-client quarantine cycles; "
                + "fds " + fdBase + " -> " + fdAfter + ", teardown virtual threads " + threadsBase + " -> "
                + threadsAfter + "; " + trace;
        long writtenAfter = server instanceof NettyFanOutServer ns ? ns.bytesWrittenToClients()
                : ((FanOutServer) server).bytesWrittenToClients();
        detail += "; bytesWrittenToClients after " + writtenAfter;
        System.out.println("V12-leak " + detail);
        assertEquals(0L, writtenAfter, "a closed connection is still counted by bytesWrittenToClients(), so the "
                + "server still holds it: " + detail);
        assertTrue(fdAfter <= fdBase + 4, "open descriptors grew: " + detail);
        assertTrue(threadsAfter <= threadsBase, "teardown threads grew: " + detail);
    }

    /**
     * Fifty TLS clients stop reading with their server writers stuck; {@code close()} starts every close at once and
     * resets those still waiting after one bound, so it returns in about {@code BYE_WRITE_TIMEOUT_MS}, not fifty.
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource({"JDK", "NETTY"})
    void closeReturnsWithinOneBoundWithFiftyStalledTlsClients(String transport) throws Exception {
        int n = 50;
        server = newServer(transport, true, new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(),
                counting(new AtomicInteger())), 4, 16);
        server.start();
        for (int i = 0; i < n; i++) {
            stalledClient(server.localPort(), true, "tok-" + i);
        }
        java.util.function.LongSupplier written = server instanceof NettyFanOutServer ns
                ? ns::bytesWrittenToClients : ((FanOutServer) server)::bytesWrittenToClients;
        long last = -1;
        long stableSince = System.nanoTime();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < deadline) {
            long now = written.getAsLong();
            if (now != last) {
                last = now;
                stableSince = System.nanoTime();
            } else if (now > (long) n * 64 * 1024 && System.nanoTime() - stableSince > 1_000_000_000L) {
                break;
            }
            Thread.sleep(50);
        }
        assertTrue(last > (long) n * 64 * 1024, "precondition: every connection's writer filled its buffers ("
                + last + " bytes written)");

        long start = System.nanoTime();
        Thread closer = Thread.ofPlatform().daemon().start(server::close);
        closer.join(60_000);
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        boolean returned = !closer.isAlive();
        server = null;
        System.out.println("V12-close " + transport + ": close() with " + n + " stalled TLS clients took " + tookMs
                + " ms");
        assertTrue(returned, transport + ": close() did not return within 60 s with " + n + " stalled TLS clients");
        assertTrue(tookMs < FanOutServer.BYE_WRITE_TIMEOUT_MS + 4_000L, transport + ": close() with " + n
                + " stalled TLS clients took " + tookMs + " ms, more than one bound ("
                + FanOutServer.BYE_WRITE_TIMEOUT_MS + " ms) plus 4 s");
    }

    private int wave(int port, boolean tls, int perWave, int id, AtomicInteger quarantines) throws Exception {
        int before = quarantines.get();
        for (int i = 0; i < perWave; i++) {
            stalledClient(port, tls, "tok-" + (id++));
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (quarantines.get() < before + perWave && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(quarantines.get() >= before + perWave, "precondition: the wave's " + perWave
                + " stalled clients were quarantined (" + (quarantines.get() - before) + ")");
        // The server resets each within the bye bound; the bound runs from the farewell, which on Netty over TLS the
        // event loop reaches only after encrypting what was queued before it.
        if (server instanceof NettyFanOutServer n) {
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (n.acceptedConnections() > 0 && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertTrue(n.acceptedConnections() == 0, "precondition: Netty released the wave's connections");
        } else {
            Thread.sleep(FanOutServer.BYE_WRITE_TIMEOUT_MS + 2_000L);
        }
        closeClients();
        return id;
    }

    private void settle(String transport) throws InterruptedException {
        Thread.sleep(3_000);
        System.gc();
        Thread.sleep(500);
    }

    private void stalledClient(int port, boolean tls, String token) throws Exception {
        Socket s = tls ? clientContext().getSocketFactory().createSocket() : new Socket();
        s.setReceiveBufferSize(16 * 1024);
        s.connect(new InetSocketAddress("127.0.0.1", port), 2_000);
        clients.add(s);
        if (s instanceof SSLSocket ssl) {
            ssl.setSoTimeout(10_000);
            ssl.startHandshake();
        }
        s.getOutputStream().write(EdgeFrameCodec.encode(new EdgeFrame.Auth(new Credential.BearerToken(token)),
                EdgeFrameCodec.EDGE_WIRE_VERSION_V4));
        s.getOutputStream().write(EdgeFrameCodec.encode(
                new EdgeFrame.Subscribe(true, List.of(), 0L, -1L, "edge-" + token)));
        s.getOutputStream().flush();
        // ... and never reads.
    }

    private void closeClients() {
        for (Socket s : clients) {
            try {
                s.setSoTimeout(0); // else an SSLSocket close waits up to SO_TIMEOUT for a byte from a silent peer
                s.setSoLinger(true, 0);
                s.close();
            } catch (IOException ignored) {
            }
        }
        clients.clear();
    }

    private static long openFds() throws IOException {
        try (var fds = Files.list(Path.of("/proc/self/fd"))) {
            return fds.count();
        }
    }

    /**
     * Positive control for the census: a parked virtual thread named like the teardown machinery's is counted.
     * Deterministic, unlike sampling live connections, and taken from an idle server: the census is a thread dump,
     * and on JDK 25.0.5 a dump that snapshots a virtual thread while it mounts or unmounts can crash the VM (SIGSEGV
     * in GetThreadSnapshotClosure), so it is only ever taken while the server under test is quiet.
     */
    private static void assertCensusSeesATeardownThread(int base) throws Exception {
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread probe = Thread.ofVirtual().name("socket-close").start(() -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            while (probe.getState() != Thread.State.WAITING) {
                Thread.sleep(5);
            }
            int seen = teardownThreads();
            assertTrue(seen >= base + 1, "positive control: the census counts a parked socket-close thread ("
                    + base + " -> " + seen + ")");
        } finally {
            release.countDown();
            probe.join(10_000);
        }
    }

    /** Live virtual (and platform) threads of the fan-out teardown machinery, from a JSON thread dump. */
    private static int teardownThreads() throws IOException {
        Path dump = Files.createTempFile(dir, "threads-", ".json");
        Files.delete(dump);
        ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class)
                .dumpThreads(dump.toString(), HotSpotDiagnosticMXBean.ThreadDumpFormat.JSON);
        String json = Files.readString(dump);
        Files.delete(dump);
        Matcher m = TEARDOWN_THREAD.matcher(json);
        int count = 0;
        while (m.find()) {
            count++;
        }
        return count;
    }

    private FanOutEndpoint newServer(String transport, boolean tls, SlowConsumerGovernor governor, int queueFrames,
                                     int halfMiBValues) throws Exception {
        TlsManager tlsManager = tls ? new TlsManager(new TlsConfig(dir.resolve("server.pem"),
                dir.resolve("server.p12"), dir.resolve("trust.p12"), true, List.of("TLS_AES_256_GCM_SHA384"),
                List.of("TLSv1.3"), PASS)) : null;
        Authenticator a = new Authenticator() {
            @Override public String type() {
                return "v12-bearer";
            }
            @Override public boolean canAttempt(Credential c) {
                return c instanceof Credential.BearerToken;
            }
            @Override public AuthResult authenticate(Credential c) {
                String tok = ((Credential.BearerToken) c).token();
                return tok.startsWith("tok-")
                        ? new AuthResult.Authenticated(new Principal("p-" + tok, Set.of(), "test"))
                        : new AuthResult.Denied(DenyReason.INVALID_CREDENTIAL, "unknown token");
            }
        };
        EdgeAuthConfig edgeAuth = new EdgeAuthConfig(new AuthenticatorChain(List.of(a)), 16_384, 8_192, 3_600_000L);
        ConfigSnapshot store = largeStore(halfMiBValues);
        RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(new MetricsRegistry());
        InetSocketAddress bind = new InetSocketAddress("127.0.0.1", 0);
        Map<Integer, CommitNotificationSource> sources = Map.of(0, new FanOutBuffer(16));
        Map<Integer, ReplaySource> replays = Map.of(0, new SnapshotReplaySource(() -> store));
        return "NETTY".equals(transport)
                ? new NettyFanOutServer(sources, replays, new int[]{0}, SINGLE_SHARD,
                        WatchCursor.INITIAL_TOPOLOGY_EPOCH, bind, tlsManager, FanOutConfig.defaults(), queueFrames,
                        FanOutServer.DEFAULT_MAX_SESSIONS, governor, metrics, Clock.system(), null, edgeAuth,
                        EdgeCertGate.OFF)
                : new FanOutServer(sources, replays, new int[]{0}, SINGLE_SHARD,
                        WatchCursor.INITIAL_TOPOLOGY_EPOCH, bind, tlsManager, FanOutConfig.defaults(), queueFrames,
                        FanOutServer.DEFAULT_MAX_SESSIONS, governor, metrics, Clock.system(), null, edgeAuth,
                        EdgeCertGate.OFF);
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

    /** {@code values} of 512 KiB (one shared array): two per 1 MiB snapshot chunk. */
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
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        KeyStore ts = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(dir.resolve("trust.p12"))) {
            ts.load(in, PASS);
        }
        tmf.init(ts);
        SSLContext ctx = SSLContext.getInstance("TLSv1.3");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    private static void keytool(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        cmd.addAll(List.of(args));
        int rc = new ProcessBuilder(cmd).redirectErrorStream(true).inheritIO().start().waitFor();
        assertTrue(rc == 0, "keytool failed: " + cmd);
    }
}
