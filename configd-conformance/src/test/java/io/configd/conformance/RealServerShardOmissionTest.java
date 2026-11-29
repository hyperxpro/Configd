package io.configd.conformance;

import io.configd.client.ConfigdClientConfig;
import io.configd.client.ConfigdException;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RFC 02 W8-4d against the real {@link FanOutServer}: a keyless relay removes one shard from the unsigned
 * {@code WATCH_CREATED} shard vector and drops every frame of that shard (the red-team round-4 attack). Before the
 * signed coverage statement the client took its covered set from that vector, so the remaining shard kept verifying
 * and kept getting fresh signed progress, W8-4c never fired, and a key in the omitted shard was withheld forever
 * while the watch reported healthy. The covered set now comes only from the serving node's signed statement, so the
 * watch must deliver the omitted shard's write or end visibly.
 *
 * <p>Real {@link FanOutServer} with two shards (the server covers every shard for a full_chain_verify watch, as
 * {@code ShardMapResolver} does); the client watches a KEY in shard 0 with {@code fullChainMaxStaleness = 2 s}.
 */
@Timeout(90)
@Tag("clause:W8-4d")
class RealServerShardOmissionTest {

    private static final long T0 = 1_700_000_000_000L;
    private static final String TOKEN = "s3cr3t-fcv-token";
    private static final String WATCHED = "/a/watched";
    private static final ShardResolver BOTH_SHARDS = t -> new int[]{0, 1};
    private static final WatchAuthorizer ROOT_GRANT = (principal, roles, target) -> true;

    private FanOutServer server;
    private Relay relay;
    private final FanOutBuffer[] buffers = {new FanOutBuffer(10_000), new FanOutBuffer(10_000)};
    @SuppressWarnings("unchecked")
    private final AtomicReference<ConfigSnapshot>[] states = new AtomicReference[]{
            new AtomicReference<>(ConfigSnapshot.EMPTY), new AtomicReference<>(ConfigSnapshot.EMPTY)};
    private final long[] seqs = {0, 0};

    @AfterEach
    void stop() throws IOException {
        if (relay != null) {
            relay.close();
        }
        if (server != null) {
            server.close();
        }
    }

    /** Control arm: the honest pass-through relay delivers the shard-0 write (the harness can observe success). */
    @Test
    void controlAnHonestRelayDeliversTheWatchedKey() throws Exception {
        assertTrue(run(false), "control: the write to the watched key reaches the application");
    }

    /**
     * Treatment: the relay omits shard 0. Required: the shard-0 write is delivered, or the watch ends with a terminal
     * error within maxStaleness. Before W8-4d: neither - the watch stayed healthy and silent for 3x maxStaleness.
     */
    @Test
    void aRelayThatOmitsAShardFromWatchCreatedCannotWithholdItUndetected() throws Exception {
        assertTrue(run(true), "the watched key in the omitted shard was neither delivered nor did the watch end:"
                + " a keyless relay suppressed it undetected past maxStaleness (W8-4 / W8-4c)");
    }

    /** Returns true iff the required behaviour held: the shard-0 value was delivered or the watch ended. */
    private boolean run(boolean omitShard0) throws Exception {
        KeyPair clusterKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        ConfigSigner signer = new ConfigSigner(clusterKey);
        startServer(signer);
        publish(signer, 1, "/b/other", "b1");
        relay = new Relay(server.localPort(), omitShard0);
        long maxStaleMs = 2_000;
        ConfigdClientConfig cfg = ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", relay.port()).allowPlaintext(true).verifyWith(clusterKey.getPublic())
                .credentialSource(CredentialSource.staticBearer(TOKEN))
                .retryPolicy(new RetryPolicy(Duration.ofMillis(10), Duration.ofMillis(100), 2))
                .fullChainMaxStaleness(Duration.ofMillis(maxStaleMs)).limits(longIdle()).build();
        try (ConfigdEdgeClient client = ConfigdEdgeClient.open(cfg)) {
            Watch watch = client.watch(WatchTarget.key(WATCHED).with(WatchTarget.Flag.FULL_CHAIN_VERIFY),
                    WatchOptions.defaults());
            List<WatchEvent> events = subscribe(watch);
            try {
                watch.awaitCreated(Duration.ofSeconds(20));
            } catch (ConfigdException ended) {
                // The watch ended before it was created (the coverage did not verify): checked below as "ended".
            }
            Thread.sleep(500);
            publish(signer, 0, WATCHED, "SECRET-ROTATED");
            for (int i = 2; i < 8; i++) {
                publish(signer, 1, "/b/other", "b" + i); // shard 1 keeps streaming: the watch looks alive
                Thread.sleep(500);
            }
            long deadline = System.currentTimeMillis() + 3 * maxStaleMs;
            while (System.currentTimeMillis() < deadline) {
                if (values(events).contains("SECRET-ROTATED") || watch.terminalFuture().isDone()) {
                    break;
                }
                Thread.sleep(50);
            }
            boolean delivered = values(events).contains("SECRET-ROTATED");
            boolean ended = watch.terminalFuture().isDone();
            System.out.println("[R4-PoC omit=" + omitShard0 + "] delivered=" + delivered + " ended=" + ended
                    + " cursor=" + watch.cursor() + " relay dropped " + relay.dropped.size() + " frames, shard-0"
                    + " commits on the server: " + seqs[0]);
            return delivered || ended;
        }
    }

    // ---------------------------------------------------------------------------------------------------

    /** A TCP relay without the key: optionally strips shard 0 from WATCH_CREATED and drops every shard-0 frame. */
    private static final class Relay implements AutoCloseable {
        private final ServerSocket listener;
        private final List<Socket> sockets = new CopyOnWriteArrayList<>();
        private final boolean omitShard0;
        final List<EdgeFrame> dropped = new CopyOnWriteArrayList<>();

        Relay(int upstreamPort, boolean omitShard0) throws IOException {
            this.omitShard0 = omitShard0;
            listener = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
            Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        Socket client = listener.accept();
                        Socket upstream = new Socket(InetAddress.getLoopbackAddress(), upstreamPort);
                        sockets.add(client);
                        sockets.add(upstream);
                        Thread.ofVirtual().start(() -> pump(client, upstream, false));
                        Thread.ofVirtual().start(() -> pump(upstream, client, true));
                    }
                } catch (IOException closed) {
                    // listener closed
                }
            });
        }

        int port() {
            return listener.getLocalPort();
        }

        private void pump(Socket from, Socket to, boolean serverToClient) {
            try (DataInputStream din = new DataInputStream(from.getInputStream())) {
                OutputStream out = to.getOutputStream();
                while (true) {
                    int len = din.readInt();
                    byte[] frame = new byte[len];
                    ByteBuffer.wrap(frame).putInt(len);
                    din.readFully(frame, 4, len - 4);
                    byte[] forward = frame;
                    if (serverToClient && omitShard0) {
                        forward = rewrite(frame);
                    }
                    if (forward != null) {
                        out.write(forward);
                        out.flush();
                    }
                }
            } catch (IOException | RuntimeException eof) {
                try {
                    to.close();
                } catch (IOException ignored) {
                    // closing
                }
            }
        }

        private byte[] rewrite(byte[] raw) {
            byte version = raw[4];
            EdgeFrame f = EdgeFrameCodec.decode(raw, version);
            switch (f) {
                case EdgeFrame.WatchCreated wc -> {
                    List<EdgeFrame.ShardMode> kept = wc.shards().stream().filter(s -> s.gid() != 0).toList();
                    return EdgeFrameCodec.encode(new EdgeFrame.WatchCreated(wc.watchId(), kept), version);
                }
                case EdgeFrame.WatchSnapshotBegin b when b.gid() == 0 -> {
                    dropped.add(f);
                    return null;
                }
                case EdgeFrame.WatchSnapshotChunk c when c.gid() == 0 -> {
                    dropped.add(f);
                    return null;
                }
                case EdgeFrame.WatchSnapshotEnd e when e.gid() == 0 -> {
                    dropped.add(f);
                    return null;
                }
                case EdgeFrame.Notify n -> {
                    List<CommitNotification> kept = new ArrayList<>();
                    for (CommitNotification cn : n.notifications()) {
                        if (ChainAttestation.isShardHintNonce(cn.delta().nonce())
                                && ChainAttestation.shardHintGid(cn.delta().nonce()) == 0) {
                            continue;
                        }
                        kept.add(cn);
                    }
                    if (kept.size() == n.notifications().size()) {
                        return raw;
                    }
                    dropped.add(f);
                    return kept.isEmpty() ? null : EdgeFrameCodec.encode(new EdgeFrame.Notify(kept), version);
                }
                default -> {
                    return raw;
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

    private void startServer(ConfigSigner signer) throws Exception {
        MetricsRegistry registry = new MetricsRegistry();
        RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(registry);
        SlowConsumerGovernor governor = new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), metrics);
        server = new FanOutServer(
                Map.of(0, buffers[0], 1, buffers[1]),
                Map.of(0, new SnapshotReplaySource(states[0]::get), 1, new SnapshotReplaySource(states[1]::get)),
                new int[]{0, 1}, BOTH_SHARDS, WatchCursor.INITIAL_TOPOLOGY_EPOCH,
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0),
                null /* plaintext */, FanOutConfig.defaults(),
                FanOutServer.DEFAULT_TRANSPORT_QUEUE_FRAMES, FanOutServer.DEFAULT_MAX_SESSIONS,
                governor, metrics, Clock.system(), ROOT_GRANT,
                new EdgeAuthConfig(bearerChain(), 16_384, 8_192, Duration.ofHours(1).toMillis()),
                EdgeCertGate.OFF).withChainSigner(signer);
        server.start();
    }

    /** A leader-signed commit on shard {@code gid} (its own sequence; signing epoch = seq). */
    private void publish(ConfigSigner signer, int gid, String key, String value) throws Exception {
        long seq = ++seqs[gid];
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        List<ConfigMutation> muts = List.of(new ConfigMutation.Put(key, bytes));
        byte[] nonce = ByteBuffer.allocate(8).putLong(seq * 7919L + gid).array();
        ConfigDelta unsigned = new ConfigDelta(seq - 1, seq, muts, null, seq, nonce);
        ConfigDelta delta = new ConfigDelta(seq - 1, seq, muts, signer.sign(unsigned.signingPayload()), seq, nonce);
        HamtMap<String, VersionedValue> data = states[gid].get().data().put(key, new VersionedValue(bytes, seq, T0));
        states[gid].set(new ConfigSnapshot(data, seq, T0));
        buffers[gid].publish(new CommitNotification(seq, T0 + seq, delta));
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

    private static HostileServerLimits longIdle() {
        HostileServerLimits d = HostileServerLimits.defaults();
        return new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks());
    }
}
