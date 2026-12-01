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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-13 finding V13-1: on the Netty transport an <em>unauthenticated</em> TLS client can hold its connection, and
 * with it a {@code maxSessions} slot, for the whole farewell ceiling (20 s under the default policy) after the
 * pre-auth gate has rejected it, instead of the 2 s no-progress bound.
 *
 * <p>#113 routes the auth gate's pre-auth closes ({@code EdgeAuthGateHandler.close}) through
 * {@code BoundedFarewell.closeAfter(..., farewellCeilingMs)}. That rule keeps a connection open while the pipeline-head
 * {@code WriteProgressCounter} moves, and the counter counts every byte the socket takes, not only the frames queued
 * for the client before the farewell. Before authentication nothing should be queued ahead of the farewell, but a TLS
 * 1.3 client can make the server queue as much as it likes: every {@code KeyUpdate(update_requested)} it sends makes
 * the server's SSLEngine answer with a {@code KeyUpdate} record of its own (RFC 8446 4.6.3), which the SslHandler
 * queues whatever the channel's writability. The client sends a few hundred thousand of them and reads nothing, then
 * sends a SUBSCRIBE before AUTH; the gate closes with {@code PROTOCOL_VIOLATION} and the farewell queues behind the
 * KeyUpdate answers. The client now reads its socket a few KiB a second, never reaching the farewell, which keeps the
 * counter moving: the connection is reset only at the ceiling.
 *
 * <p>Expected: a pre-auth rejection is released within the no-progress bound ({@code BYE_WRITE_TIMEOUT_MS}, 2 s) plus
 * slack. Nothing is queued for an unauthenticated client but its farewell, so the ceiling, whose purpose is to let a
 * reading client drain a session's backlog, has nothing legitimate to wait for; the pre-auth window (RFC 03 AU4-5,
 * RFC 06 F10-1d) exists so that such a connection cannot "park a session slot". Before #113 the gate closed only in
 * the farewell's listener, so this was unbounded; #113 bounds it, but by the post-auth ceiling. (The JDK transport's
 * pre-auth path is not comparable here: its reader thread answers the KeyUpdates itself, see V13-3.)
 */
@Tag("verify13-finding")
@Timeout(value = 150, unit = TimeUnit.SECONDS)
class Verify13PreAuthFarewellHoldFindingTest {

    private static final char[] PASS = "changeit".toCharArray();
    private static final ShardResolver SINGLE_SHARD = t -> new int[]{0};

    private static Path dir;

    private FanOutEndpoint server;
    private final List<Socket> clients = new ArrayList<>();

    @BeforeAll
    static void fixture() throws Exception {
        dir = Files.createTempDirectory("configd-v13-preauth-");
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
        // Bounded: the closes run on a daemon thread and are waited for at most 10 s (JUnit's @Timeout does not
        // cover lifecycle methods).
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

    /**
     * @param trickleBytesPerSecond how fast the client reads its raw socket after the rejection: 0 = not at all
     *                              (control: reset one 2 s step after the farewell), 16384 = the finding
     */
    @ParameterizedTest(name = "trickle={0} B/s")
    @ValueSource(longs = {0L, 16 * 1024})
    void anUnauthenticatedClientIsReleasedWithinTheNoProgressBound(long trickleBytesPerSecond) throws Exception {
        int port = startTokenTlsServer();
        NettyFanOutServer netty = (NettyFanOutServer) server;

        Socket plain = new Socket();
        plain.setReceiveBufferSize(4 * 1024);
        plain.connect(new InetSocketAddress("127.0.0.1", port), 2_000);
        clients.add(plain);
        plain.setSoTimeout(30_000);
        SSLSocket ssl = (SSLSocket) clientContext().getSocketFactory()
                .createSocket(plain, "localhost", port, true);
        clients.add(ssl);
        ssl.setSoTimeout(30_000);
        ssl.startHandshake(); // certificate-less: the gate waits for an AUTH frame
        // Loopback autotunes the server's send buffer to megabytes (its 64 KiB MSS), so the socket would hand back
        // room in megabyte steps; a WAN path's buffer is tens of KiB. Pin it to that so a few KiB a second moves the
        // count, as it does there: the attack needs a backlog proportional to the buffer, not a different mechanism.
        int sndBuf = pinServerSendBuffers(16 * 1024);

        // Each startHandshake() on an established TLS 1.3 connection sends KeyUpdate(update_requested); the server
        // answers each with a KeyUpdate record. Nothing is read, so the answers pile up on the server.
        long pumpUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        int keyUpdates = 0;
        while (System.nanoTime() < pumpUntil && keyUpdates < 400_000) {
            ssl.startHandshake();
            keyUpdates++;
        }
        // Let the server work through the requests already sent, so the rejection below happens when it is sent (the
        // first-frame deadline, 10 s from the handshake, is still well ahead).
        Thread.sleep(2_500);
        // A business frame before AUTH: the gate closes PROTOCOL_VIOLATION behind the queued answers.
        ssl.getOutputStream().write(EdgeFrameCodec.encode(
                new EdgeFrame.Subscribe(true, List.of(), 0L, -1L, "edge-preauth")));
        ssl.getOutputStream().flush();
        long rejectedAt = System.nanoTime();

        // Read the raw socket a few KiB a second: enough to keep the server's socket taking bytes, never enough to
        // reach the farewell.
        PacedInputStream trickle = trickleBytesPerSecond > 0
                ? new PacedInputStream(plain.getInputStream(), trickleBytesPerSecond) : null;
        String[] end = {"open"};
        Thread reader = trickle == null ? null : Thread.ofPlatform().daemon().start(() -> {
            byte[] buf = new byte[1024];
            try {
                while (trickle.read(buf, 0, buf.length) >= 0) {
                    // discard
                }
                end[0] = "EOF";
            } catch (IOException e) {
                end[0] = e.toString();
            }
        });
        long deadline = rejectedAt + TimeUnit.SECONDS.toNanos(40);
        while (netty.acceptedConnections() > 0 && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        long releasedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - rejectedAt);
        if (reader != null) {
            reader.join(3_000);
        }
        String detail = "an unauthenticated client sent " + keyUpdates + " KeyUpdate requests, then a SUBSCRIBE "
                + "before AUTH, and read " + (trickle == null ? 0 : trickle.total()) + " bytes at "
                + trickleBytesPerSecond + " B/s; the server released its connection " + releasedMs
                + " ms after the rejection (client saw " + end[0] + "; server SO_SNDBUF " + sndBuf
                + "; no-progress bound " + FanOutServer.BYE_WRITE_TIMEOUT_MS + " ms, farewell ceiling "
                + FanOutServer.farewellCeilingMs(SlowConsumerPolicyConfig.defaults()) + " ms)";
        System.out.println("V13-1 " + detail);
        assertEquals(0, netty.acceptedConnections(), "never released: " + detail);
        assertTrue(releasedMs <= FanOutServer.BYE_WRITE_TIMEOUT_MS + 2_000L,
                "a pre-auth rejection is released within the no-progress bound, not held to the post-auth farewell "
                        + "ceiling: " + detail);
    }

    /** Sets SO_SNDBUF on every connection the Netty server has accepted; returns the value the kernel applied. */
    private int pinServerSendBuffers(int bytes) throws Exception {
        java.lang.reflect.Field f = NettyFanOutServer.class.getDeclaredField("accepted");
        f.setAccessible(true);
        io.configd.netty.TrackedChannels accepted = (io.configd.netty.TrackedChannels) f.get(server);
        int[] applied = {-1};
        accepted.forEach(ch -> {
            ch.config().setOption(io.netty.channel.ChannelOption.SO_SNDBUF, bytes);
            applied[0] = ch.config().getOption(io.netty.channel.ChannelOption.SO_SNDBUF);
        });
        return applied[0];
    }

    private int startTokenTlsServer() throws Exception {
        Authenticator a = new Authenticator() {
            @Override public String type() {
                return "v13-bearer";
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
        server = new NettyFanOutServer(sources, replays, new int[]{0}, SINGLE_SHARD,
                WatchCursor.INITIAL_TOPOLOGY_EPOCH, bind, tlsManager, FanOutConfig.defaults(),
                FanOutServer.DEFAULT_TRANSPORT_QUEUE_FRAMES, 1,
                governor, metrics, Clock.system(), null, edgeAuth, EdgeCertGate.OFF);
        server.start();
        return server.localPort();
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
