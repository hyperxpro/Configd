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
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.WatchCursor;
import io.configd.observability.MetricsRegistry;
import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import io.configd.transport.TlsConfig;
import io.configd.transport.TlsManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-14 check of RFC 06 F10-1d's documented residual: after authentication the JDK edge keeps the pre-SUBSCRIBE
 * deadline with the socket read timeout only, so an authenticated token client that sends a TLS 1.3 {@code KeyUpdate}
 * now and then and never subscribes outlives the deadline for as long as it keeps them coming, and is reaped once it
 * stops, within the budget left when the read began. The Netty edge keeps it with a timer and reaps the same client at
 * the deadline. The test measures both and asserts only the bounds the RFC promises: Netty at the deadline, JDK once
 * the client goes quiet.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class Verify14PostAuthKeyUpdateResidualPropertyTest {

    private static final char[] PASS = "changeit".toCharArray();
    private static final ShardResolver SINGLE_SHARD = t -> new int[]{0};
    private static final int DEADLINE_MS = 3_000;
    private static final long KEY_UPDATES_FOR_MS = 9_000L;

    private static Path dir;
    private static String priorDeadline;

    private FanOutEndpoint server;
    private final List<Socket> clients = new ArrayList<>();

    @BeforeAll
    static void fixture() throws Exception {
        priorDeadline = System.setProperty(FanOutServer.FIRST_FRAME_DEADLINE_PROP, Integer.toString(DEADLINE_MS));
        dir = Files.createTempDirectory("configd-v14-postauth-");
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
        FanOutEndpoint s = server;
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

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"JDK", "NETTY"})
    void anAuthenticatedClientThatNeverSubscribesIsReapedAsDocumented(String transport) throws Exception {
        server = startTokenTlsServer(transport);
        java.util.function.IntSupplier live = server instanceof NettyFanOutServer n ? n::acceptedConnections
                : liveSockets((FanOutServer) server)::size;

        Socket plain = new Socket();
        plain.connect(new InetSocketAddress("127.0.0.1", server.localPort()), 2_000);
        clients.add(plain);
        SSLSocket ssl = (SSLSocket) clientContext().getSocketFactory()
                .createSocket(plain, "localhost", server.localPort(), true);
        clients.add(ssl);
        ssl.setSoTimeout(10_000);
        ssl.startHandshake();
        ssl.getOutputStream().write(EdgeFrameCodec.encode(
                new EdgeFrame.Auth(new Credential.BearerToken("tok-honest")), EdgeFrameCodec.EDGE_WIRE_VERSION_V4));
        ssl.getOutputStream().flush();
        long authAt = System.nanoTime();

        long lastKeyUpdate = authAt;
        long nextKeyUpdate = authAt + TimeUnit.MILLISECONDS.toNanos(500);
        long stopAt = authAt + TimeUnit.MILLISECONDS.toNanos(KEY_UPDATES_FOR_MS);
        long observeUntil = stopAt + TimeUnit.MILLISECONDS.toNanos(DEADLINE_MS + 6_000L);
        while (live.getAsInt() > 0 && System.nanoTime() < observeUntil) {
            long now = System.nanoTime();
            if (now < stopAt && now >= nextKeyUpdate) {
                try {
                    ssl.startHandshake(); // KeyUpdate(update_requested); nothing is ever read
                    lastKeyUpdate = now;
                } catch (IOException closed) {
                    // released: seen by the loop
                }
                nextKeyUpdate += TimeUnit.SECONDS.toNanos(1);
            }
            Thread.sleep(20);
        }
        long releasedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - authAt);
        long lastKuMs = TimeUnit.NANOSECONDS.toMillis(lastKeyUpdate - authAt);
        String detail = transport + ": an authenticated client sent KeyUpdates for up to " + KEY_UPDATES_FOR_MS
                + " ms and never subscribed; " + (live.getAsInt() == 0 ? "released " : "still open ") + releasedMs
                + " ms after its AUTH (last KeyUpdate " + lastKuMs + " ms in; deadline " + DEADLINE_MS + " ms)";
        System.out.println("V14-postauth " + detail);
        assertEquals(0, live.getAsInt(), "reaped once it stops: " + detail);
        long boundMs = "NETTY".equals(transport) ? DEADLINE_MS + 4_000L : lastKuMs + DEADLINE_MS + 4_000L;
        assertTrue(releasedMs <= boundMs, "within " + boundMs + " ms: " + detail);
    }

    private static Set<?> liveSockets(FanOutServer s) throws Exception {
        java.lang.reflect.Field f = FanOutServer.class.getDeclaredField("liveSockets");
        f.setAccessible(true);
        return (Set<?>) f.get(s);
    }

    private FanOutEndpoint startTokenTlsServer(String transport) throws Exception {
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
        RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(new MetricsRegistry());
        SlowConsumerGovernor governor = new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), metrics);
        ConfigSnapshot store = new ConfigSnapshot(HamtMap.empty(), 1L, 1_700_000_000_000L);
        InetSocketAddress bind = new InetSocketAddress("127.0.0.1", 0);
        Map<Integer, CommitNotificationSource> sources = Map.of(0, new FanOutBuffer(16));
        Map<Integer, ReplaySource> replays = Map.of(0, new SnapshotReplaySource(() -> store));
        FanOutEndpoint s = "NETTY".equals(transport)
                ? new NettyFanOutServer(sources, replays, new int[]{0}, SINGLE_SHARD,
                        WatchCursor.INITIAL_TOPOLOGY_EPOCH, bind, tlsManager, FanOutConfig.defaults(),
                        FanOutServer.DEFAULT_TRANSPORT_QUEUE_FRAMES, 4, governor, metrics, Clock.system(), null,
                        edgeAuth, EdgeCertGate.OFF)
                : new FanOutServer(sources, replays, new int[]{0}, SINGLE_SHARD,
                        WatchCursor.INITIAL_TOPOLOGY_EPOCH, bind, tlsManager, FanOutConfig.defaults(),
                        FanOutServer.DEFAULT_TRANSPORT_QUEUE_FRAMES, 4, governor, metrics, Clock.system(), null,
                        edgeAuth, EdgeCertGate.OFF);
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
