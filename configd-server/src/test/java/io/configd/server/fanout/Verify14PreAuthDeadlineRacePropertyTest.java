package io.configd.server.fanout;

import io.configd.common.Clock;
import io.configd.common.auth.AuthResult;
import io.configd.common.auth.Authenticator;
import io.configd.common.auth.AuthenticatorChain;
import io.configd.common.auth.Credential;
import io.configd.common.auth.DenyReason;
import io.configd.common.auth.Principal;
import io.configd.distribution.wire.ErrorCode;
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
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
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
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-14 property of the JDK edge's pre-auth deadline timer ({@code armPreAuthDeadline}, the {@code preAuthSettled}
 * CAS, {@code cancelPreAuthDeadline}, {@code expireFirstFrameDeadline} and teardown's {@code firstFrameTimeout} flag):
 * a token client that sends {@code AUTH + SUBSCRIBE} at a random time within +-20 ms of the deadline either is admitted
 * and stays admitted (the timer never tears down a connection whose AUTH the reader took), or is reaped with a framed
 * {@code PROTOCOL_VIOLATION}, never with a bare close (V14-4). Never both, never a different code. The first-frame
 * timeout metric and the {@code PROTOCOL_VIOLATION} close count equal the reaps exactly (no double count, none
 * missing), and every admitted connection is still a connected subscriber. A slow authenticator ({@code authDelayMs})
 * makes the timer fire while the reader is inside {@code admitPreAuth}.
 */
@Timeout(value = 400, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class Verify14PreAuthDeadlineRacePropertyTest {

    private static final char[] PASS = "changeit".toCharArray();
    private static final ShardResolver SINGLE_SHARD = t -> new int[]{0};
    private static final int DEADLINE_MS = 300;

    private static Path dir;
    private static String priorDeadline;

    private FanOutServer server;
    private MetricsRegistry registry;
    private final List<Socket> clients = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void fixture() throws Exception {
        priorDeadline = System.setProperty(FanOutServer.FIRST_FRAME_DEADLINE_PROP, Integer.toString(DEADLINE_MS));
        dir = Files.createTempDirectory("configd-v14-preauth-race-");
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

    @ParameterizedTest(name = "tls={0} authDelayMs={1}")
    @CsvSource({"false,0", "false,40", "true,0", "true,40"})
    void anAuthAtTheDeadlineIsAdmittedOrReapedNeverBoth(boolean tls, int authDelayMs) throws Exception {
        int trials = Integer.getInteger("v14.trials", tls ? 40 : 60);
        long seed = Long.getLong("v14.seed", System.nanoTime());
        Random rnd = new Random(seed);
        server = startTokenServer(tls, authDelayMs);
        Set<?> live = liveSockets(server);

        int admitted = 0;
        int reaped = 0;
        int reapedBare = 0; // reaped with no farewell (V14-4): a violation, also counted as a reap
        List<String> violations = new ArrayList<>();
        int maxAdmittedOffset = Integer.MIN_VALUE;
        int minReapedOffset = Integer.MAX_VALUE;
        List<Socket> admittedSockets = new ArrayList<>();
        for (int i = 0; i < trials; i++) {
            int offsetMs = rnd.nextInt(41) - 20;
            Socket s = connect(tls);
            long ref = System.nanoTime();
            byte[] wire = authAndSubscribe("edge-v14-" + i);
            long sendAt = ref + TimeUnit.MILLISECONDS.toNanos(DEADLINE_MS + offsetMs);
            while (System.nanoTime() < sendAt - 2_000_000L) {
                Thread.sleep(1);
            }
            while (System.nanoTime() < sendAt) {
                LockSupport.parkNanos(50_000L);
            }
            try {
                s.getOutputStream().write(wire);
                s.getOutputStream().flush();
            } catch (IOException closedFirst) {
                // reaped before the write: the bye is still readable below
            }
            String outcome = classify(s);
            if (outcome.startsWith("admitted")) {
                admitted++;
                admittedSockets.add(s);
                maxAdmittedOffset = Math.max(maxAdmittedOffset, offsetMs);
            } else if (outcome.startsWith("reaped")) {
                reaped++;
                minReapedOffset = Math.min(minReapedOffset, offsetMs);
            } else if (outcome.startsWith("a bare close")) {
                reaped++;
                reapedBare++;
                minReapedOffset = Math.min(minReapedOffset, offsetMs);
                violations.add("trial " + i + " offset " + offsetMs + " ms: reaped with " + outcome);
            } else {
                violations.add("trial " + i + " offset " + offsetMs + " ms: " + outcome);
            }
        }
        // An admitted connection outlives the deadline it beat by far: nothing but session frames arrive on it.
        Thread.sleep(3L * DEADLINE_MS);
        for (Socket s : admittedSockets) {
            String after = drainQuietly(s);
            if (after != null) {
                violations.add("an admitted connection then got " + after);
            }
        }
        // The reaped ones are released; the admitted ones are all that remain.
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (live.size() > admitted && System.nanoTime() < until) {
            Thread.sleep(20);
        }
        MetricsRegistry.Counter pv = registry.counter("edge.fanout.sessions_closed.protocol_violation");
        until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (pv.get() < reaped && System.nanoTime() < until) {
            Thread.sleep(10);
        }
        Thread.sleep(200);
        RegistryFanOutSessionMetrics m = metricsOf(server);
        String detail = "tls=" + tls + " authDelayMs=" + authDelayMs + " seed=" + seed + ": " + trials
                + " trials, " + admitted + " admitted (latest offset " + maxAdmittedOffset + " ms), " + reaped
                + " reaped (" + reapedBare + " of them with no farewell; earliest offset " + minReapedOffset + " ms); first-frame timeouts "
                + registry.counter("edge.fanout.first_frame_timeouts").get() + ", PROTOCOL_VIOLATION closes "
                + pv.get() + ", other closes server_shutdown=" + registry.counter(
                "edge.fanout.sessions_closed.server_shutdown").get() + " auth_fail=" + registry.counter(
                "edge.fanout.sessions_closed.auth_fail").get() + ", connected subscribers "
                + m.connectedSubscribers() + ", live sockets " + live.size() + "; violations " + violations;
        System.out.println("V14-race " + detail);
        assertTrue(violations.isEmpty(), detail);
        assertEquals(0, reapedBare, "every reaped client gets its farewell: " + detail);
        // No late admission: an AUTH sent 15 ms or more past the deadline (as the client measures it) is reaped.
        assertTrue(maxAdmittedOffset <= 15, "an AUTH well past the deadline was admitted: " + detail);
        assertEquals(reaped, registry.counter("edge.fanout.first_frame_timeouts").get(), detail);
        assertEquals(reaped, pv.get(), detail);
        assertEquals(admitted, m.connectedSubscribers(), detail);
        assertEquals(admitted, live.size(), detail);
        assertEquals(0L, registry.counter("edge.fanout.sessions_closed.server_shutdown").get(), detail);
    }

    /** "admitted" on a SUBSCRIBE_OK, "reaped" on a PROTOCOL_VIOLATION ERROR_CLOSE then the end, else a violation. */
    private static String classify(Socket s) throws IOException {
        s.setSoTimeout(4_000);
        DataInputStream in = new DataInputStream(s.getInputStream());
        EdgeFrame first;
        try {
            first = readFrame(in);
        } catch (SocketTimeoutException e) {
            return "no frame within 4 s";
        } catch (IOException e) {
            return "no frame, the connection ended: " + e;
        }
        if (first == null) {
            return "a bare close (EOF before any frame)";
        }
        if (first instanceof EdgeFrame.SubscribeOk) {
            return "admitted";
        }
        if (first instanceof EdgeFrame.ErrorClose ec) {
            if (ec.code() != ErrorCode.PROTOCOL_VIOLATION) {
                return "ERROR_CLOSE " + ec.code() + " " + ec.message();
            }
            try {
                EdgeFrame next = readFrame(in);
                return next == null ? "reaped" : "reaped, then a frame " + next.type();
            } catch (IOException endedByReset) {
                return "reaped";
            }
        }
        return "first frame " + first.type();
    }

    /** Null if nothing but session frames (or nothing) arrived; otherwise what ended or closed it. */
    private static String drainQuietly(Socket s) throws IOException {
        s.setSoTimeout(50);
        DataInputStream in = new DataInputStream(s.getInputStream());
        try {
            while (true) {
                EdgeFrame f = readFrame(in);
                if (f == null) {
                    return "EOF";
                }
                if (f instanceof EdgeFrame.ErrorClose ec) {
                    return "ERROR_CLOSE " + ec.code() + " " + ec.message();
                }
            }
        } catch (SocketTimeoutException quiet) {
            return null;
        } catch (IOException e) {
            return "the end: " + e;
        }
    }

    private static EdgeFrame readFrame(DataInputStream in) throws IOException {
        int length;
        try {
            length = in.readInt();
        } catch (java.io.EOFException eof) {
            return null;
        }
        byte[] header4 = {(byte) (length >>> 24), (byte) (length >>> 16), (byte) (length >>> 8), (byte) length};
        int total = EdgeFrameCodec.peekLength(header4);
        byte[] frameBytes = new byte[total];
        System.arraycopy(header4, 0, frameBytes, 0, 4);
        in.readFully(frameBytes, 4, total - 4);
        return EdgeFrameCodec.decode(frameBytes);
    }

    private static byte[] authAndSubscribe(String edgeId) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(EdgeFrameCodec.encode(new EdgeFrame.Auth(new Credential.BearerToken("tok-honest")),
                EdgeFrameCodec.EDGE_WIRE_VERSION_V4));
        b.write(EdgeFrameCodec.encode(new EdgeFrame.Subscribe(true, List.of(), 0L, -1L, edgeId)));
        return b.toByteArray();
    }

    private Socket connect(boolean tls) throws Exception {
        Socket plain = new Socket();
        plain.connect(new InetSocketAddress("127.0.0.1", server.localPort()), 2_000);
        plain.setTcpNoDelay(true);
        clients.add(plain);
        if (!tls) {
            return plain;
        }
        SSLSocket ssl = (SSLSocket) clientContext().getSocketFactory()
                .createSocket(plain, "localhost", server.localPort(), true);
        clients.add(ssl);
        ssl.setSoTimeout(10_000);
        ssl.startHandshake();
        return ssl;
    }

    private static Set<?> liveSockets(FanOutServer s) throws Exception {
        java.lang.reflect.Field f = FanOutServer.class.getDeclaredField("liveSockets");
        f.setAccessible(true);
        return (Set<?>) f.get(s);
    }

    private static RegistryFanOutSessionMetrics metricsOf(FanOutServer s) throws Exception {
        java.lang.reflect.Field f = FanOutServer.class.getDeclaredField("metrics");
        f.setAccessible(true);
        return (RegistryFanOutSessionMetrics) f.get(s);
    }

    private FanOutServer startTokenServer(boolean tls, int authDelayMs) throws Exception {
        Authenticator a = new Authenticator() {
            @Override public String type() {
                return "v14-bearer";
            }
            @Override public boolean canAttempt(Credential c) {
                return c instanceof Credential.BearerToken;
            }
            @Override public AuthResult authenticate(Credential c) {
                if (authDelayMs > 0) {
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(authDelayMs));
                }
                return "tok-honest".equals(((Credential.BearerToken) c).token())
                        ? new AuthResult.Authenticated(new Principal("honest", Set.of(), "test"))
                        : new AuthResult.Denied(DenyReason.INVALID_CREDENTIAL, "unknown token");
            }
        };
        EdgeAuthConfig edgeAuth = new EdgeAuthConfig(new AuthenticatorChain(List.of(a)), 16_384, 8_192, 600_000L);
        TlsManager tlsManager = tls ? new TlsManager(new TlsConfig(dir.resolve("server.pem"),
                dir.resolve("server.p12"), dir.resolve("trust.p12"), true, List.of("TLS_AES_256_GCM_SHA384"),
                List.of("TLSv1.3"), PASS)) : null;
        registry = new MetricsRegistry();
        RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(registry);
        SlowConsumerGovernor governor = new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), metrics);
        ConfigSnapshot store = new ConfigSnapshot(HamtMap.empty(), 1L, 1_700_000_000_000L);
        InetSocketAddress bind = new InetSocketAddress("127.0.0.1", 0);
        Map<Integer, CommitNotificationSource> sources = Map.of(0, new FanOutBuffer(16));
        Map<Integer, ReplaySource> replays = Map.of(0, new SnapshotReplaySource(() -> store));
        FanOutServer s = new FanOutServer(sources, replays, new int[]{0}, SINGLE_SHARD,
                WatchCursor.INITIAL_TOPOLOGY_EPOCH, bind, tlsManager, FanOutConfig.defaults(),
                FanOutServer.DEFAULT_TRANSPORT_QUEUE_FRAMES, FanOutServer.DEFAULT_MAX_SESSIONS,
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
