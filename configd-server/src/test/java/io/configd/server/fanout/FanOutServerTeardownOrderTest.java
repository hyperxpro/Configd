package io.configd.server.fanout;

import io.configd.common.Clock;
import io.configd.common.auth.AuthenticatorChain;
import io.configd.common.config.ConfigSource;
import io.configd.distribution.CommitNotification;
import io.configd.distribution.FanOutBuffer;
import io.configd.distribution.SnapshotReplaySource;
import io.configd.distribution.fanout.FanOutConfig;
import io.configd.distribution.fanout.SlowConsumerGovernor;
import io.configd.distribution.fanout.SlowConsumerPolicyConfig;
import io.configd.distribution.fanout.WatchAuthorizer;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.WatchCursor;
import io.configd.observability.MetricsRegistry;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigMutation;
import io.configd.store.ConfigSigner;
import io.configd.store.ConfigSnapshot;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round 3 (b): the JDK transport's teardown wrote its {@code ERROR_CLOSE} straight to the socket while the writer
 * thread could still hold queued frames, or be in the middle of writing one. The frames the session offered just
 * before closing were lost (or, on TLS, their records could interleave with the bye's), so a full_chain_verify
 * client never saw the {@code WATCH_CANCELED} that names why its watch ended. The bye now goes through the writer,
 * after the queue drains.
 *
 * <p>Each connection here is a full_chain_verify watch whose serving node meets a delta it refuses to re-sign: the
 * sink offers {@code WATCH_CANCELED} and immediately closes the transport with the same reason.
 */
@Timeout(60)
class FanOutServerTeardownOrderTest {

    private static final WatchAuthorizer ROOT_GRANT = (principal, roles, target) -> true;
    private static final int FULL_CHAIN_FLAGS = EdgeFrame.WATCH_FLAG_FULL_CHAIN_VERIFY
            | EdgeFrame.WATCH_FLAG_SIGNED_BASE | EdgeFrame.WATCH_FLAG_SHARD_BOUND
            | EdgeFrame.WATCH_FLAG_SIGNED_PROGRESS;
    private static final int CONNECTIONS = 30;
    private static final String TOKEN = "teardown-order-token";

    private FanOutServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.close();
        }
    }

    private static AuthenticatorChain bearerChain() {
        Map<String, String> m = Map.of("configd.auth.bearer.token", TOKEN,
                "configd.auth.bearer.principal", "edge-fcv-svc");
        return AuthenticatorChain.build(List.of("bearer"), new ConfigSource() {
            @Override
            public Optional<String> getString(String key) {
                return Optional.ofNullable(m.get(key));
            }

            @Override
            public Set<String> keysWithPrefix(String prefix) {
                return m.keySet().stream().filter(k -> k.startsWith(prefix)).collect(Collectors.toSet());
            }
        });
    }

    @Test
    void theFramesQueuedBeforeATeardownReachThePeerAheadOfItsErrorClose() throws Exception {
        // A fresh server per connection: the governor would otherwise quarantine an identity whose sessions keep
        // ending, which is beside the point here.
        for (int i = 1; i <= CONNECTIONS; i++) {
            FanOutBuffer buffer = new FanOutBuffer(10_000);
            startServer(buffer);
            try (EdgeProtocolClient edge = EdgeProtocolClient.connectPlaintext(server.localPort(), 10_000)) {
                long watchId = 100 + i;
                edge.authenticateBearer(TOKEN);
                edge.sendRaw(EdgeFrameCodec.encode(new EdgeFrame.WatchCreate(watchId, 0, EdgeFrame.WATCH_TARGET_FULL,
                        new byte[0], WatchCursor.fromNow(), FULL_CHAIN_FLAGS), EdgeFrameCodec.EDGE_WIRE_VERSION_V2));
                List<EdgeFrame> frames = new ArrayList<>();
                EdgeFrame f;
                while (!((f = edge.readFrame()) instanceof EdgeFrame.WatchCreated)) {
                    assertTrue(f != null, "connection " + i + ": WATCH_CREATED, got " + frames);
                    frames.add(f);
                }
                // An unsigned delta reaches the serving node's buffer: it refuses to re-sign it.
                buffer.publish(new CommitNotification(1, 1_001L, new ConfigDelta(0, 1,
                        List.of(new ConfigMutation.Put("/k", "v".getBytes(StandardCharsets.UTF_8))), null, 1, null)));
                while ((f = edge.readFrame()) != null) {
                    frames.add(f);
                }
                assertTrue(frames.size() >= 2, "connection " + i + ": " + frames);
                EdgeFrame.ErrorClose bye = assertInstanceOf(EdgeFrame.ErrorClose.class, frames.get(frames.size() - 1),
                        "connection " + i + ": the ERROR_CLOSE is the last frame: " + frames);
                EdgeFrame.WatchCanceled canceled = assertInstanceOf(EdgeFrame.WatchCanceled.class,
                        frames.get(frames.size() - 2),
                        "connection " + i + ": the WATCH_CANCELED queued before the teardown precedes it: " + frames);
                assertEquals(watchId, canceled.watchId());
                assertEquals(bye.code(), canceled.code(), "one reason for both");
            }
            server.close();
            server = null;
        }
    }

    private void startServer(FanOutBuffer buffer) throws Exception {
        RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(new MetricsRegistry());
        // A watch needs an authenticated principal (a plaintext identity is never authorized), hence the token.
        server = new FanOutServer(Map.of(0, buffer), Map.of(0, new SnapshotReplaySource(() -> ConfigSnapshot.EMPTY)),
                new int[]{0}, t -> new int[]{0}, WatchCursor.INITIAL_TOPOLOGY_EPOCH,
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), null, FanOutConfig.defaults(),
                FanOutServer.DEFAULT_TRANSPORT_QUEUE_FRAMES, FanOutServer.DEFAULT_MAX_SESSIONS,
                new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), metrics), metrics, Clock.system(),
                ROOT_GRANT, new EdgeAuthConfig(bearerChain(), 16_384, 8_192, 3_600_000L), EdgeCertGate.OFF)
                .withChainSigner(new ConfigSigner(KeyPairGenerator.getInstance("Ed25519").generateKeyPair()));
        server.start();
    }
}
