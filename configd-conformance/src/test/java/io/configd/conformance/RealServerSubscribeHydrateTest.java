package io.configd.conformance;

import io.configd.client.ConfigdClientConfig;
import io.configd.client.HostileServerLimits;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.RetryPolicy;
import io.configd.client.edge.ConfigChange;
import io.configd.client.edge.ConfigdEdgeClient;
import io.configd.client.edge.Subscription;
import io.configd.client.edge.SubscribeOptions;
import io.configd.common.Clock;
import io.configd.distribution.CommitNotification;
import io.configd.distribution.FanOutBuffer;
import io.configd.distribution.SnapshotReplaySource;
import io.configd.distribution.fanout.FanOutConfig;
import io.configd.observability.MetricsRegistry;
import io.configd.server.fanout.FanOutServer;
import io.configd.server.fanout.RegistryFanOutSessionMetrics;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigMutation;
import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import io.configd.store.VersionedValue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.Signature;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Real-server conformance: drives the thin reference client against a live {@link FanOutServer} (the edge data
 * plane), proving the connect and subscribe / hydrate / signed-chain-verify / apply / {@code CURSOR_ACK} paths
 * interoperate with the actual server wire, not just a mock.
 */
@Timeout(60)
class RealServerSubscribeHydrateTest {

    private static final long T0 = 1_700_000_000_000L;
    private static final SecureRandom RNG = new SecureRandom();

    private FanOutServer server;
    private final AtomicReference<ConfigSnapshot> replayState =
            new AtomicReference<>(ConfigSnapshot.EMPTY);

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.close();
        }
    }

    @Test
    void clientHydratesAndVerifiesAgainstRealFanOutServer() throws Exception {
        KeyPair leader = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        FanOutBuffer buffer = new FanOutBuffer(10_000);
        int port = startServer(buffer);

        // The leader publishes a signed, contiguous, monotonically-epoched chain into the fan-out plane.
        publish(buffer, leader, 0, 1, 1, "app/name", "configd");
        publish(buffer, leader, 1, 2, 2, "app/region", "us-east");
        publish(buffer, leader, 2, 3, 3, "app/tier", "gold");

        ConfigdClientConfig config = ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", port)
                .allowPlaintext(true)
                .verifyWith(leader.getPublic())
                .retryPolicy(new RetryPolicy(Duration.ofMillis(10), Duration.ofMillis(100), 5))
                .limits(longIdle())
                .build();

        try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config)) {
            Subscription sub = client.subscribeFullStore(SubscribeOptions.defaults());
            sub.awaitHydrated(Duration.ofSeconds(20));

            await("verified chain applied to version 3", () -> sub.view().currentVersion() == 3);
            assertArrayEquals("configd".getBytes(StandardCharsets.UTF_8), sub.view().get("app/name").orElseThrow());
            assertArrayEquals("us-east".getBytes(StandardCharsets.UTF_8), sub.view().get("app/region").orElseThrow());
            assertArrayEquals("gold".getBytes(StandardCharsets.UTF_8), sub.view().get("app/tier").orElseThrow());
            assertEquals(3, sub.view().size());
        }
    }

    @Test
    @Tag("clause:F6-6b")
    void aRestartedSubscriberDropsAKeyDeletedWhileItWasDown() throws Exception {
        KeyPair leader = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        FanOutBuffer buffer = new FanOutBuffer(4);
        int port = startServer(buffer);

        InMemoryCursorStore cursors = new InMemoryCursorStore();
        Map<String, Held> appState = new ConcurrentHashMap<>(); // the application's own copy, kept across restarts
        ConfigdClientConfig config = ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", port)
                .allowPlaintext(true)
                .verifyWith(leader.getPublic())
                .cursorStore(cursors)
                .retryPolicy(new RetryPolicy(Duration.ofMillis(10), Duration.ofMillis(100), 5))
                .limits(longIdle())
                .build();

        try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config)) {
            Subscription sub = client.subscribeFullStore(SubscribeOptions.defaults());
            sub.subscribe(new DurableApp(appState));
            sub.awaitHydrated(Duration.ofSeconds(20));
            publish(buffer, leader, 0, 1, 1, "app/name", "configd");
            publish(buffer, leader, 1, 2, 2, "creds/svc", "secret");
            await("the first process applied the live chain", () -> sub.view().currentVersion() == 2
                    && holds(appState, sub));
        }

        // While no client runs: the credential is revoked, and enough commits follow that the buffer no longer
        // reaches back to the persisted cursor, so the restarted client is answered with a snapshot.
        publishDelete(buffer, leader, 2, 3, 3, "creds/svc");
        for (long v = 4; v <= 8; v++) {
            publish(buffer, leader, v - 1, v, v, "app/fill-" + v, "x");
        }

        DurableApp restarted = new DurableApp(appState);
        try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config)) {
            Subscription sub = client.subscribeFullStore(SubscribeOptions.defaults());
            sub.subscribe(restarted);
            sub.awaitHydrated(Duration.ofSeconds(20));
            await("the restarted client hydrated", () -> sub.view().currentVersion() == 8);
            settle(() -> holds(appState, sub));
            assertFalse(appState.containsKey("creds/svc"), "the key deleted while the client was down is gone");
            assertTrue(holds(appState, sub), "the restarted application holds exactly the view: " + appState.keySet());
            assertTrue(restarted.sawBase, "the restarted client's hydration reached the stream as a base");
        }
    }

    @Test
    @Tag("clause:F10-1f")
    void aRestartedClassicSubscriptionHydratesTheViewBeforeAwaitHydratedReturns() throws Exception {
        restartWithinTheBuffer(FanOutConfig.defaults(), "", SubscribeOptions.defaults());
    }

    @Test
    @Tag("clause:F10-1f")
    void aRestartedFilteredSubscriptionHydratesTheViewBeforeAwaitHydratedReturns() throws Exception {
        restartWithinTheBuffer(FanOutConfig.defaults().withServerSidePrefixFilter(true, java.util.Set.of()), "app/",
                SubscribeOptions.defaults().withAcceptFiltered(true));
    }

    /**
     * A previous process applied the whole chain and persisted its cursor; the buffer still reaches back to it and
     * nothing is committed while the client is down, so resuming at that cursor would be answered TAIL with no
     * deltas to come. The new process's view must nevertheless hold the whole state once awaitHydrated returns.
     */
    private void restartWithinTheBuffer(FanOutConfig fanOut, String prefix, SubscribeOptions options) throws Exception {
        KeyPair leader = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        FanOutBuffer buffer = new FanOutBuffer(10_000);
        int port = startServer(buffer, fanOut);
        publish(buffer, leader, 0, 1, 1, "app/name", "configd");
        publish(buffer, leader, 1, 2, 2, "app/region", "us-east");
        publish(buffer, leader, 2, 3, 3, "app/tier", "gold");

        InMemoryCursorStore cursors = new InMemoryCursorStore();
        ConfigdClientConfig config = ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", port)
                .allowPlaintext(true)
                .verifyWith(leader.getPublic())
                .cursorStore(cursors)
                .retryPolicy(new RetryPolicy(Duration.ofMillis(10), Duration.ofMillis(100), 5))
                .limits(longIdle())
                .build();
        List<String> prefixes = prefix.isEmpty() ? List.of() : List.of(prefix);

        try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config)) {
            Subscription sub = prefixes.isEmpty() ? client.subscribeFullStore(options)
                    : client.subscribePrefixes(prefixes, options);
            sub.awaitHydrated(Duration.ofSeconds(20));
            await("the first process applied the chain", () -> sub.view().size() == 3 && sub.cursor() >= 3);
        }

        try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config)) {
            Subscription sub = prefixes.isEmpty() ? client.subscribeFullStore(options)
                    : client.subscribePrefixes(prefixes, options);
            sub.awaitHydrated(Duration.ofSeconds(20));
            assertEquals(3, sub.view().size(), "the restarted view is whole as soon as awaitHydrated returns");
            assertArrayEquals("gold".getBytes(StandardCharsets.UTF_8), sub.view().get("app/tier").orElseThrow());
        }
    }

    /** One key of an application's persisted copy, with the version of its latest change. */
    private record Held(byte[] value, long version) {
    }

    /** An application whose state outlives the client: it applies PUT and DELETE, and BASE as a replacement. */
    private static final class DurableApp implements Flow.Subscriber<ConfigChange> {
        private final Map<String, Held> state;
        private volatile boolean sawBase;

        DurableApp(Map<String, Held> state) {
            this.state = state;
        }

        @Override
        public void onSubscribe(Flow.Subscription s) {
            s.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(ConfigChange c) {
            switch (c.kind()) {
                case PUT -> state.put(c.key(), new Held(c.value(), c.version()));
                case DELETE -> state.remove(c.key());
                case BASE -> {
                    state.values().removeIf(h -> h.version() < c.version());
                    sawBase = true;
                }
            }
        }

        @Override
        public void onError(Throwable t) {
        }

        @Override
        public void onComplete() {
        }
    }

    private static boolean holds(Map<String, Held> state, Subscription sub) {
        if (state.size() != sub.view().size()) {
            return false;
        }
        return state.entrySet().stream().allMatch(e -> sub.view().get(e.getKey())
                .map(v -> Arrays.equals(v, e.getValue().value())).orElse(false));
    }

    private void publishDelete(FanOutBuffer buffer, KeyPair leader, long from, long to, long epoch, String key)
            throws Exception {
        List<ConfigMutation> mutations = List.of(new ConfigMutation.Delete(key));
        ConfigDelta delta = signed(leader, from, to, epoch, mutations);
        ConfigSnapshot current = replayState.get();
        replayState.set(new ConfigSnapshot(current.data().remove(key), to, T0));
        buffer.publish(new CommitNotification(to, T0, delta));
    }

    private int startServer(FanOutBuffer buffer) throws Exception {
        return startServer(buffer, FanOutConfig.defaults());
    }

    private int startServer(FanOutBuffer buffer, FanOutConfig fanOut) throws Exception {
        MetricsRegistry registry = new MetricsRegistry();
        server = new FanOutServer(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0),
                null, // plaintext (test-only)
                buffer,
                new SnapshotReplaySource(replayState::get),
                fanOut,
                FanOutServer.DEFAULT_TRANSPORT_QUEUE_FRAMES,
                new RegistryFanOutSessionMetrics(registry),
                Clock.system());
        server.start();
        return server.localPort();
    }

    /** Publishes one signed committed mutation: the buffer notification + the cumulative replay snapshot. */
    private void publish(FanOutBuffer buffer, KeyPair leader, long from, long to, long epoch,
                         String key, String value) throws Exception {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        ConfigDelta delta = signedPut(leader, from, to, epoch, key, bytes);
        ConfigSnapshot current = replayState.get();
        HamtMap<String, VersionedValue> data = current.data().put(key, new VersionedValue(bytes, to, T0));
        replayState.set(new ConfigSnapshot(data, to, T0));
        buffer.publish(new CommitNotification(to, T0, delta));
    }

    private static ConfigDelta signedPut(KeyPair leader, long from, long to, long epoch, String key, byte[] value)
            throws Exception {
        return signed(leader, from, to, epoch, List.of(new ConfigMutation.Put(key, value)));
    }

    private static ConfigDelta signed(KeyPair leader, long from, long to, long epoch, List<ConfigMutation> mutations)
            throws Exception {
        byte[] nonce = new byte[ConfigDelta.NONCE_LEN];
        RNG.nextBytes(nonce);
        ConfigDelta unsigned = new ConfigDelta(from, to, mutations, null, epoch, nonce);
        Signature sig = Signature.getInstance("Ed25519");
        sig.initSign(leader.getPrivate());
        sig.update(unsigned.signingPayload());
        return new ConfigDelta(from, to, mutations, sig.sign(), epoch, nonce);
    }

    private static HostileServerLimits longIdle() {
        HostileServerLimits d = HostileServerLimits.defaults();
        return new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks());
    }

    /** Waits a bounded time for {@code condition}, leaving the verdict to the caller's assertions. */
    private static void settle(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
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
