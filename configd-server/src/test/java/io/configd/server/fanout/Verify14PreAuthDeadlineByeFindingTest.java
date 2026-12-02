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
import io.configd.distribution.wire.ErrorCode;
import io.configd.distribution.wire.WatchCursor;
import io.configd.observability.MetricsRegistry;
import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression test for round-14 finding V14-4: on the JDK edge, a token client reaped at the pre-auth deadline gets its
 * {@code PROTOCOL_VIOLATION} farewell, whichever thread finds the deadline first.
 *
 * <p>Both the reader (its read timeout, re-armed to the remaining budget) and the pre-auth timer find the deadline, at
 * about the same instant. When the timer wins {@code alive}, its teardown writes the farewell and closes the socket on
 * a thread of its own, while the reader's teardown loses and returns; the reader then leaves {@code handleConnection},
 * whose caller closes the socket. The reader therefore waits, bounded by how long a teardown can take, for the
 * teardown that won to finish before it returns, so the socket is not closed under the farewell. The same holds for
 * any teardown that wins against the reader's own exit: a session's, a writer's, an expiry's.
 *
 * <p>RFC 06 F10-1d: the reap "is a {@code PROTOCOL_VIOLATION} close ... however the deadline was found"; RFC 03 AU4-5:
 * "On a pre-auth close (a reject, or the deadline) the {@code ERROR_CLOSE} is out, or the connection reset".
 *
 * <p>Plaintext token edge, deadline 200 ms, 150 clients in turn that connect, send nothing and read. Expected: each
 * reads an {@code ERROR_CLOSE(PROTOCOL_VIOLATION)}. Control ({@code trigger = badToken}): each sends an AUTH with an
 * unknown token at once, a reject torn down on the reader thread; each reads its {@code ERROR_CLOSE(AUTH_FAIL)}.
 */
@Timeout(value = 180, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class Verify14PreAuthDeadlineByeFindingTest {

    private static final ShardResolver SINGLE_SHARD = t -> new int[]{0};
    private static final int DEADLINE_MS = 200;
    private static final int CLIENTS = 150;

    private static String priorDeadline;

    private FanOutServer server;
    private final List<Socket> clients = new ArrayList<>();

    @BeforeAll
    static void fixture() {
        priorDeadline = System.setProperty(FanOutServer.FIRST_FRAME_DEADLINE_PROP, Integer.toString(DEADLINE_MS));
    }

    @AfterAll
    static void dropFixture() {
        if (priorDeadline == null) {
            System.clearProperty(FanOutServer.FIRST_FRAME_DEADLINE_PROP);
        } else {
            System.setProperty(FanOutServer.FIRST_FRAME_DEADLINE_PROP, priorDeadline);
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

    @ParameterizedTest(name = "trigger={0}")
    @ValueSource(strings = {"badToken", "deadline"})
    void aReapedClientThatIsReadingGetsItsFarewell(String trigger) throws Exception {
        MetricsRegistry registry = new MetricsRegistry();
        server = startTokenServer(registry);
        ErrorCode expected = "deadline".equals(trigger) ? ErrorCode.PROTOCOL_VIOLATION : ErrorCode.AUTH_FAIL;
        Map<String, Integer> outcomes = new TreeMap<>();
        for (int i = 0; i < CLIENTS; i++) {
            Socket s = new Socket();
            s.connect(new InetSocketAddress("127.0.0.1", server.localPort()), 2_000);
            clients.add(s);
            if ("badToken".equals(trigger)) {
                s.getOutputStream().write(EdgeFrameCodec.encode(
                        new EdgeFrame.Auth(new Credential.BearerToken("tok-unknown")),
                        EdgeFrameCodec.EDGE_WIRE_VERSION_V4));
                s.getOutputStream().flush();
            }
            outcomes.merge(read(s), 1, Integer::sum);
        }
        String want = "ERROR_CLOSE " + expected;
        String detail = "plaintext token edge, trigger=" + trigger + ", " + CLIENTS + " clients: " + outcomes
                + "; first-frame timeouts counted " + registry.counter("edge.fanout.first_frame_timeouts").get();
        System.out.println("V14-4 " + detail);
        assertTrue(outcomes.size() == 1 && outcomes.containsKey(want),
                "every reaped client that is reading gets its " + want + " farewell: " + detail);
    }

    private static String read(Socket s) throws IOException {
        s.setSoTimeout(5_000);
        DataInputStream in = new DataInputStream(s.getInputStream());
        try {
            int length = in.readInt();
            byte[] header4 = {(byte) (length >>> 24), (byte) (length >>> 16), (byte) (length >>> 8), (byte) length};
            int total = EdgeFrameCodec.peekLength(header4);
            byte[] frameBytes = new byte[total];
            System.arraycopy(header4, 0, frameBytes, 0, 4);
            in.readFully(frameBytes, 4, total - 4);
            EdgeFrame f = EdgeFrameCodec.decode(frameBytes);
            return f instanceof EdgeFrame.ErrorClose ec ? "ERROR_CLOSE " + ec.code() : "frame " + f.type();
        } catch (java.io.EOFException eof) {
            return "bare close (EOF, no frame)";
        } catch (SocketTimeoutException e) {
            return "nothing within 5 s";
        } catch (IOException e) {
            return "reset, no frame";
        }
    }

    private static FanOutServer startTokenServer(MetricsRegistry registry) throws Exception {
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
        RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(registry);
        SlowConsumerGovernor governor = new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), metrics);
        ConfigSnapshot store = new ConfigSnapshot(HamtMap.empty(), 1L, 1_700_000_000_000L);
        InetSocketAddress bind = new InetSocketAddress("127.0.0.1", 0);
        Map<Integer, CommitNotificationSource> sources = Map.of(0, new FanOutBuffer(16));
        Map<Integer, ReplaySource> replays = Map.of(0, new SnapshotReplaySource(() -> store));
        FanOutServer s = new FanOutServer(sources, replays, new int[]{0}, SINGLE_SHARD,
                WatchCursor.INITIAL_TOPOLOGY_EPOCH, bind, null, FanOutConfig.defaults(),
                FanOutServer.DEFAULT_TRANSPORT_QUEUE_FRAMES, FanOutServer.DEFAULT_MAX_SESSIONS,
                governor, metrics, Clock.system(), null, edgeAuth, EdgeCertGate.OFF);
        s.start();
        return s;
    }
}
