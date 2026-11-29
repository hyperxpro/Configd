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
import io.configd.store.VersionedValue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A {@code full_chain_verify} watch closed by its application from inside {@code onNext}, against a live
 * {@link FanOutServer}.
 */
@Timeout(120)
class RealServerFullChainCloseFromOnNextTest {

    private static final long T0 = 1_700_000_000_000L;
    private static final String TOKEN = "example-verify6-close";
    private static final ShardResolver SINGLE_SHARD = t -> new int[]{0};
    /** Grants every watch and the whole-store SUBSCRIBE (the lambda form denies SUBSCRIBE by default). */
    private static final WatchAuthorizer ROOT_GRANT = new WatchAuthorizer() {
        @Override
        public boolean authorizeWatch(String principal, Set<String> roles,
                                      io.configd.distribution.fanout.WatchTarget target) {
            return true;
        }

        @Override
        public boolean authorizeSubscribe(String principal, Set<String> roles) {
            return true;
        }
    };

    private FanOutServer server;
    private FanOutBuffer buffer;
    private final AtomicReference<ConfigSnapshot> state = new AtomicReference<>(ConfigSnapshot.EMPTY);
    private KeyPair clusterKey;
    private ConfigSigner signer;

    @AfterEach
    void stop() {
        if (server != null) {
            server.close();
        }
    }

    /**
     * Closing the watch closes its EdgeSession, whose close waits for the watch's delivery lane to go quiet. Called
     * from {@code onNext}, that wait runs on the delivery lane itself, so it must not wait for it: bounded only by
     * the handshake timeout (6 s here), the callback would stall for all of it.
     */
    @Test
    void closingAFullChainVerifyWatchFromOnNextReturnsPromptly() throws Exception {
        startServer();
        HostileServerLimits d = HostileServerLimits.defaults();
        HostileServerLimits limits = new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), 6_000, 30_000,
                d.maxSnapshotTotalBytes(), d.maxSnapshotChunks());
        AtomicLong closeMillis = new AtomicLong(-1);
        AtomicReference<WatchCursor> cursorInside = new AtomicReference<>();
        try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(limits))) {
            Watch watch = client.watch(WatchTarget.prefix("/app/").with(WatchTarget.Flag.FULL_CHAIN_VERIFY),
                    WatchOptions.defaults());
            subscribe(watch, e -> {
                cursorInside.set(watch.cursor());
                long t = System.nanoTime();
                watch.close();
                closeMillis.compareAndSet(-1, (System.nanoTime() - t) / 1_000_000);
            });
            watch.awaitCreated(Duration.ofSeconds(10));
            Thread.sleep(300);
            publishPut(1, "/app/a", "1");
            await("onNext called close()", () -> closeMillis.get() >= 0);
            assertTrue(cursorInside.get() != null, "cursor() from inside onNext returned");
            assertTrue(closeMillis.get() < 3_000, "Watch.close() from inside onNext took " + closeMillis.get()
                    + " ms (handshakeTimeoutMs is 6000): it waited on the delivery lane it was running on");
        }
    }

    private void startServer() throws Exception {
        clusterKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        signer = new ConfigSigner(clusterKey);
        MetricsRegistry registry = new MetricsRegistry();
        RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(registry);
        buffer = new FanOutBuffer(10_000);
        SlowConsumerGovernor governor = new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), metrics);
        server = new FanOutServer(Map.of(0, buffer), Map.of(0, new SnapshotReplaySource(state::get)),
                new int[]{0}, SINGLE_SHARD, 1L,
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), null, FanOutConfig.defaults(),
                FanOutServer.DEFAULT_TRANSPORT_QUEUE_FRAMES, FanOutServer.DEFAULT_MAX_SESSIONS, governor, metrics,
                Clock.system(), ROOT_GRANT,
                new EdgeAuthConfig(bearerChain(), 16_384, 8_192, Duration.ofHours(1).toMillis()),
                EdgeCertGate.OFF).withChainSigner(signer);
        server.start();
    }

    /** A leader-signed commit at {@code seq} (signing epoch = seq) onto the current store. */
    private void publishPut(long seq, String key, String value) throws Exception {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        List<ConfigMutation> muts = List.of(new ConfigMutation.Put(key, bytes));
        byte[] nonce = ByteBuffer.allocate(8).putLong(seq * 7919L).array();
        ConfigDelta unsigned = new ConfigDelta(seq - 1, seq, muts, null, seq, nonce);
        ConfigDelta delta = new ConfigDelta(seq - 1, seq, muts, signer.sign(unsigned.signingPayload()), seq, nonce);
        state.set(new ConfigSnapshot(state.get().data().put(key, new VersionedValue(bytes, seq, T0)), seq, T0));
        buffer.publish(new CommitNotification(seq, T0 + seq, delta));
    }

    private ConfigdClientConfig config(HostileServerLimits limits) {
        return ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", server.localPort())
                .allowPlaintext(true)
                .verifyWith(clusterKey.getPublic())
                .credentialSource(CredentialSource.staticBearer(TOKEN))
                .retryPolicy(new RetryPolicy(Duration.ofMillis(10), Duration.ofMillis(100), 8))
                .fullChainMaxStaleness(Duration.ofSeconds(30))
                .limits(limits)
                .build();
    }

    private static AuthenticatorChain bearerChain() {
        Map<String, String> m = Map.of("configd.auth.bearer.token", TOKEN,
                "configd.auth.bearer.principal", "edge-close-svc");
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

    private static void subscribe(Watch watch, Consumer<WatchEvent> onNext) {
        watch.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(WatchEvent item) {
                onNext.accept(item);
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onComplete() {
            }
        });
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
