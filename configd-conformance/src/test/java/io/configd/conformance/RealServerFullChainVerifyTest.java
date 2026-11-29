package io.configd.conformance;

import io.configd.client.BadSubscribeException;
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
import io.configd.distribution.wire.EdgeSnapshotCodec;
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

import java.io.ByteArrayOutputStream;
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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Real-server conformance for {@code full_chain_verify} (RFC 02 W5-2 / W8-4a / W8-4b): the reference client watches
 * a live {@link FanOutServer} through a pass-through relay that records every server-to-client frame, and the
 * recording is checked independently of the client: the watch connection carries no {@code WATCH_EVENT}, every
 * {@code NOTIFY} delta carries a shard-bound signature by the cluster key, and every catch-up snapshot carries a
 * verifying base attestation.
 */
@Timeout(90)
class RealServerFullChainVerifyTest {

    private static final long T0 = 1_700_000_000_000L;
    private static final String TOKEN = "s3cr3t-fcv-token";
    private static final ShardResolver SINGLE_SHARD = t -> new int[]{0};
    private static final WatchAuthorizer ROOT_GRANT = (principal, roles, target) -> true;

    private FanOutServer server;
    private Relay relay;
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

    @Test
    @Tag("clause:W8-4a")
    @Tag("clause:W8-4b")
    @Tag("clause:W5-2")
    void theRealServerSendsOnlyVerifyingSignedFramesToAFullChainVerifyWatch() throws Exception {
        KeyPair clusterKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        ConfigSigner signer = new ConfigSigner(clusterKey);
        startServer(signer);
        publish(signer, 1, "/app/a", "1");
        publish(signer, 2, "/other/b", "2");
        relay = new Relay(server.localPort());

        try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(relay.port(), clusterKey))) {
            Watch watch = client.watch(WatchTarget.prefix("/app/")
                    .with(WatchTarget.Flag.FULL_CHAIN_VERIFY, WatchTarget.Flag.WITH_INITIAL_SNAPSHOT),
                    WatchOptions.defaults());
            List<WatchEvent> events = subscribe(watch);
            watch.awaitCreated(Duration.ofSeconds(20));
            await("the attested base delivered /app/a", () -> values(events).contains("1"));

            publish(signer, 3, "/app/c", "3");
            publish(signer, 4, "/other/d", "4"); // streamed (match-all) and filtered out locally
            publish(signer, 5, "/app/e", "5");
            await("the tail delivered through the client's verification", () -> values(events).contains("5"));
            assertFalse(watch.terminalFuture().isDone(), "every genuine frame verified");
            assertEquals(List.of("1", "3", "5"), values(events), "base then tail, filtered to /app/ locally");
            await("cursor advanced by the signed toVersion", () -> componentS(watch.cursor()) == 5L);
        }

        List<EdgeFrame> frames = relay.serverFrames();
        assertTrue(frames.stream().noneMatch(f -> f instanceof EdgeFrame.WatchEvent),
                "W5-2: a full_chain_verify watch is never sent an unsigned WATCH_EVENT");
        List<CommitNotification> deltas = new ArrayList<>();
        frames.stream().filter(f -> f instanceof EdgeFrame.Notify)
                .forEach(f -> deltas.addAll(((EdgeFrame.Notify) f).notifications()));
        assertEquals(List.of(3L, 4L, 5L), deltas.stream().map(CommitNotification::seq).toList(),
                "every commit after the base, matching or not, as NOTIFY");
        for (CommitNotification cn : deltas) {
            assertEquals(0, ChainAttestation.shardHintGid(cn.delta().nonce()));
            assertTrue(signer.verify(ChainAttestation.shardBoundPayload(0, WatchCursor.INITIAL_TOPOLOGY_EPOCH,
                    cn.commitTimestampMillis(), cn.delta()), cn.delta().signature()),
                    "W8-4a: the delta at " + cn.seq() + " is bound to shard 0 by the cluster key");
            assertEquals(cn.seq(), cn.delta().toVersion());
        }

        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (EdgeFrame f : frames) {
            if (f instanceof EdgeFrame.WatchSnapshotChunk c && c.index() != ChainAttestation.PROGRESS_CHUNK_INDEX) {
                body.write(c.bytes());
            }
        }
        byte[] bytes = body.toByteArray();
        EdgeSnapshotCodec.Parsed parsed = EdgeSnapshotCodec.deserializeWithTrailer(bytes);
        ChainAttestation.BaseAttestation a = parsed.baseAttestation();
        assertNotNull(a, "W8-4b: the base carries an attestation");
        assertEquals(2L, a.snapshotSeq());
        assertEquals(2L, a.signingEpoch(), "the floor is the epoch of the delta that produced the base");
        assertEquals(2, parsed.snapshot().size(), "match-all: the whole shard, filtered by the driver");
        assertTrue(signer.verify(a.signingPayload(ChainAttestation.sha256Prefix(bytes, parsed.trailerStart())),
                a.signature()), "W8-4b: the attestation verifies over SHA-256 of the body");

        long watchId = -1;
        for (EdgeFrame f : frames) {
            if (f instanceof EdgeFrame.WatchCreated wc) {
                watchId = wc.watchId();
            }
        }
        long prevSeq = -1;
        long prevNow = -1;
        int statements = 0;
        for (EdgeFrame f : frames) {
            if (f instanceof EdgeFrame.WatchSnapshotChunk c && c.index() == ChainAttestation.PROGRESS_CHUNK_INDEX) {
                ChainAttestation.SignedProgress p = ChainAttestation.SignedProgress.decodeValue(c.bytes());
                assertTrue(signer.verify(ChainAttestation.SignedProgress.signingPayload(c.gid(),
                        WatchCursor.INITIAL_TOPOLOGY_EPOCH, p.latestSeq(), p.signingEpoch(), p.serverNowMillis(),
                        watchId), p.signature()), "W8-4c: progress verifies, bound to this watch's nonce");
                assertTrue(p.latestSeq() >= prevSeq && p.serverNowMillis() > prevNow, "monotonic, advancing");
                prevSeq = p.latestSeq();
                prevNow = p.serverNowMillis();
                statements++;
            }
        }
        assertTrue(statements >= 1, "the real server sends signed progress (default cadence 1 s)");
    }

    @Test
    @Tag("clause:W8-4b")
    void aServerWithoutTheSigningKeyRefusesSignedBaseAndTheWatchFailsLoudly() throws Exception {
        KeyPair clusterKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        startServer(null);
        try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.localPort(), clusterKey))) {
            Watch watch = client.watch(WatchTarget.full().with(WatchTarget.Flag.FULL_CHAIN_VERIFY),
                    WatchOptions.defaults());
            List<WatchEvent> events = subscribe(watch);
            ExecutionException ee = assertThrows(ExecutionException.class,
                    () -> watch.terminalFuture().get(20, TimeUnit.SECONDS));
            assertInstanceOf(BadSubscribeException.class, ee.getCause());
            publish(new ConfigSigner(clusterKey), 1, "/app/a", "1");
            Thread.sleep(200);
            assertTrue(events.isEmpty(), "never served without the protection it asked for");
        }
    }

    /**
     * Red-team regression (round 3): the honest server's own refusal must reach the application. When the serving
     * node refuses to re-sign a delta (here an unsigned one in its buffer), {@code WatchMultiplexSink} ends the watch.
     * It used {@code WATCH_CANCELED(SERVER_SHUTDOWN)}, which the client took as the cancel-ack of a
     * {@code WATCH_CANCEL} it had never sent; it marked the watch closed, which disabled W8-4c staleness and the
     * reconnect re-create and delivered no terminal, so the watch was abandoned. It must now end visibly, on its
     * own terms. The reason is now {@code GAP_UNRECOVERABLE} (RFC 02 W8-4a, 07 E3-1): the chain cannot be served
     * verifiably from the cursor, so the client re-bootstraps from an attested base instead of resuming into the
     * same refusal. Since the JDK transport writes its {@code ERROR_CLOSE} through its writer, that
     * {@code WATCH_CANCELED} reaches the client on every run ({@code FanOutServerTeardownOrderTest}).
     */
    @Test
    @Tag("clause:W8-4c")
    void aReSigningRefusalByTheRealServerEndsTheWatchVisibly() throws Exception {
        KeyPair clusterKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        ConfigSigner signer = new ConfigSigner(clusterKey);
        startServer(signer);
        publish(signer, 1, "/app/a", "1");
        relay = new Relay(server.localPort());
        ConfigdClientConfig cfg = ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", relay.port()).allowPlaintext(true).verifyWith(clusterKey.getPublic())
                .credentialSource(CredentialSource.staticBearer(TOKEN))
                .retryPolicy(new RetryPolicy(Duration.ofMillis(10), Duration.ofMillis(100), 2))
                .fullChainMaxStaleness(Duration.ofSeconds(3)).limits(longIdle()).build();
        try (ConfigdEdgeClient client = ConfigdEdgeClient.open(cfg)) {
            Watch watch = client.watch(WatchTarget.prefix("/app/")
                    .with(WatchTarget.Flag.FULL_CHAIN_VERIFY, WatchTarget.Flag.WITH_INITIAL_SNAPSHOT),
                    WatchOptions.defaults());
            List<WatchEvent> events = subscribe(watch);
            await("the attested base delivered /app/a", () -> values(events).contains("1"));

            // An unsigned delta reaches the serving node's buffer: it refuses to re-sign it (never launders).
            byte[] bytes = "2".getBytes(StandardCharsets.UTF_8);
            buffer.publish(new CommitNotification(2, T0 + 2, new ConfigDelta(1, 2,
                    List.of(new ConfigMutation.Put("/app/b", bytes)), null, 2, null)));
            ExecutionException ee = assertThrows(ExecutionException.class,
                    () -> watch.terminalFuture().get(20, TimeUnit.SECONDS),
                    "the application is told the watch ended; it does not go silent");
            // The vulnerable build abandoned the watch: it reconnected without a WATCH_CREATE and only the server's
            // pre-SUBSCRIBE deadline ended it, as a misleading PROTOCOL_VIOLATION. A relay heartbeating the bare
            // connection avoids that deadline and the watch then never ends (WatchCancelAckPocTest).
            assertFalse(ee.getCause() instanceof io.configd.client.ProtocolViolationException,
                    "the watch was re-created and ended on its own terms, not abandoned: " + ee.getCause());
            assertTrue(relay.serverFrames().stream().filter(f -> f instanceof EdgeFrame.WatchCreated).count() >= 2,
                    "the client re-created the watch after the server ended it");
            List<EdgeFrame> frames = relay.serverFrames();
            assertTrue(frames.stream().anyMatch(f -> f instanceof EdgeFrame.WatchCanceled wc
                            && wc.code() == io.configd.distribution.wire.ErrorCode.GAP_UNRECOVERABLE),
                    "the refusal reached the client as a gap: " + frames);
            // Each gap re-bootstraps from the attested base, which this test's store holds at seq 1, so "1" arrives
            // exactly once per base the server sent, and the unsigned "2" never.
            long bases = frames.stream().filter(f -> f instanceof EdgeFrame.WatchSnapshotEnd).count();
            assertEquals(java.util.Collections.nCopies((int) bases, "1"), values(events),
                    "nothing unsigned was delivered: only the attested base, once per base sent");
        }
    }

    // ---------------------------------------------------------------------------------------------------

    /** A pass-through TCP relay that decodes and records every server-to-client frame. */
    private static final class Relay implements AutoCloseable {
        private final ServerSocket listener;
        private final List<EdgeFrame> serverFrames = new CopyOnWriteArrayList<>();
        private final List<Socket> sockets = new CopyOnWriteArrayList<>();

        Relay(int upstreamPort) throws IOException {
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

        List<EdgeFrame> serverFrames() {
            return List.copyOf(serverFrames);
        }

        private void pump(Socket from, Socket to, boolean record) {
            try (DataInputStream din = new DataInputStream(from.getInputStream())) {
                OutputStream out = to.getOutputStream();
                while (true) {
                    int len = din.readInt();
                    byte[] frame = new byte[len];
                    ByteBuffer.wrap(frame).putInt(len);
                    din.readFully(frame, 4, len - 4);
                    if (record) {
                        serverFrames.add(EdgeFrameCodec.decode(frame));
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

    private void startServer(ConfigSigner signer) throws Exception {
        MetricsRegistry registry = new MetricsRegistry();
        RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(registry);
        this.buffer = new FanOutBuffer(10_000);
        SlowConsumerGovernor governor = new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), metrics);
        server = new FanOutServer(
                Map.of(0, buffer),
                Map.of(0, new SnapshotReplaySource(replayState::get)),
                new int[]{0}, SINGLE_SHARD, WatchCursor.INITIAL_TOPOLOGY_EPOCH,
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

    private static ConfigdClientConfig config(int port, KeyPair clusterKey) {
        return ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", port)
                .allowPlaintext(true)
                .verifyWith(clusterKey.getPublic())
                .credentialSource(CredentialSource.staticBearer(TOKEN))
                .retryPolicy(new RetryPolicy(Duration.ofMillis(10), Duration.ofMillis(100), 2))
                .limits(longIdle())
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

    private static long componentS(WatchCursor cursor) {
        return cursor.components().stream().filter(c -> c.gid() == 0)
                .mapToLong(WatchCursor.Component::s).findFirst().orElse(-1L);
    }

    private static HostileServerLimits longIdle() {
        HostileServerLimits d = HostileServerLimits.defaults();
        return new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks());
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
