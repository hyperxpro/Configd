package io.configd.conformance;

import io.configd.client.ConfigdClientConfig;
import io.configd.client.CredentialSource;
import io.configd.client.HostileServerLimits;
import io.configd.client.RetryPolicy;
import io.configd.client.edge.ConfigdEdgeClient;
import io.configd.client.edge.Watch;
import io.configd.client.edge.WatchEvent;
import io.configd.client.edge.WatchOptions;
import io.configd.client.edge.WatchTarget;
import io.configd.common.Clock;
import io.configd.common.auth.AuthenticatorChain;
import io.configd.common.config.ConfigSource;
import io.configd.distribution.CommitNotification;
import io.configd.distribution.FanOutBuffer;
import io.configd.distribution.SnapshotReplaySource;
import io.configd.distribution.fanout.FanOutConfig;
import io.configd.distribution.fanout.ShardResolver;
import io.configd.distribution.fanout.SlowConsumerGovernor;
import io.configd.distribution.fanout.SlowConsumerPolicyConfig;
import io.configd.distribution.fanout.WatchAuthorizer;
import io.configd.distribution.wire.ChainAttestation;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.ErrorCode;
import io.configd.distribution.wire.WatchCursor;
import io.configd.observability.MetricsRegistry;
import io.configd.server.fanout.EdgeAuthConfig;
import io.configd.server.fanout.EdgeCertGate;
import io.configd.server.fanout.FanOutServer;
import io.configd.server.fanout.RegistryFanOutSessionMetrics;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigMutation;
import io.configd.store.ConfigSigner;
import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import io.configd.store.VersionedValue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Round-5 verification FINDINGS against a live {@link FanOutServer} through a scripted relay (the RFC 02 W8-4
 * adversary: it forwards, drops and closes, holding no key). Each test FAILS on the reviewed tip
 * ({@code fix/fcv-state-machine} a21c26d) and is kept failing as an executable finding; the messages say what was
 * observed. Tagged {@code verify5-finding}.
 */
@Timeout(120)
@Tag("verify5-finding")
class RealServerFullChainVerifyFindingsTest {

    private static final long T0 = 1_700_000_000_000L;
    private static final String TOKEN = "s3cr3t-fcv-token";
    private static final ShardResolver SINGLE_SHARD = t -> new int[]{0};
    private static final WatchAuthorizer ROOT_GRANT = (principal, roles, target) -> true;

    private FanOutServer server;
    private ScriptedRelay relay;
    private FanOutBuffer buffer;
    private final AtomicReference<ConfigSnapshot> replayState = new AtomicReference<>(ConfigSnapshot.EMPTY);

    @AfterEach
    void stop() throws IOException {
        if (relay != null) {
            relay.close();
        }
        if (server != null) {
            server.close();
        }
    }

    /**
     * FINDING (liveness, W8-4d "Topology changes" / W3-5): a serving node at topology epoch 2 - a deployment whose
     * descriptor was minted after a reshard - refuses every WATCH_CREATE the reference client sends, because the client
     * always sends the static epoch 1 ({@code WatchCursor.fromNow()} / {@code new WatchCursor(List)}). A
     * full_chain_verify watch re-bootstraps into the same refusal until W8-4c ends it stale; it is never created.
     */
    @Test
    void aServerAtTopologyEpochTwoNeverCreatesAFullChainVerifyWatch() throws Exception {
        assertCreatedAtEpochTwo(WatchTarget.prefix("/app/").with(WatchTarget.Flag.FULL_CHAIN_VERIFY));
    }

    /** FINDING (liveness): the same for a trusted-edge watch - it is never created at a topology epoch other than 1. */
    @Test
    void aServerAtTopologyEpochTwoNeverCreatesATrustedEdgeWatch() throws Exception {
        assertCreatedAtEpochTwo(WatchTarget.prefix("/app/"));
    }

    private void assertCreatedAtEpochTwo(WatchTarget target) throws Exception {
        KeyPair clusterKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        ConfigSigner signer = new ConfigSigner(clusterKey);
        startServer(signer, 2L);
        publish(signer, 1, "/app/a", "1");
        relay = new ScriptedRelay(server.localPort());
        Throwable why = null;
        boolean created = false;
        try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(relay.port(), clusterKey,
                Duration.ofSeconds(4)))) {
            Watch watch = client.watch(target, WatchOptions.defaults());
            try {
                watch.awaitCreated(Duration.ofSeconds(10));
                created = true;
            } catch (RuntimeException | java.util.concurrent.TimeoutException e) {
                why = e;
            }
        }
        List<Long> sentEpochs = relay.clientFrames().stream()
                .filter(f -> f instanceof EdgeFrame.WatchCreate).map(f -> ((EdgeFrame.WatchCreate) f).cursor()
                        .topologyEpoch()).toList();
        long refusals = relay.serverFrames().stream().filter(r -> r.frame() instanceof EdgeFrame.WatchCanceled wc
                && wc.code() == ErrorCode.STALE_TOPOLOGY).count();
        assertTrue(created, "a " + (target.fullChainVerify() ? "full_chain_verify" : "trusted-edge")
                + " watch against a server at topology epoch 2 was never created (" + why + "): the client sent "
                + sentEpochs.size() + " WATCH_CREATEs at topology epochs " + Set.copyOf(sentEpochs) + " and the server "
                + "refused " + refusals + " of them STALE_TOPOLOGY");
    }

    /**
     * FINDING (W6-1 / W8-4 "no skip goes undetected", full_chain_verify): the shard has never been written, so the
     * serving node signs latestSeq 0 and the watch is current at 0. Commit 1 lands; the relay drops the NOTIFY that
     * carries it and closes the connection. The client reconnects with cursor component 0, which the server reads as
     * from-now (FanOutConnectionDriver.coreCursorFor), so commit 1 is never sent; commit 2 then arrives as a
     * verifying delta 1->2 that anchors the from-now component. The application gets "2" and never "1", and the watch
     * stays healthy.
     */
    @Test
    void aFullChainVerifyWatchSilentlyLosesTheFirstCommitOfAnEmptyShardAcrossAReconnect() throws Exception {
        assertNoLossAcrossReconnect(WatchTarget.prefix("/app/").with(WatchTarget.Flag.FULL_CHAIN_VERIFY),
                (conn, f) -> conn == 0 && f instanceof EdgeFrame.Notify);
    }

    /**
     * FINDING (W6-1, trusted-edge): the same loss without any malice - a connection reset that takes the in-flight
     * WATCH_EVENT of an empty shard's first commit with it - on the default trusted-edge watch.
     */
    @Test
    void aTrustedEdgeWatchSilentlyLosesTheFirstCommitOfAnEmptyShardAcrossAReconnect() throws Exception {
        assertNoLossAcrossReconnect(WatchTarget.prefix("/app/"),
                (conn, f) -> conn == 0 && f instanceof EdgeFrame.WatchEvent);
    }

    private void assertNoLossAcrossReconnect(WatchTarget target, BiPredicate<Integer, EdgeFrame> dropAndClose)
            throws Exception {
        KeyPair clusterKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        ConfigSigner signer = new ConfigSigner(clusterKey);
        startServer(signer, WatchCursor.INITIAL_TOPOLOGY_EPOCH); // empty: shard 0 has never been written
        relay = new ScriptedRelay(server.localPort());
        relay.dropAndClose = dropAndClose;
        try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(relay.port(), clusterKey,
                Duration.ofSeconds(30)))) {
            Watch watch = client.watch(target, WatchOptions.defaults());
            List<WatchEvent> events = subscribe(watch);
            watch.awaitCreated(Duration.ofSeconds(20));
            if (target.fullChainVerify()) {
                await("a signed progress statement at latestSeq 0 reached the client", () -> relay.serverFrames()
                        .stream().anyMatch(r -> r.conn() == 0 && isProgress(r.frame(), 0L)));
            }
            Thread.sleep(300);
            publish(signer, 1, "/app/a", "1");
            await("the relay dropped commit 1 and the client reconnected", () -> relay.connections() >= 2
                    && relay.clientFrames().stream().filter(f -> f instanceof EdgeFrame.WatchCreate).count() >= 2);
            await("the second connection is created", () -> relay.serverFrames().stream()
                    .anyMatch(r -> r.conn() == 1 && r.frame() instanceof EdgeFrame.WatchCreated));
            Thread.sleep(1_500); // let the server signal its position on the new connection
            publish(signer, 2, "/app/b", "2");
            await("commit 2 reached the application or the watch ended", () -> values(events).contains("2")
                    || watch.terminalFuture().isDone());
            EdgeFrame.WatchCreate second = (EdgeFrame.WatchCreate) relay.clientFrames().stream()
                    .filter(f -> f instanceof EdgeFrame.WatchCreate).skip(1).findFirst().orElseThrow();
            boolean healthy = !watch.terminalFuture().isDone();
            assertTrue(!healthy || values(events).contains("1"), (target.fullChainVerify() ? "full_chain_verify"
                    : "trusted-edge") + ": commit 1 was never delivered and the watch is healthy; the application saw "
                    + values(events) + " (" + events + "). The reconnect's WATCH_CREATE carried cursor "
                    + second.cursor().components() + " with with_initial_snapshot=" + second.withInitialSnapshot()
                    + ", which the server serves from its frontier (component 0 = from-now)");
        }
    }

    private static boolean isProgress(EdgeFrame f, long latestSeq) {
        return f instanceof EdgeFrame.WatchSnapshotChunk c && c.index() == ChainAttestation.PROGRESS_CHUNK_INDEX
                && c.gid() == 0 && ChainAttestation.SignedProgress.decodeValue(c.bytes()).latestSeq() == latestSeq;
    }

    // ---------------------------------------------------------------------------------------------------

    record Recorded(int conn, EdgeFrame frame) {
    }

    /**
     * A relay that decodes and records every frame in both directions and, per connection, drops the first
     * server-to-client frame {@link #dropAndClose} selects and closes that connection's two sockets instead.
     */
    private static final class ScriptedRelay implements AutoCloseable {
        private final ServerSocket listener;
        private final List<Recorded> serverFrames = new CopyOnWriteArrayList<>();
        private final List<EdgeFrame> clientFrames = new CopyOnWriteArrayList<>();
        private final List<Socket> sockets = new CopyOnWriteArrayList<>();
        private final AtomicInteger connections = new AtomicInteger();
        volatile BiPredicate<Integer, EdgeFrame> dropAndClose = (c, f) -> false;

        ScriptedRelay(int upstreamPort) throws IOException {
            listener = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
            Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        Socket client = listener.accept();
                        Socket upstream = new Socket(InetAddress.getLoopbackAddress(), upstreamPort);
                        int conn = connections.getAndIncrement();
                        sockets.add(client);
                        sockets.add(upstream);
                        Thread.ofVirtual().start(() -> pump(client, upstream, -1, client, upstream));
                        Thread.ofVirtual().start(() -> pump(upstream, client, conn, client, upstream));
                    }
                } catch (IOException closed) {
                    // listener closed
                }
            });
        }

        int port() {
            return listener.getLocalPort();
        }

        int connections() {
            return connections.get();
        }

        List<Recorded> serverFrames() {
            return List.copyOf(serverFrames);
        }

        List<EdgeFrame> clientFrames() {
            return List.copyOf(clientFrames);
        }

        /** {@code conn} is the connection index for server-to-client bytes, -1 for client-to-server. */
        private void pump(Socket from, Socket to, int conn, Socket clientSide, Socket upstreamSide) {
            try (DataInputStream din = new DataInputStream(from.getInputStream())) {
                OutputStream out = to.getOutputStream();
                while (true) {
                    int len = din.readInt();
                    byte[] frame = new byte[len];
                    ByteBuffer.wrap(frame).putInt(len);
                    din.readFully(frame, 4, len - 4);
                    EdgeFrame decoded = null;
                    try {
                        decoded = EdgeFrameCodec.decode(frame);
                    } catch (RuntimeException undecodable) {
                        // e.g. an AUTH frame: forwarded unrecorded
                    }
                    if (conn >= 0 && decoded != null) {
                        if (dropAndClose.test(conn, decoded)) {
                            clientSide.close();
                            upstreamSide.close();
                            return;
                        }
                        serverFrames.add(new Recorded(conn, decoded));
                    } else if (decoded != null) {
                        clientFrames.add(decoded);
                    }
                    out.write(frame);
                    out.flush();
                }
            } catch (IOException | RuntimeException eof) {
                try {
                    to.close();
                } catch (IOException ignored) {
                    // closing
                }
            }
        }

        @Override
        public void close() throws IOException {
            listener.close();
            for (Socket s : sockets) {
                s.close();
            }
        }
    }

    private void startServer(ConfigSigner signer, long topologyEpoch) throws Exception {
        MetricsRegistry registry = new MetricsRegistry();
        RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(registry);
        this.buffer = new FanOutBuffer(10_000);
        SlowConsumerGovernor governor = new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), metrics);
        server = new FanOutServer(
                Map.of(0, buffer),
                Map.of(0, new SnapshotReplaySource(replayState::get)),
                new int[]{0}, SINGLE_SHARD, topologyEpoch,
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0),
                null /* plaintext */, FanOutConfig.defaults(),
                FanOutServer.DEFAULT_TRANSPORT_QUEUE_FRAMES, FanOutServer.DEFAULT_MAX_SESSIONS,
                governor, metrics, Clock.system(), ROOT_GRANT,
                new EdgeAuthConfig(bearerChain(), 16_384, 8_192, Duration.ofHours(1).toMillis()),
                EdgeCertGate.OFF).withChainSigner(signer);
        server.start();
    }

    /** A leader-signed commit at {@code seq} (signing epoch = seq), as the state machine would emit it. */
    private void publish(ConfigSigner signer, long seq, String key, String value) throws Exception {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        List<ConfigMutation> muts = List.of(new ConfigMutation.Put(key, bytes));
        byte[] nonce = ByteBuffer.allocate(8).putLong(seq * 7919L).array();
        ConfigDelta unsigned = new ConfigDelta(seq - 1, seq, muts, null, seq, nonce);
        ConfigDelta delta = new ConfigDelta(seq - 1, seq, muts, signer.sign(unsigned.signingPayload()), seq, nonce);
        HamtMap<String, VersionedValue> data = replayState.get().data().put(key, new VersionedValue(bytes, seq, T0));
        replayState.set(new ConfigSnapshot(data, seq, T0));
        buffer.publish(new CommitNotification(seq, T0 + seq, delta));
    }

    private static ConfigdClientConfig config(int port, KeyPair clusterKey, Duration maxStaleness) {
        HostileServerLimits d = HostileServerLimits.defaults();
        return ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", port)
                .allowPlaintext(true)
                .verifyWith(clusterKey.getPublic())
                .credentialSource(CredentialSource.staticBearer(TOKEN))
                .retryPolicy(new RetryPolicy(Duration.ofMillis(10), Duration.ofMillis(100), 50))
                .fullChainMaxStaleness(maxStaleness)
                .limits(new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                        30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks()))
                .build();
    }

    private static AuthenticatorChain bearerChain() {
        return AuthenticatorChain.build(List.of("bearer"), mapConfig(Map.of(
                "configd.auth.bearer.token", TOKEN,
                "configd.auth.bearer.principal", "edge-fcv-svc")));
    }

    private static ConfigSource mapConfig(Map<String, String> m) {
        return new ConfigSource() {
            @Override
            public Optional<String> getString(String key) {
                return Optional.ofNullable(m.get(key));
            }

            @Override
            public Set<String> keysWithPrefix(String prefix) {
                return m.keySet().stream().filter(k -> k.startsWith(prefix)).collect(Collectors.toSet());
            }
        };
    }

    private static List<WatchEvent> subscribe(Watch watch) {
        List<WatchEvent> events = new CopyOnWriteArrayList<>();
        watch.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(WatchEvent item) {
                events.add(item);
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onComplete() {
            }
        });
        return events;
    }

    private static List<String> values(List<WatchEvent> events) {
        return events.stream().flatMap(e -> e.changes().stream())
                .map(c -> new String(c.value(), StandardCharsets.UTF_8)).toList();
    }

    private static void await(String description, BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        fail("timed out awaiting: " + description);
    }
}
