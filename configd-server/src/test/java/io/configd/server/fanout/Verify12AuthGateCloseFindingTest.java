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
import io.configd.store.VersionedValue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Round-12 finding V12-2: on the Netty transport, a token-authenticated connection the auth gate closes (credential
 * expiry, a rejected or foreign-identity REFRESH_AUTH, a second AUTH) is not bounded by the bye deadline #111 added:
 * {@code EdgeAuthGateHandler.close} still writes the ERROR_CLOSE and closes only in that write's listener
 * ({@code ChannelFutureListener.CLOSE}), the V11-1 pattern {@code writeByeThenClose} replaced. Behind frames a client
 * does not read the farewell never completes, so the connection keeps its session slot, its queued frames (up to the
 * 64-frame queue of 1 MiB chunks) and its live session — which keeps serving an identity whose credential has
 * expired — until the stall rule quarantines it (default policy: three 10 s+ windows) or the peer goes away.
 *
 * <p>RFC 06 F10-3 (#111): "a reference server that has not written it within 2 s ... resets the connection, which
 * releases the frames queued for it and its session slot." The server admits one session; a token client subscribes
 * from cursor 0 to a 64 MiB store, reads nothing, and its 2 s token TTL ends. A second identity's client must be
 * admitted within the TTL plus the 2 s bound plus 6 s. The JDK transport is the control: its expiry teardown resets
 * the stuck writer within the bound.
 */
@Timeout(value = 180, unit = TimeUnit.SECONDS)
class Verify12AuthGateCloseFindingTest {

    private static final long T0 = 1_700_000_000_000L;
    private static final long TTL_MS = 2_000L;
    private static final ShardResolver SINGLE_SHARD = t -> new int[]{0};

    private FanOutEndpoint server;
    private final List<Socket> clients = new ArrayList<>();

    @AfterEach
    void stop() throws InterruptedException {
        for (Socket s : clients) {
            try {
                s.setSoLinger(true, 0);
                s.close();
            } catch (IOException ignored) {
            }
        }
        if (server != null) {
            // On a thread of its own and waited for a bounded time: close() is under test here, and one that hangs
            // must fail the run rather than hold it.
            Thread closer = Thread.ofPlatform().daemon().start(server::close);
            closer.join(10_000);
            assertTrue(!closer.isAlive(), "server.close() did not return within 10 s");
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"JDK", "NETTY"})
    void anExpiredTokenConnectionThatReadsNothingReleasesItsSession(String transport) throws Exception {
        int port = startTokenServer("NETTY".equals(transport));

        Socket stalled = new Socket();
        stalled.setReceiveBufferSize(16 * 1024);
        stalled.connect(new InetSocketAddress("127.0.0.1", port), 2_000);
        clients.add(stalled);
        stalled.getOutputStream().write(auth("tok-stalled"));
        stalled.getOutputStream().write(EdgeFrameCodec.encode(
                new EdgeFrame.Subscribe(true, List.of(), 0L, -1L, "edge-stalled")));
        stalled.getOutputStream().flush();
        long authAt = System.nanoTime();
        // ... and never reads.

        long observeMs = Long.getLong("v12.observeMs", TTL_MS + 2_000L + 6_000L);
        long deadline = authAt + TimeUnit.MILLISECONDS.toNanos(observeMs);
        String lastRefusal = "none";
        Thread.sleep(TTL_MS);
        while (System.nanoTime() < deadline) {
            try (Socket honest = new Socket()) {
                honest.connect(new InetSocketAddress("127.0.0.1", port), 2_000);
                honest.setSoTimeout(3_000);
                honest.getOutputStream().write(auth("tok-honest"));
                honest.getOutputStream().write(EdgeFrameCodec.encode(
                        new EdgeFrame.Subscribe(true, List.of(), 0L, -1L, "edge-honest")));
                honest.getOutputStream().flush();
                DataInputStream in = new DataInputStream(honest.getInputStream());
                while (true) {
                    EdgeFrame f = readFrame(in);
                    if (f instanceof EdgeFrame.SubscribeOk) {
                        long releasedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - authAt);
                        System.out.println("V12-2 " + transport + ": the honest client was admitted "
                                + releasedMs + " ms after the stalled client's AUTH (TTL " + TTL_MS + " ms)");
                        return;
                    }
                    if (f instanceof EdgeFrame.ErrorClose e) {
                        lastRefusal = "ERROR_CLOSE " + e.code() + " " + e.message();
                        break;
                    }
                }
            } catch (IOException e) {
                lastRefusal = e.toString();
            }
            Thread.sleep(250);
        }
        String accepted = server instanceof NettyFanOutServer n ? "; channels still accepted "
                + n.acceptedConnections() : "";
        fail(transport + ": " + observeMs + " ms after the AUTH of a token client that reads nothing (TTL " + TTL_MS
                + " ms, so the credential expired " + (observeMs - TTL_MS) + " ms earlier), its connection still "
                + "holds the only session slot: another identity is refused (" + lastRefusal + ")" + accepted);
    }

    /**
     * The other side of the bound: a token client that keeps reading gets its {@code CREDENTIAL_EXPIRED} after the
     * frames queued before it. Its 2 s TTL ends while it is reading a 64 MiB snapshot at 6 MB/s, with some 50 MiB still
     * queued, which takes it several times the no-progress bound to read.
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"JDK", "NETTY"})
    void anExpiredTokenConnectionThatKeepsReadingGetsItsFarewell(String transport) throws Exception {
        int port = startTokenServer("NETTY".equals(transport));
        Socket client = new Socket();
        client.connect(new InetSocketAddress("127.0.0.1", port), 2_000);
        clients.add(client);
        client.setSoTimeout(20_000);
        client.getOutputStream().write(auth("tok-honest"));
        client.getOutputStream().write(EdgeFrameCodec.encode(
                new EdgeFrame.Subscribe(true, List.of(), 0L, -1L, "edge-honest")));
        client.getOutputStream().flush();
        long authAt = System.nanoTime();
        DataInputStream in = new DataInputStream(new PacedInputStream(client.getInputStream(), 6L * 1024 * 1024));
        int chunks = 0;
        EdgeFrame last = null;
        String end = "farewell";
        while (true) {
            try {
                last = readFrame(in);
            } catch (IOException e) {
                end = e.toString();
                break;
            }
            if (last instanceof EdgeFrame.SnapshotChunk) {
                chunks++;
            }
            if (last instanceof EdgeFrame.ErrorClose) {
                break;
            }
        }
        long endedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - authAt);
        String detail = transport + ": a token client reading at 6 MB/s read " + chunks + " snapshot chunks and its "
                + "stream ended " + endedMs + " ms after its AUTH (TTL " + TTL_MS + " ms) by " + end + "; last frame "
                + (last == null ? "none" : last.getClass().getSimpleName());
        System.out.println("V12-2 " + detail);
        EdgeFrame.ErrorClose bye = assertInstanceOf(EdgeFrame.ErrorClose.class, last, detail);
        assertEquals(ErrorCode.CREDENTIAL_EXPIRED, bye.code(), detail);
        assertTrue(endedMs > TTL_MS + FanOutServer.BYE_WRITE_TIMEOUT_MS,
                "precondition: the farewell waited behind more than one bound of queued frames: " + detail);
    }

    private static byte[] auth(String token) {
        return EdgeFrameCodec.encode(new EdgeFrame.Auth(new Credential.BearerToken(token)),
                EdgeFrameCodec.EDGE_WIRE_VERSION_V4);
    }

    private int startTokenServer(boolean netty) throws IOException {
        Authenticator a = new Authenticator() {
            @Override public String type() {
                return "v12-bearer";
            }
            @Override public boolean canAttempt(Credential c) {
                return c instanceof Credential.BearerToken;
            }
            @Override public AuthResult authenticate(Credential c) {
                String tok = ((Credential.BearerToken) c).token();
                return switch (tok) {
                    case "tok-stalled" -> new AuthResult.Authenticated(new Principal("stalled", Set.of(), "test"));
                    case "tok-honest" -> new AuthResult.Authenticated(new Principal("honest", Set.of(), "test"));
                    default -> new AuthResult.Denied(DenyReason.INVALID_CREDENTIAL, "unknown token");
                };
            }
        };
        EdgeAuthConfig edgeAuth = new EdgeAuthConfig(new AuthenticatorChain(List.of(a)), 16_384, 8_192, TTL_MS);
        RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(new MetricsRegistry());
        SlowConsumerGovernor governor = new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), metrics);
        ConfigSnapshot store = largeStore(128);
        InetSocketAddress bind = new InetSocketAddress("127.0.0.1", 0);
        Map<Integer, CommitNotificationSource> sources = Map.of(0, new FanOutBuffer(16));
        Map<Integer, ReplaySource> replays = Map.of(0, new SnapshotReplaySource(() -> store));
        server = netty
                ? new NettyFanOutServer(sources, replays, new int[]{0}, SINGLE_SHARD,
                        WatchCursor.INITIAL_TOPOLOGY_EPOCH, bind, null, FanOutConfig.defaults(),
                        FanOutServer.DEFAULT_TRANSPORT_QUEUE_FRAMES, 1,
                        governor, metrics, Clock.system(), null, edgeAuth, EdgeCertGate.OFF)
                : new FanOutServer(sources, replays, new int[]{0}, SINGLE_SHARD,
                        WatchCursor.INITIAL_TOPOLOGY_EPOCH, bind, null, FanOutConfig.defaults(),
                        FanOutServer.DEFAULT_TRANSPORT_QUEUE_FRAMES, 1,
                        governor, metrics, Clock.system(), null, edgeAuth, EdgeCertGate.OFF);
        server.start();
        return server.localPort();
    }

    /** Reads one frame, or returns null on EOF; AUTH-phase (0x04) frames decode under their own version. */
    private static EdgeFrame readFrame(DataInputStream in) throws IOException {
        int length = in.readInt();
        byte[] header = {(byte) (length >>> 24), (byte) (length >>> 16), (byte) (length >>> 8), (byte) length};
        byte[] frame = new byte[EdgeFrameCodec.peekLength(header)];
        System.arraycopy(header, 0, frame, 0, 4);
        in.readFully(frame, 4, frame.length - 4);
        return EdgeFrameCodec.peekVersion(frame) == EdgeFrameCodec.EDGE_WIRE_VERSION_V4
                ? EdgeFrameCodec.decode(frame, EdgeFrameCodec.EDGE_WIRE_VERSION_V4)
                : EdgeFrameCodec.decode(frame);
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
}
