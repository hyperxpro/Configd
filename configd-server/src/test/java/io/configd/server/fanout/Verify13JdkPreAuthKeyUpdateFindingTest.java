package io.configd.server.fanout;

import io.configd.common.Clock;
import io.configd.common.auth.AuthResult;
import io.configd.common.auth.Authenticator;
import io.configd.common.auth.AuthenticatorChain;
import io.configd.common.auth.Credential;
import io.configd.common.auth.DenyReason;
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
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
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
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-13 finding V13-3 (pre-existing, outside #113's diff; found while comparing V13-1 with the JDK transport): on
 * the JDK edge transport an unauthenticated TLS client holds its connection, its reader thread and a
 * {@code maxSessions} slot indefinitely, past the pre-auth first-frame deadline, by sending TLS 1.3
 * {@code KeyUpdate(update_requested)} messages and reading nothing.
 *
 * <p>The JDK reader enforces the pre-auth deadline with the socket read timeout: {@code readFrame} re-arms
 * {@code setSoTimeout} to the remaining budget before each read it makes, which is what makes the deadline absolute
 * against a client dribbling bytes. But a TLS 1.3 post-handshake message is not application data:
 * {@code SSLSocket.read} consumes a {@code KeyUpdate} record (and answers it, RFC 8446 4.6.3) inside the same call and
 * goes on reading, each underlying read with the full timeout that was set before the call. A client that sends one
 * {@code KeyUpdate} every second therefore never lets {@code readFrame} regain control: the deadline is never
 * re-checked, the read never times out, and nothing else watches a pre-auth connection. The client need not read
 * anything. The Netty transport's deadline is an event-loop timer and is not affected.
 *
 * <p>RFC 06 F10-1d / RFC 03 AU4-5: a connection that has not sent its first routed frame within
 * {@code configd.edge.firstFrameDeadlineMs} is reaped, which "closes the post-mTLS slow-loris that would otherwise
 * park a session slot / FD / cumulator indefinitely". Deadline here 3 s; the test allows deadline + 2 s + 4 s, while
 * the client keeps dribbling for 14 s. Control: the same client sends no KeyUpdate and idles; it is reaped at the
 * deadline.
 */
@Tag("verify13-finding")
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class Verify13JdkPreAuthKeyUpdateFindingTest {

    private static final char[] PASS = "changeit".toCharArray();
    private static final ShardResolver SINGLE_SHARD = t -> new int[]{0};
    private static final int DEADLINE_MS = 3_000;

    private static Path dir;
    private static String priorDeadline;

    private FanOutServer server;
    private final List<Socket> clients = new ArrayList<>();

    @BeforeAll
    static void fixture() throws Exception {
        priorDeadline = System.setProperty(FanOutServer.FIRST_FRAME_DEADLINE_PROP, Integer.toString(DEADLINE_MS));
        dir = Files.createTempDirectory("configd-v13-jdk-preauth-");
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
        if (priorDeadline == null) {
            System.clearProperty(FanOutServer.FIRST_FRAME_DEADLINE_PROP);
        } else {
            System.setProperty(FanOutServer.FIRST_FRAME_DEADLINE_PROP, priorDeadline);
        }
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

    /** @param dribble whether the client sends one KeyUpdate request a second (finding) or nothing (control) */
    @ParameterizedTest(name = "dribble={0}")
    @ValueSource(booleans = {false, true})
    void anUnauthenticatedConnectionIsReapedAtThePreAuthDeadline(boolean dribble) throws Exception {
        server = startTokenTlsServer();
        Set<?> live = liveSockets(server);

        Socket plain = new Socket();
        plain.connect(new InetSocketAddress("127.0.0.1", server.localPort()), 2_000);
        clients.add(plain);
        SSLSocket ssl = (SSLSocket) clientContext().getSocketFactory()
                .createSocket(plain, "localhost", server.localPort(), true);
        clients.add(ssl);
        ssl.setSoTimeout(10_000);
        ssl.startHandshake();
        long handshakeAt = System.nanoTime();

        long boundMs = DEADLINE_MS + FanOutServer.BYE_WRITE_TIMEOUT_MS + 4_000L;
        long observeUntil = handshakeAt + TimeUnit.MILLISECONDS.toNanos(boundMs + 5_000L);
        int keyUpdates = 0;
        long nextKeyUpdate = handshakeAt;
        while (!live.isEmpty() && System.nanoTime() < observeUntil) {
            if (dribble && System.nanoTime() >= nextKeyUpdate) {
                try {
                    ssl.startHandshake(); // KeyUpdate(update_requested); nothing is ever read
                    keyUpdates++;
                } catch (IOException e) {
                    // the server closed us: a release, seen below
                }
                nextKeyUpdate += TimeUnit.SECONDS.toNanos(1);
            }
            Thread.sleep(20);
        }
        long releasedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - handshakeAt);
        String detail = "JDK: an unauthenticated client sent " + keyUpdates + " KeyUpdate requests (one a second) "
                + "and no frame; " + (live.isEmpty()
                ? "its connection was released " + releasedMs + " ms after the handshake"
                : "its connection was still open " + releasedMs + " ms after the handshake")
                + " (first-frame deadline " + DEADLINE_MS + " ms)";
        System.out.println("V13-3 " + detail);
        assertTrue(live.isEmpty() && releasedMs <= boundMs,
                "an unauthenticated connection is reaped at the pre-auth deadline (RFC 06 F10-1d): " + detail);
    }

    private static Set<?> liveSockets(FanOutServer s) throws Exception {
        java.lang.reflect.Field f = FanOutServer.class.getDeclaredField("liveSockets");
        f.setAccessible(true);
        return (Set<?>) f.get(s);
    }

    private FanOutServer startTokenTlsServer() throws Exception {
        Authenticator a = new Authenticator() {
            @Override public String type() {
                return "v13-bearer";
            }
            @Override public boolean canAttempt(Credential c) {
                return c instanceof Credential.BearerToken;
            }
            @Override public AuthResult authenticate(Credential c) {
                return new AuthResult.Denied(DenyReason.INVALID_CREDENTIAL, "unknown token");
            }
        };
        EdgeAuthConfig edgeAuth = new EdgeAuthConfig(new AuthenticatorChain(List.of(a)), 16_384, 8_192, 600_000L);
        TlsManager tlsManager = new TlsManager(new TlsConfig(dir.resolve("server.pem"), dir.resolve("server.p12"),
                dir.resolve("trust.p12"), true, List.of("TLS_AES_256_GCM_SHA384"), List.of("TLSv1.3"), PASS));
        RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(new MetricsRegistry());
        SlowConsumerGovernor governor = new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), metrics);
        ConfigSnapshot store = new ConfigSnapshot(HamtMap.empty(), 1L, 1_700_000_000_000L);
        InetSocketAddress bind = new InetSocketAddress("127.0.0.1", 0);
        Map<Integer, CommitNotificationSource> sources = Map.of(0, new FanOutBuffer(16));
        Map<Integer, ReplaySource> replays = Map.of(0, new SnapshotReplaySource(() -> store));
        FanOutServer s = new FanOutServer(sources, replays, new int[]{0}, SINGLE_SHARD,
                WatchCursor.INITIAL_TOPOLOGY_EPOCH, bind, tlsManager, FanOutConfig.defaults(),
                FanOutServer.DEFAULT_TRANSPORT_QUEUE_FRAMES, 1,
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
