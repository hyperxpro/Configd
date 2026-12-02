package io.configd.server.fanout;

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
import io.configd.distribution.fanout.ShardResolver;
import io.configd.distribution.fanout.SlowConsumerGovernor;
import io.configd.distribution.fanout.SlowConsumerPolicyConfig;
import io.configd.distribution.wire.WatchCursor;
import io.configd.observability.MetricsRegistry;
import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import io.configd.transport.TlsConfig;
import io.configd.transport.TlsManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-14 finding V14-1: the JDK edge transport's TLS handshake bound is a per-read timeout, so an unauthenticated
 * client that sends its ClientHello one byte at a time, each within {@link FanOutServer#HANDSHAKE_TIMEOUT_MS}, holds
 * the connection, its virtual thread and one of the {@code maxSessions} admission slots for as long as it likes.
 *
 * <p>{@code handleConnection} sets {@code setSoTimeout(HANDSHAKE_TIMEOUT_MS)} and calls {@code startHandshake()}. The
 * timeout bounds each underlying socket read, not the handshake: every byte that arrives starts the next read with a
 * fresh 2 s. The pre-auth first-frame deadline (RFC 06 F10-1d, §03 AU4-5) is armed only after the handshake, in
 * {@code readerLoop}, so it does not cover this window either. The admission bound counts the socket from the accept
 * ("half-open handshakes count"), so {@code maxSessions} such clients refuse every other client, silently, before its
 * handshake (RFC 06 F10-2). A ClientHello is a few hundred bytes and the record it rides in can declare 16 KiB, so at
 * one byte per 1.2 s one client holds its slot for minutes to hours, and reconnects at no cost.
 *
 * <p>The Netty edge's {@code SslHandler} has an absolute handshake timeout (10 s default), which the same client does
 * not outlast (see {@code Verify14HandshakeBoundPropertyTest}).
 *
 * <p>Server: JDK {@link FanOutServer}, TLS, token auth, {@code maxSessions = 2}. Two clients dribble a real
 * ClientHello at one byte per 1.2 s. Expected: each is released within {@code HANDSHAKE_TIMEOUT_MS} + 4 s of its first
 * byte, and an honest client connecting 8 s in completes its handshake. Control ({@code dribble = false}): the same
 * clients send the first 5 bytes then stall; both are released within the bound and the honest client gets in.
 */
@Tag("verify14-finding")
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class Verify14HandshakeDribbleFindingTest {

    private static final char[] PASS = "changeit".toCharArray();
    private static final ShardResolver SINGLE_SHARD = t -> new int[]{0};
    private static final long DRIBBLE_MS = 1_200L;
    private static final long OBSERVE_MS = 16_000L;

    private static Path dir;

    private FanOutServer server;
    private MetricsRegistry registry;
    private final List<Socket> clients = new CopyOnWriteArrayList<>();
    private final List<Thread> threads = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void fixture() throws Exception {
        dir = Files.createTempDirectory("configd-v14-dribble-");
        keytool("-genkeypair", "-alias", "server", "-keyalg", "EC", "-groupname", "secp256r1",
                "-sigalg", "SHA256withECDSA", "-dname", "CN=localhost,O=configd-test",
                "-ext", "san=dns:localhost,ip:127.0.0.1", "-validity", "2", "-storetype", "PKCS12",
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
        // Bounded (JUnit's @Timeout does not cover lifecycle methods): closes on a daemon thread, waited 10 s.
        List<Socket> toClose = new ArrayList<>(clients);
        List<Thread> toStop = new ArrayList<>(threads);
        FanOutServer s = server;
        Thread closer = Thread.ofPlatform().daemon().start(() -> {
            toStop.forEach(Thread::interrupt);
            for (Socket c : toClose) {
                try {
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

    /** @param dribble whether the clients keep sending a ClientHello byte every 1.2 s, or stall after 5 bytes */
    @ParameterizedTest(name = "dribble={0}")
    @ValueSource(booleans = {false, true})
    void aClientCannotStretchTheHandshakePastItsBound(boolean dribble) throws Exception {
        server = startTokenTlsServer(2);
        byte[] hello = clientHello(server.localPort());

        long start = System.nanoTime();
        Dribbler a = dribble(server.localPort(), hello, dribble);
        Dribbler b = dribble(server.localPort(), hello, dribble);

        Thread.sleep(8_000L);
        String honest = honestHandshake(server.localPort());

        long until = start + TimeUnit.MILLISECONDS.toNanos(OBSERVE_MS);
        while ((a.releasedAtNanos.get() == 0 || b.releasedAtNanos.get() == 0) && System.nanoTime() < until) {
            Thread.sleep(50);
        }
        long boundMs = FanOutServer.HANDSHAKE_TIMEOUT_MS + 4_000L;
        String detail = "JDK edge, dribble=" + dribble + " (one ClientHello byte per " + DRIBBLE_MS + " ms of "
                + hello.length + "): client A " + a.describe() + "; client B " + b.describe()
                + "; an honest client 8 s in: " + honest + "; sessions refused: "
                + registry.counter("edge.fanout.sessions_refused").get()
                + " (handshake bound " + FanOutServer.HANDSHAKE_TIMEOUT_MS + " ms, maxSessions 2)";
        System.out.println("V14-1 " + detail);
        assertTrue(a.heldMs() <= boundMs && b.heldMs() <= boundMs,
                "a client is released within the handshake bound + 4 s however it paces its bytes: " + detail);
        assertTrue(honest.startsWith("handshake completed"),
                "two clients still in their handshake do not lock out an honest client: " + detail);
    }

    // ----------------------------------------------------------------------------------------------------------

    /** One raw TCP client writing {@code hello} a byte at a time; records when the server ends the connection. */
    private final class Dribbler {
        final long connectedAtNanos = System.nanoTime();
        final AtomicLong releasedAtNanos = new AtomicLong();
        final AtomicLong bytesSent = new AtomicLong();

        long heldMs() {
            long r = releasedAtNanos.get();
            return TimeUnit.NANOSECONDS.toMillis((r == 0 ? System.nanoTime() : r) - connectedAtNanos);
        }

        String describe() {
            return (releasedAtNanos.get() == 0 ? "still held after " : "released after ") + heldMs() + " ms, "
                    + bytesSent.get() + " bytes sent";
        }
    }

    private Dribbler dribble(int port, byte[] hello, boolean keepDribbling) throws IOException {
        Socket s = new Socket();
        s.connect(new InetSocketAddress("127.0.0.1", port), 2_000);
        clients.add(s);
        Dribbler d = new Dribbler();
        InputStream in = s.getInputStream();
        OutputStream out = s.getOutputStream();
        threads.add(Thread.ofPlatform().daemon().name("v14-dribble-reader").start(() -> {
            try {
                while (in.read() >= 0) {
                    // a server answer before the ClientHello is whole is not expected; keep reading to the end
                }
            } catch (IOException endedByServer) {
                // reset
            }
            releasedAtNanos(d);
        }));
        threads.add(Thread.ofPlatform().daemon().name("v14-dribble-writer").start(() -> {
            int limit = keepDribbling ? hello.length - 1 : 5; // never completes the ClientHello
            try {
                for (int i = 0; i < limit && d.releasedAtNanos.get() == 0; i++) {
                    out.write(hello[i]);
                    out.flush();
                    d.bytesSent.incrementAndGet();
                    if (keepDribbling) {
                        Thread.sleep(DRIBBLE_MS);
                    }
                }
            } catch (IOException | InterruptedException stopped) {
                // the server closed it, or the test is over
            }
        }));
        return d;
    }

    private static void releasedAtNanos(Dribbler d) {
        d.releasedAtNanos.compareAndSet(0, System.nanoTime());
    }

    /** A real client's handshake: "handshake completed" or what stopped it. */
    private String honestHandshake(int port) {
        try {
            Socket plain = new Socket();
            plain.connect(new InetSocketAddress("127.0.0.1", port), 2_000);
            clients.add(plain);
            SSLSocket ssl = (SSLSocket) clientContext().getSocketFactory()
                    .createSocket(plain, "localhost", port, true);
            clients.add(ssl);
            ssl.setSoTimeout(5_000);
            ssl.startHandshake();
            return "handshake completed";
        } catch (Exception e) {
            return "refused: " + e;
        }
    }

    /** The first flight of a real TLS 1.3 client: a ClientHello record. */
    private static byte[] clientHello(int port) throws Exception {
        SSLEngine engine = clientContext().createSSLEngine("localhost", port);
        engine.setUseClientMode(true);
        engine.beginHandshake();
        ByteBuffer net = ByteBuffer.allocate(engine.getSession().getPacketBufferSize());
        engine.wrap(ByteBuffer.allocate(0), net);
        net.flip();
        byte[] hello = Arrays.copyOf(net.array(), net.limit());
        assertTrue(hello.length > 100 && hello[0] == 0x16, "precondition: a ClientHello record (" + hello.length + ")");
        return hello;
    }

    private FanOutServer startTokenTlsServer(int maxSessions) throws Exception {
        Authenticator a = new Authenticator() {
            @Override public String type() {
                return "v14-bearer";
            }
            @Override public boolean canAttempt(Credential c) {
                return c instanceof Credential.BearerToken;
            }
            @Override public AuthResult authenticate(Credential c) {
                return "tok-honest".equals(((Credential.BearerToken) c).token())
                        ? new AuthResult.Authenticated(new Principal("honest", Set.of(), "test"))
                        : new AuthResult.Denied(DenyReason.INVALID_CREDENTIAL, "unknown token");
            }
        };
        EdgeAuthConfig edgeAuth = new EdgeAuthConfig(new AuthenticatorChain(List.of(a)), 16_384, 8_192, 600_000L);
        TlsManager tlsManager = new TlsManager(new TlsConfig(dir.resolve("server.pem"), dir.resolve("server.p12"),
                dir.resolve("trust.p12"), true, List.of("TLS_AES_256_GCM_SHA384"), List.of("TLSv1.3"), PASS));
        registry = new MetricsRegistry();
        RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(registry);
        SlowConsumerGovernor governor = new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), metrics);
        ConfigSnapshot store = new ConfigSnapshot(HamtMap.empty(), 1L, 1_700_000_000_000L);
        InetSocketAddress bind = new InetSocketAddress("127.0.0.1", 0);
        Map<Integer, CommitNotificationSource> sources = Map.of(0, new FanOutBuffer(16));
        Map<Integer, ReplaySource> replays = Map.of(0, new SnapshotReplaySource(() -> store));
        FanOutServer s = new FanOutServer(sources, replays, new int[]{0}, SINGLE_SHARD,
                WatchCursor.INITIAL_TOPOLOGY_EPOCH, bind, tlsManager, FanOutConfig.defaults(),
                FanOutServer.DEFAULT_TRANSPORT_QUEUE_FRAMES, maxSessions,
                governor, metrics, Clock.system(), null, edgeAuth, EdgeCertGate.OFF);
        s.start();
        return s;
    }

    private static SSLContext clientContext() throws Exception {
        KeyStore trust = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(dir.resolve("trust.p12"))) {
            trust.load(in, PASS);
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trust);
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
