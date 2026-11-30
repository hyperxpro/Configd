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
import io.configd.distribution.CommitNotificationSource;
import io.configd.distribution.FanOutBuffer;
import io.configd.distribution.ReplaySource;
import io.configd.distribution.SnapshotReplaySource;
import io.configd.distribution.fanout.FanOutConfig;
import io.configd.distribution.fanout.ShardResolver;
import io.configd.distribution.fanout.SlowConsumerGovernor;
import io.configd.distribution.fanout.SlowConsumerPolicyConfig;
import io.configd.distribution.fanout.WatchAuthorizer;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A watch gets its base on a live two-shard {@link FanOutServer} whatever connection it rides (W5-10, W5-10a,
 * W8-6a). A trusted-edge watch that joins a connection another watch already positioned, asking for the existing
 * state, is sent a base of every shard; one that its client re-bootstraps on that shared connection after a gap is
 * sent a base again, so a delete that fell inside the gap leaves the application. A full_chain_verify watch never
 * shares a connection, so its re-bootstrap after the same gap opens a connection of its own, whose signed base
 * removes the key too.
 *
 * <p>A frame-aware proxy between client and server can hold the server's frames and put a frame of its own ahead
 * of them: that is how the gap is made (a {@code WATCH_CANCELED(GAP_UNRECOVERABLE)} for the watch, ahead of the
 * delete's event, which the client then discards because it belongs to the watch_id it left).
 */
@Timeout(120)
class RealServerSharedDrainBaseTest {

    private static final long T0 = 1_700_000_000_000L;
    private static final String TOKEN = "s3cr3t-shared-token";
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

    @Tag("clause:W5-10")
    @Test
    void aTrustedWatchJoiningAPositionedConnectionGetsTheExistingStateOfEveryShard() throws Exception {
        Node node = new Node();
        proxy = new Proxy(node.server.localPort());
        try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(proxy.port(), node.key))) {
            Watch host = client.watch(WatchTarget.prefix("/a/"), WatchOptions.defaults());
            host.awaitCreated(Duration.ofSeconds(10));
            Thread.sleep(200);
            node.put(0, "/b/x", "x1");
            node.put(1, "/b/y", "y1");
            node.put(0, "/a/h", "h1");
            List<WatchEvent> hostEvents = collect(host);
            await("the host drained the commits", () -> apply(hostEvents).containsKey("/a/h"));

            Watch late = client.watch(WatchTarget.prefix("/b/").with(WatchTarget.Flag.WITH_INITIAL_SNAPSHOT),
                    WatchOptions.defaults().shareConnectionOf(host));
            List<WatchEvent> events = collect(late);
            late.awaitCreated(Duration.ofSeconds(10));
            await("the late watch holds the existing state of both shards",
                    () -> apply(events).equals(Map.of("/b/x", "x1", "/b/y", "y1")), () -> "events " + events);
            node.put(0, "/b/x", "x3");
            await("and streams on from it", () -> apply(events).equals(Map.of("/b/x", "x3", "/b/y", "y1")),
                    () -> "events " + events);
        }
    }

    @Tag("clause:W5-10a")
    @Test
    void aTrustedWatchReBootstrappedOnItsSharedConnectionAfterAGapLosesNoDelete() throws Exception {
        Node node = new Node();
        proxy = new Proxy(node.server.localPort());
        try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(proxy.port(), node.key))) {
            Watch host = client.watch(WatchTarget.prefix("/a/"), WatchOptions.defaults());
            host.awaitCreated(Duration.ofSeconds(10));
            Watch shared = client.watch(WatchTarget.prefix("/b/"), WatchOptions.defaults().shareConnectionOf(host));
            List<WatchEvent> events = collect(shared);
            shared.awaitCreated(Duration.ofSeconds(10));
            Thread.sleep(200);
            node.put(0, "/b/x", "x1");
            node.put(1, "/b/y", "y1");
            await("the shared watch holds both keys", () -> apply(events).size() == 2, () -> "events " + events);

            gapAcross(shared.watchId(), () -> node.delete(0, "/b/x"));
            await("the delete inside the gap reached the application",
                    () -> apply(events).equals(Map.of("/b/y", "y1")), () -> "events " + events);
            assertFalse(shared.terminalFuture().isDone(), "the watch lives on");
            node.put(1, "/b/z", "z2");
            await("and streams on", () -> apply(events).equals(Map.of("/b/y", "y1", "/b/z", "z2")),
                    () -> "events " + events);
        }
    }

    @Tag("clause:W8-4a")
    @Test
    void aFullChainVerifyWatchReBootstrappedAfterAGapLosesNoDelete() throws Exception {
        Node node = new Node();
        proxy = new Proxy(node.server.localPort());
        try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(proxy.port(), node.key))) {
            Watch watch = client.watch(WatchTarget.prefix("/b/").with(WatchTarget.Flag.FULL_CHAIN_VERIFY),
                    WatchOptions.defaults());
            List<WatchEvent> events = collect(watch);
            watch.awaitCreated(Duration.ofSeconds(10));
            Thread.sleep(200);
            node.put(0, "/b/x", "x1");
            node.put(1, "/b/y", "y1");
            await("the watch holds both keys", () -> apply(events).size() == 2, () -> "events " + events);

            gapAcross(watch.watchId(), () -> node.delete(0, "/b/x"));
            await("the delete inside the gap reached the application",
                    () -> apply(events).equals(Map.of("/b/y", "y1")), () -> "events " + events);
            assertFalse(watch.terminalFuture().isDone(), "the watch lives on");
        }
    }

    /** Holds the server's frames, commits, then puts a GAP for {@code watchId} ahead of what was held. */
    private void gapAcross(long watchId, ThrowingRunnable commit) throws Exception {
        proxy.hold();
        commit.run();
        Thread.sleep(300); // the server has sent the commit's frame by now; the proxy holds it
        proxy.release(EdgeFrameCodec.encode(new EdgeFrame.WatchCanceled(watchId, ErrorCode.GAP_UNRECOVERABLE, null,
                "gap"), EdgeFrameCodec.EDGE_WIRE_VERSION_V2));
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    // ---------------------------------------------------------------------------------------------------

    /** A two-shard serving node: a key /x/... with x = a or b lives on the shard the test names. */
    private final class Node {
        final KeyPair key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        final ConfigSigner signer = new ConfigSigner(key);
        final FanOutBuffer[] buffers = {new FanOutBuffer(10_000), new FanOutBuffer(10_000)};
        final List<AtomicReference<ConfigSnapshot>> state = List.of(new AtomicReference<>(ConfigSnapshot.EMPTY),
                new AtomicReference<>(ConfigSnapshot.EMPTY));
        final long[] seq = new long[2];
        final FanOutServer server;

        Node() throws Exception {
            RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(new MetricsRegistry());
            Map<Integer, CommitNotificationSource> sources = Map.of(0, buffers[0], 1, buffers[1]);
            Map<Integer, ReplaySource> replays = Map.of(0, new SnapshotReplaySource(state.get(0)::get),
                    1, new SnapshotReplaySource(state.get(1)::get));
            ShardResolver everyShard = t -> new int[]{0, 1};
            server = new FanOutServer(sources, replays, new int[]{0, 1}, everyShard,
                    WatchCursor.INITIAL_TOPOLOGY_EPOCH, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0),
                    null, FanOutConfig.defaults(), FanOutServer.DEFAULT_TRANSPORT_QUEUE_FRAMES,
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

    /**
     * A TCP proxy that forwards whole frames from the server, so it can hold them and put a frame of its own ahead.
     * Only the newest connection is held.
     */
    private static final class Proxy implements AutoCloseable {
        private final ServerSocket listener;
        private final List<Socket> live = new CopyOnWriteArrayList<>();
        private final int upstream;
        private volatile Downstream newest;

        Proxy(int upstream) throws IOException {
            this.upstream = upstream;
            this.listener = new ServerSocket(0, 16, InetAddress.getLoopbackAddress());
            Thread.ofVirtual().start(() -> {
                while (true) {
                    try {
                        Socket client = listener.accept();
                        Socket server = new Socket(InetAddress.getLoopbackAddress(), this.upstream);
                        live.add(client);
                        live.add(server);
                        Downstream down = new Downstream(client.getOutputStream());
                        newest = down;
                        Thread.ofVirtual().start(() -> pumpBytes(client, server));
                        Thread.ofVirtual().start(() -> pumpFrames(server, down, client));
                    } catch (IOException closed) {
                        return;
                    }
                }
            });
        }

        int port() {
            return listener.getLocalPort();
        }

        void hold() {
            newest.hold();
        }

        void release(byte[] first) throws IOException {
            newest.release(first);
        }

        private static void pumpBytes(Socket from, Socket to) {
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

        private static void pumpFrames(Socket from, Downstream down, Socket to) {
            try (DataInputStream in = new DataInputStream(from.getInputStream())) {
                byte[] header = new byte[4];
                while (true) {
                    in.readFully(header);
                    byte[] frame = new byte[EdgeFrameCodec.peekLength(header)];
                    System.arraycopy(header, 0, frame, 0, 4);
                    in.readFully(frame, 4, frame.length - 4);
                    down.forward(frame);
                }
            } catch (IOException | RuntimeException ended) {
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
            listener.close();
            for (Socket s : live) {
                s.close();
            }
        }
    }

    /** The client side of one proxied connection: whole frames, forwarded at once or held. */
    private static final class Downstream {
        private final OutputStream out;
        private final List<byte[]> held = new ArrayList<>();
        private boolean holding;

        Downstream(OutputStream out) {
            this.out = out;
        }

        synchronized void forward(byte[] frame) throws IOException {
            if (holding) {
                held.add(frame);
                return;
            }
            out.write(frame);
            out.flush();
        }

        synchronized void hold() {
            holding = true;
        }

        synchronized void release(byte[] first) throws IOException {
            out.write(first);
            try {
                for (byte[] f : held) {
                    out.write(f);
                }
                out.flush();
            } catch (IOException closedOnTheGap) {
                // A full_chain_verify watch's client can read the GAP and close this connection (to re-bootstrap
                // on one of its own) before the held frames are written; they belonged to the watch it left.
            }
            held.clear();
            holding = false;
        }
    }

    private static ConfigdClientConfig config(int port, KeyPair key) {
        HostileServerLimits d = HostileServerLimits.defaults();
        return ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", port)
                .allowPlaintext(true)
                .verifyWith(key.getPublic())
                .credentialSource(CredentialSource.staticBearer(TOKEN))
                .cursorStore(new InMemoryCursorStore())
                .retryPolicy(new RetryPolicy(Duration.ofMillis(10), Duration.ofMillis(100), 20))
                .fullChainMaxStaleness(Duration.ofSeconds(30))
                .limits(new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                        30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks()))
                .build();
    }

    private static AuthenticatorChain bearerChain() {
        Map<String, String> m = Map.of("configd.auth.bearer.token", TOKEN,
                "configd.auth.bearer.principal", "edge-shared-svc");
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
        await(description, condition, () -> "");
    }

    private static void await(String description, BooleanSupplier condition,
                              java.util.function.Supplier<String> detail) {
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
        fail("timed out awaiting: " + description + " " + detail.get());
    }
}
