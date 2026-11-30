package io.configd.conformance;

import io.configd.client.ConfigdClientConfig;
import io.configd.client.CredentialSource;
import io.configd.client.HostileServerLimits;
import io.configd.client.InMemoryCursorStore;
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
import io.configd.distribution.CommitNotificationSource;
import io.configd.distribution.FanOutBuffer;
import io.configd.distribution.ReplaySource;
import io.configd.distribution.SnapshotReplaySource;
import io.configd.distribution.fanout.FanOutConfig;
import io.configd.distribution.fanout.SlowConsumerGovernor;
import io.configd.distribution.fanout.SlowConsumerPolicyConfig;
import io.configd.distribution.fanout.WatchAuthorizer;
import io.configd.observability.MetricsRegistry;
import io.configd.server.fanout.EdgeAuthConfig;
import io.configd.server.fanout.EdgeCertGate;
import io.configd.server.fanout.FanOutServer;
import io.configd.server.fanout.RegistryFanOutSessionMetrics;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigMutation;
import io.configd.store.ConfigSnapshot;
import io.configd.store.VersionedValue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 9, finding V9-1 (HIGH) end to end: the real client against a live {@link FanOutServer} (the
 * production transport, session loop, driver and governor, all defaults), so the finding depends on no model of either
 * side. A trusted-edge watch of {@code /a/} on a single-shard node that is written fifty times a second, at
 * {@code /b/k}. The client reads and acknowledges everything it is sent. See
 * {@code io.configd.distribution.fanout.Verify9BusyShardBookmarkFindingTest} for the mechanism, clauses and fix
 * direction.
 *
 * <p>Observed on {@code 55416d2}: the node never bookmarks the watch, demotes its connection every 256 commits (about
 * every 5 s here), each demotion re-sends the watch a base of {@code /a/} (empty), and the third demotion quarantines
 * the identity, after which the next {@code /a/} write does not reach the application for the 60 s cooldown.
 */
@Tag("verify9-finding")
@Timeout(180)
class Verify9RealServerFindingTest {

    private static final String TOKEN = "example-verify9-busy-shard-token";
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
    private final FanOutBuffer buffer = new FanOutBuffer(10_000);
    private final AtomicReference<ConfigSnapshot> state = new AtomicReference<>(ConfigSnapshot.EMPTY);
    private long seq;

    @AfterEach
    void stop() {
        if (server != null) {
            server.close();
        }
    }

    @Test
    void aNarrowWatchOnABusyShardKeepsStreamingWithoutRebases() throws Exception {
        RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(new MetricsRegistry());
        SlowConsumerGovernor governor = new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), metrics);
        Map<Integer, CommitNotificationSource> sources = Map.of(0, buffer);
        Map<Integer, ReplaySource> replays = Map.of(0, new SnapshotReplaySource(state::get));
        server = new FanOutServer(sources, replays, new int[]{0}, t -> new int[]{0}, 1L,
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), null, FanOutConfig.defaults(),
                FanOutServer.DEFAULT_TRANSPORT_QUEUE_FRAMES, FanOutServer.DEFAULT_MAX_SESSIONS,
                governor, metrics, Clock.system(),
                ROOT_GRANT, new EdgeAuthConfig(bearerChain(), 16_384, 8_192, Duration.ofHours(1).toMillis()),
                EdgeCertGate.OFF);
        server.start();
        try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.localPort()))) {
            Watch watch = client.watch(WatchTarget.prefix("/a/"), WatchOptions.defaults());
            List<WatchEvent> events = new CopyOnWriteArrayList<>();
            watch.subscribe(new Flow.Subscriber<>() {
                @Override
                public void onSubscribe(Flow.Subscription s) {
                    s.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(WatchEvent e) {
                    events.add(e);
                }

                @Override
                public void onError(Throwable t) {
                }

                @Override
                public void onComplete() {
                }
            });
            watch.awaitCreated(Duration.ofSeconds(10));
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (System.nanoTime() < end) {
                put("/b/k", "x" + seq); // 50 writes a second the watch does not match
                Thread.sleep(20);
            }
            long rebases = events.stream().filter(e -> e.kind() == WatchEvent.Kind.BASE).count();
            SlowConsumerGovernor.ConsumerState after = governor.state("edge-verify9-svc");
            put("/a/k", "after");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < deadline && events.stream().noneMatch(e -> e.kind() == WatchEvent.Kind.CHANGES)) {
                Thread.sleep(20);
            }
            assertTrue(events.stream().anyMatch(e -> e.kind() == WatchEvent.Kind.CHANGES), "the write of /a/k did "
                    + "not reach the watch within 10 s after " + seq + " writes to /b/k (" + rebases + " bases "
                    + "re-sent before it; the governor holds the identity " + after + ")");
            assertEquals(0L, rebases, "the node re-sent the watch its (empty) base " + rebases + " times while it "
                    + "was reading and acknowledging everything: each is a demotion of the connection");
        }
    }

    private synchronized void put(String key, String value) {
        byte[] v = value.getBytes(StandardCharsets.UTF_8);
        long s = ++seq;
        state.set(new ConfigSnapshot(state.get().data().put(key, new VersionedValue(v, s, 0L)), s, 0L));
        buffer.publish(new CommitNotification(s, System.currentTimeMillis(), new ConfigDelta(s - 1, s,
                List.of(new ConfigMutation.Put(key, v)))));
    }

    private static ConfigdClientConfig config(int port) throws Exception {
        HostileServerLimits d = HostileServerLimits.defaults();
        return ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", port)
                .allowPlaintext(true)
                .verifyWith(KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPublic())
                .credentialSource(CredentialSource.staticBearer(TOKEN))
                .cursorStore(new InMemoryCursorStore())
                .retryPolicy(new RetryPolicy(Duration.ofMillis(10), Duration.ofMillis(100), 50))
                .limits(new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                        30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks()))
                .build();
    }

    private static AuthenticatorChain bearerChain() {
        Map<String, String> m = Map.of("configd.auth.bearer.token", TOKEN,
                "configd.auth.bearer.principal", "edge-verify9-svc");
        return AuthenticatorChain.build(List.of("bearer"), new ConfigSource() {
            @Override
            public Optional<String> getString(String k) {
                return Optional.ofNullable(m.get(k));
            }

            @Override
            public Set<String> keysWithPrefix(String prefix) {
                return m.keySet().stream().filter(k -> k.startsWith(prefix)).collect(Collectors.toSet());
            }
        });
    }
}
