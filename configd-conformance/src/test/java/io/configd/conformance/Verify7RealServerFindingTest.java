package io.configd.conformance;

import io.configd.client.ConfigdClientConfig;
import io.configd.client.CredentialSource;
import io.configd.client.HostileServerLimits;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.RetryPolicy;
import io.configd.client.edge.ConfigChange;
import io.configd.client.edge.ConfigdEdgeClient;
import io.configd.client.edge.SubscribeOptions;
import io.configd.client.edge.Subscription;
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
import java.util.HashMap;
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
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Verification round 7: the client-side findings V7-1 and V7-6 reproduced end to end against a live
 * {@link FanOutServer} (the production transport, {@code FanOutConnectionDriver} and its per-shard cores), so neither
 * depends on a scripted server's answer.
 *
 * <ul>
 *   <li><b>V7-1 (HIGH, CONFIRMED)</b> {@link #sharedWatchesKeepADeleteMadeWhileTheirConnectionWasDown}: RFC 02 W6-1
 *       (no silent gap; report a position only once its events were handed over), W3-4a (a created watch is never
 *       re-sent as from-now). Two from-now watches share one connection through a TCP pass-through; both receive
 *       {@code /a/k}. The pass-through drops the connection; while the client reconnects the node deletes
 *       {@code /a/k}; the client re-creates both watches from-now with no base, and the node, answering a from-now
 *       create TAIL at its latest, never sends the delete. Both applications keep {@code /a/k} for good. See
 *       {@code Verify7SharedWatchReconnectFindingTest} for the clause text and fix direction.</li>
 *   <li><b>V7-6 (HIGH, CONFIRMED)</b> {@link #aSubscriptionBaseAfterAnEpochChangeRemovesAKeyFromTheOldEpoch}:
 *       RFC 06 F6-6b and F5-3. A node at topology epoch 2 serves a restarted full-store subscription whose cursor
 *       and application state are from epoch 1 at version 40; its snapshot at version 3 names epoch 2, the
 *       subscription adopts it, and the stream's {@code BASE @3} cannot remove {@code /k @40}, which epoch 2 does
 *       not hold. See {@code Verify7SubscriptionEpochBaseFindingTest}.</li>
 * </ul>
 *
 * <p><b>Fixed.</b> V7-1: a shared watch asks for its bases again on every reconnect (RFC 02 W8-6a). V7-6: every
 * {@link ConfigChange} carries its topology epoch, and RFC 06 F6-6b states the base rule with it; the modelled
 * application below applies that documented rule (it records each key's epoch with its version).
 */
@Timeout(120)
class Verify7RealServerFindingTest {

    private static final long T0 = 1_700_000_000_000L;
    private static final String TOKEN = "example-verify7-shared-token";
    /** The principal holds the root grant: every watch, and the whole-store READ a legacy SUBSCRIBE needs. */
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

    private final List<FanOutServer> servers = new ArrayList<>();
    private PassThrough proxy;

    @AfterEach
    void stop() throws IOException {
        if (proxy != null) {
            proxy.close();
        }
        servers.forEach(FanOutServer::close);
    }

    @Test
    void sharedWatchesKeepADeleteMadeWhileTheirConnectionWasDown() throws Exception {
        Node node = new Node(1, WatchCursor.INITIAL_TOPOLOGY_EPOCH, false);
        proxy = new PassThrough(node.server.localPort());
        try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(proxy.port(), node.key, null))) {
            Watch host = client.watch(WatchTarget.prefix("/a/"), WatchOptions.defaults());
            List<WatchEvent> hostEvents = collect(host);
            host.awaitCreated(Duration.ofSeconds(10));
            Watch sibling = client.watch(WatchTarget.prefix("/a/"), WatchOptions.defaults().shareConnectionOf(host));
            List<WatchEvent> siblingEvents = collect(sibling);
            sibling.awaitCreated(Duration.ofSeconds(10));
            Thread.sleep(200);
            node.put(0, "/a/k", "1");
            await("both watches hold /a/k", () -> apply(hostEvents).containsKey("/a/k")
                    && apply(siblingEvents).containsKey("/a/k"));

            proxy.pause(); // the next connection attempt waits until the delete has committed
            proxy.dropAll();
            Thread.sleep(300);
            node.delete(0, "/a/k");
            proxy.resume();
            await("the client reconnected", () -> proxy.accepted() >= 2);
            Thread.sleep(500);
            node.put(0, "/a/j", "3");
            await("both re-created watches stream again", () -> apply(hostEvents).containsKey("/a/j")
                    && apply(siblingEvents).containsKey("/a/j"));

            assertEquals(Map.of("/a/j", "3"), apply(hostEvents), "the host watch on a shared connection never got the"
                    + " DELETE /a/k committed while its connection was down; events " + hostEvents);
            assertEquals(Map.of("/a/j", "3"), apply(siblingEvents), "the sibling watch never got the DELETE; events "
                    + siblingEvents);
        }
    }

    @Test
    void aSubscriptionBaseAfterAnEpochChangeRemovesAKeyFromTheOldEpoch() throws Exception {
        Node node = new Node(1, 2L, true); // a node that resharded to topology epoch 2
        node.put(0, "/x", "x1");
        node.put(0, "/y", "y2");
        node.put(0, "/j", "w");
        node.delete(0, "/x");
        node.delete(0, "/y"); // epoch 2 is at version 5 and holds only /j
        InMemoryCursorStore cursors = new InMemoryCursorStore();
        cursors.save("sub:full", WatchCursor.of(1L, 0, 40L)); // persisted from epoch 1 before the restart
        Map<String, String> value = new TreeMap<>(Map.of("/k", "v"));
        Map<String, Long> version = new HashMap<>(Map.of("/k", 40L)); // the application's durable state
        Map<String, Long> epochOf = new HashMap<>(Map.of("/k", 1L));
        try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(node.server.localPort(), node.key, cursors))) {
            Subscription sub = client.subscribeFullStore(SubscribeOptions.defaults());
            sub.subscribe(new Flow.Subscriber<>() {
                @Override
                public void onSubscribe(Flow.Subscription s) {
                    s.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(ConfigChange c) {
                    synchronized (value) {
                        if (c.isBase()) {
                            // The documented rule: a base at (e, s) drops every key from an older epoch, or from e
                            // below s.
                            value.keySet().removeIf(k -> c.comparePosition(epochOf.getOrDefault(k, 1L),
                                    version.getOrDefault(k, 0L)) > 0);
                            version.keySet().retainAll(value.keySet());
                            epochOf.keySet().retainAll(value.keySet());
                        } else if (c.isDelete()) {
                            value.remove(c.key());
                            version.remove(c.key());
                            epochOf.remove(c.key());
                        } else {
                            value.put(c.key(), new String(c.value(), StandardCharsets.UTF_8));
                            version.put(c.key(), c.version());
                            epochOf.put(c.key(), c.topologyEpoch());
                        }
                    }
                }

                @Override
                public void onError(Throwable t) {
                }

                @Override
                public void onComplete() {
                }
            });
            sub.awaitHydrated(Duration.ofSeconds(20));
            await("the subscription adopted epoch 2", () -> sub.topologyEpoch() == 2L);
            Thread.sleep(200);
            synchronized (value) {
                assertEquals(Map.of("/j", "w"), value, "after the base of epoch 2 at version " + sub.cursor()
                        + " the application, applying the documented rule, still holds /k from epoch 1");
            }
        }
    }

    // ---------------------------------------------------------------------------------------------------

    /** A serving node with {@code n} shards at {@code topologyEpoch}; {@code legacy} admits a whole-store SUBSCRIBE. */
    private final class Node {
        final KeyPair key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        final ConfigSigner signer = new ConfigSigner(key);
        final FanOutBuffer[] buffers;
        final List<AtomicReference<ConfigSnapshot>> state = new ArrayList<>();
        final long[] seq;
        final FanOutServer server;

        Node(int n, long topologyEpoch, boolean legacy) throws Exception {
            buffers = new FanOutBuffer[n];
            seq = new long[n];
            Map<Integer, CommitNotificationSource> sources = new HashMap<>();
            Map<Integer, ReplaySource> replays = new HashMap<>();
            int[] gids = new int[n];
            for (int g = 0; g < n; g++) {
                buffers[g] = new FanOutBuffer(10_000);
                AtomicReference<ConfigSnapshot> s = new AtomicReference<>(ConfigSnapshot.EMPTY);
                state.add(s);
                sources.put(g, buffers[g]);
                replays.put(g, new SnapshotReplaySource(s::get));
                gids[g] = g;
            }
            RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(new MetricsRegistry());
            int[] all = gids.clone();
            ShardResolver everyShard = t -> all.clone();
            FanOutConfig cfg = FanOutConfig.defaults();
            server = new FanOutServer(sources, replays, gids, everyShard, topologyEpoch,
                    new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), null,
                    legacy ? cfg.withAllowPartialShardView(true) : cfg, FanOutServer.DEFAULT_TRANSPORT_QUEUE_FRAMES,
                    FanOutServer.DEFAULT_MAX_SESSIONS,
                    new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), metrics), metrics, Clock.system(),
                    ROOT_GRANT, new EdgeAuthConfig(bearerChain(), 16_384, 8_192, Duration.ofHours(1).toMillis()),
                    EdgeCertGate.OFF).withChainSigner(signer);
            server.start();
            servers.add(server);
        }

        void put(int gid, String k, String v) throws Exception {
            byte[] bytes = v.getBytes(StandardCharsets.UTF_8);
            long s = seq[gid] + 1;
            commit(gid, List.of(new ConfigMutation.Put(k, bytes)),
                    state.get(gid).get().data().put(k, new VersionedValue(bytes, s, T0)));
        }

        void delete(int gid, String k) throws Exception {
            commit(gid, List.of(new ConfigMutation.Delete(k)), state.get(gid).get().data().remove(k));
        }

        private synchronized void commit(int gid, List<ConfigMutation> muts, HamtMap<String, VersionedValue> data)
                throws Exception {
            long s = ++seq[gid];
            byte[] nonce = ByteBuffer.allocate(8).putLong(gid * 1_000_003L + s * 7919L).array();
            ConfigDelta unsigned = new ConfigDelta(s - 1, s, muts, null, s, nonce);
            ConfigDelta delta = new ConfigDelta(s - 1, s, muts, signer.sign(unsigned.signingPayload()), s, nonce);
            state.get(gid).set(new ConfigSnapshot(data, s, T0));
            buffers[gid].publish(new CommitNotification(s, T0 + s, delta));
        }
    }

    /** A byte pass-through that can drop every connection and hold new ones back for a while. */
    private static final class PassThrough implements AutoCloseable {
        private final ServerSocket listener;
        private final List<Socket> live = new CopyOnWriteArrayList<>();
        private final int upstream;
        private final Object gate = new Object();
        private volatile boolean paused;
        private volatile int accepted;

        PassThrough(int upstream) throws IOException {
            this.upstream = upstream;
            this.listener = new ServerSocket(0, 16, InetAddress.getLoopbackAddress());
            Thread.ofVirtual().start(() -> {
                while (true) {
                    try {
                        Socket client = listener.accept();
                        synchronized (gate) {
                            while (paused) {
                                gate.wait();
                            }
                        }
                        Socket server = new Socket(InetAddress.getLoopbackAddress(), this.upstream);
                        live.add(client);
                        live.add(server);
                        accepted++;
                        Thread.ofVirtual().start(() -> pump(client, server));
                        Thread.ofVirtual().start(() -> pump(server, client));
                    } catch (IOException | InterruptedException closed) {
                        return;
                    }
                }
            });
        }

        int port() {
            return listener.getLocalPort();
        }

        int accepted() {
            return accepted;
        }

        void pause() {
            paused = true;
        }

        void resume() {
            synchronized (gate) {
                paused = false;
                gate.notifyAll();
            }
        }

        void dropAll() {
            for (Socket s : live) {
                closeQuietly(s);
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
                closeQuietly(to);
            }
        }

        private static void closeQuietly(Socket s) {
            try {
                s.close();
            } catch (IOException ignored) {
                // closing
            }
        }

        @Override
        public void close() throws IOException {
            resume();
            listener.close();
            dropAll();
        }
    }

    private static ConfigdClientConfig config(int port, KeyPair key, InMemoryCursorStore cursors) {
        HostileServerLimits d = HostileServerLimits.defaults();
        return ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", port)
                .allowPlaintext(true)
                .verifyWith(key.getPublic())
                .credentialSource(CredentialSource.staticBearer(TOKEN))
                .cursorStore(cursors == null ? new InMemoryCursorStore() : cursors)
                .retryPolicy(new RetryPolicy(Duration.ofMillis(10), Duration.ofMillis(100), 50))
                .limits(new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                        30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks()))
                .build();
    }

    private static AuthenticatorChain bearerChain() {
        Map<String, String> m = Map.of("configd.auth.bearer.token", TOKEN,
                "configd.auth.bearer.principal", "edge-verify7-svc");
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

    /** The documented apply rule: per gid, a BASE replaces what the application holds from that gid. */
    private static Map<String, String> apply(List<WatchEvent> events) {
        Map<Integer, Map<String, String>> byShard = new TreeMap<>();
        for (WatchEvent e : events) {
            Map<String, String> st = byShard.computeIfAbsent(e.gid(), g -> new TreeMap<>());
            if (e.isBase()) {
                st.clear();
            }
            for (ConfigChange c : e.changes()) {
                if (c.isDelete()) {
                    st.remove(c.key());
                } else {
                    st.put(c.key(), new String(c.value(), StandardCharsets.UTF_8));
                }
            }
        }
        Map<String, String> all = new TreeMap<>();
        byShard.values().forEach(all::putAll);
        return all;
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
