package io.configd.conformance;

import io.configd.client.ConfigdClientConfig;
import io.configd.client.CredentialSource;
import io.configd.client.HostileServerLimits;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.RetryPolicy;
import io.configd.client.edge.ConfigChange;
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
import io.configd.store.HamtMap;
import io.configd.store.VersionedValue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.InputStream;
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
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Verification round 6, property 3 against live {@link FanOutServer}s: a serving node at topology epoch 1 is replaced
 * (a restart with a different, resharded descriptor) by one at epoch 2 behind the same address, with a key deleted
 * across the change. A trusted-edge and a full_chain_verify watch both follow the STALE_TOPOLOGY refusal, re-hydrate
 * at epoch 2, and the application ends holding exactly the new node's state, with Watch.cursor() at epoch 2.
 *
 * <p>The restarted node's ring holds its post-boot commit, so these tests isolate the epoch change from a restart
 * over an empty ring, which {@code RealServerRestartAndTopologyTest} covers.
 */
@Timeout(120)
class Verify6RealServerTopologyTest {

    private static final long T0 = 1_700_000_000_000L;
    private static final String TOKEN = "example-verify6-topology";
    private static final ShardResolver SINGLE_SHARD = t -> new int[]{0};
    private static final WatchAuthorizer ROOT_GRANT = (principal, roles, target) -> true;

    private final List<FanOutServer> servers = new ArrayList<>();
    private Proxy proxy;

    @AfterEach
    void stop() throws IOException {
        if (proxy != null) {
            proxy.close();
        }
        servers.forEach(FanOutServer::close);
    }

    @Tag("clause:W8-4d")
    @Test
    void aTrustedEdgeWatchReHydratesAcrossARestartIntoTopologyEpochTwo() throws Exception {
        assertReHydratesAtEpochTwo(WatchTarget.prefix("/app/"));
    }

    @Tag("clause:W8-4d")
    @Test
    void aFullChainVerifyWatchReHydratesAcrossARestartIntoTopologyEpochTwo() throws Exception {
        assertReHydratesAtEpochTwo(WatchTarget.prefix("/app/").with(WatchTarget.Flag.FULL_CHAIN_VERIFY));
    }

    private void assertReHydratesAtEpochTwo(WatchTarget target) throws Exception {
        KeyPair key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        ConfigSigner signer = new ConfigSigner(key);
        Node one = new Node(signer, 1L);
        proxy = new Proxy(one.server.localPort());
        InMemoryCursorStore cursors = new InMemoryCursorStore();
        try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(proxy.port(), key, cursors))) {
            Watch watch = client.watch(target, WatchOptions.defaults().persistUnder("w"));
            List<WatchEvent> events = collect(watch);
            watch.awaitCreated(Duration.ofSeconds(10));
            Thread.sleep(300);
            one.put(1, "/app/a", "a1");
            one.put(2, "/app/b", "b2");
            await("the epoch-1 commits reached the application", () -> apply(events).size() == 2);

            // The node restarts with a resharded descriptor (epoch 2); /app/b was deleted at 3, which its ring holds.
            Node two = new Node(signer, 2L);
            two.state.set(one.state.get());
            two.delete(3, "/app/b");
            proxy.switchTo(two.server.localPort());
            await("re-hydrated at epoch 2", () -> watch.cursor().topologyEpoch() == 2L
                    && component(watch.cursor()) == 3L || watch.terminalFuture().isDone());
            assertTrue(!watch.terminalFuture().isDone(), "the watch ended across the topology change");
            assertEquals(Map.of("/app/a", "a1"), apply(events), "after the topology change the application holds "
                    + apply(events) + "; events " + events);
            assertEquals(2L, cursors.load("w").orElseThrow().topologyEpoch(), "persisted at epoch 2");
            two.put(4, "/app/c", "c4");
            await("an epoch-2 commit streams", () -> apply(events).containsKey("/app/c"));
        }
    }

    // ---------------------------------------------------------------------------------------------------

    private final class Node {
        final FanOutBuffer buffer = new FanOutBuffer(10_000);
        final AtomicReference<ConfigSnapshot> state = new AtomicReference<>(ConfigSnapshot.EMPTY);
        final ConfigSigner signer;
        final FanOutServer server;

        Node(ConfigSigner signer, long topologyEpoch) throws Exception {
            this.signer = signer;
            RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(new MetricsRegistry());
            server = new FanOutServer(Map.of(0, buffer), Map.of(0, new SnapshotReplaySource(state::get)),
                    new int[]{0}, SINGLE_SHARD, topologyEpoch,
                    new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), null, FanOutConfig.defaults(),
                    FanOutServer.DEFAULT_TRANSPORT_QUEUE_FRAMES, FanOutServer.DEFAULT_MAX_SESSIONS,
                    new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), metrics), metrics, Clock.system(),
                    ROOT_GRANT, new EdgeAuthConfig(bearerChain(), 16_384, 8_192, Duration.ofHours(1).toMillis()),
                    EdgeCertGate.OFF).withChainSigner(signer);
            server.start();
            servers.add(server);
        }

        void put(long seq, String key, String value) throws Exception {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            commit(seq, List.of(new ConfigMutation.Put(key, bytes)),
                    state.get().data().put(key, new VersionedValue(bytes, seq, T0)));
        }

        void delete(long seq, String key) throws Exception {
            commit(seq, List.of(new ConfigMutation.Delete(key)), state.get().data().remove(key));
        }

        private void commit(long seq, List<ConfigMutation> muts, HamtMap<String, VersionedValue> data)
                throws Exception {
            byte[] nonce = ByteBuffer.allocate(8).putLong(seq * 7919L).array();
            ConfigDelta unsigned = new ConfigDelta(seq - 1, seq, muts, null, seq, nonce);
            ConfigDelta delta = new ConfigDelta(seq - 1, seq, muts, signer.sign(unsigned.signingPayload()), seq,
                    nonce);
            state.set(new ConfigSnapshot(data, seq, T0));
            buffer.publish(new CommitNotification(seq, T0 + seq, delta));
        }
    }

    /** A TCP proxy whose upstream can be switched; switching resets every proxied connection. */
    private static final class Proxy implements AutoCloseable {
        private final ServerSocket listener;
        private final List<Socket> live = new CopyOnWriteArrayList<>();
        private volatile int upstream;

        Proxy(int upstream) throws IOException {
            this.upstream = upstream;
            this.listener = new ServerSocket(0, 16, InetAddress.getLoopbackAddress());
            Thread.ofVirtual().start(() -> {
                while (true) {
                    try {
                        Socket client = listener.accept();
                        Socket server;
                        try {
                            server = new Socket(InetAddress.getLoopbackAddress(), this.upstream);
                        } catch (IOException refused) {
                            client.close();
                            continue;
                        }
                        live.add(client);
                        live.add(server);
                        Thread.ofVirtual().start(() -> pump(client, server));
                        Thread.ofVirtual().start(() -> pump(server, client));
                    } catch (IOException closed) {
                        return;
                    }
                }
            });
        }

        int port() {
            return listener.getLocalPort();
        }

        void switchTo(int port) throws IOException {
            upstream = port;
            for (Socket s : live) {
                s.close();
            }
            live.clear();
        }

        private static void pump(Socket from, Socket to) {
            byte[] buf = new byte[16_384];
            try (InputStream in = from.getInputStream(); OutputStream out = to.getOutputStream()) {
                int n;
                while ((n = in.read(buf)) >= 0) {
                    out.write(buf, 0, n);
                    out.flush();
                }
            } catch (IOException ended) {
                // either side closed
            } finally {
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
            for (Socket s : live) {
                s.close();
            }
        }
    }

    private static ConfigdClientConfig config(int port, KeyPair key, InMemoryCursorStore cursors) {
        HostileServerLimits d = HostileServerLimits.defaults();
        return ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", port)
                .allowPlaintext(true)
                .verifyWith(key.getPublic())
                .credentialSource(CredentialSource.staticBearer(TOKEN))
                .cursorStore(cursors)
                .retryPolicy(new RetryPolicy(Duration.ofMillis(10), Duration.ofMillis(100), 20))
                .fullChainMaxStaleness(Duration.ofSeconds(30))
                .limits(new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                        30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks()))
                .build();
    }

    private static AuthenticatorChain bearerChain() {
        Map<String, String> m = Map.of("configd.auth.bearer.token", TOKEN,
                "configd.auth.bearer.principal", "edge-verify6-svc");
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

    private static List<WatchEvent> collect(Watch watch) {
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

    private static Map<String, String> apply(List<WatchEvent> events) {
        Map<String, String> app = new TreeMap<>();
        for (WatchEvent e : events) {
            if (e.isBase()) {
                app.clear(); // one shard
            }
            for (ConfigChange c : e.changes()) {
                if (c.isDelete()) {
                    app.remove(c.key());
                } else {
                    app.put(c.key(), new String(c.value(), StandardCharsets.UTF_8));
                }
            }
        }
        return app;
    }

    private static long component(WatchCursor c) {
        return c.components().stream().filter(x -> x.gid() == 0).mapToLong(WatchCursor.Component::s)
                .findFirst().orElse(-1L);
    }

    private static void await(String description, BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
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
