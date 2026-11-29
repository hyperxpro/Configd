package io.configd.edge.node;

import io.configd.common.Clock;
import io.configd.distribution.CommitNotification;
import io.configd.distribution.FanOutBuffer;
import io.configd.distribution.SnapshotReplaySource;
import io.configd.distribution.fanout.FanOutConfig;
import io.configd.distribution.fanout.SlowConsumerGovernor;
import io.configd.distribution.fanout.SlowConsumerPolicyConfig;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.observability.MetricsRegistry;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A real {@link EdgeNodeMain} against live {@link FanOutServer}s at topology epochs other than the initial one (RFC 06
 * F5-3). The edge reaches the servers through a relay, so one configured endpoint can be moved to another server, and a
 * connection dropped, without restarting the edge.
 *
 * <ul>
 *   <li>A fresh edge, whose first {@code SUBSCRIBE} names epoch 1 at cursor 0, hydrates from a server at epoch 2 and
 *       adopts the epoch the snapshot names; a positioned reconnect then names epoch 2 and resumes with {@code TAIL}
 *       instead of being refused {@code STALE_TOPOLOGY}.</li>
 *   <li>Moved mid-life to a server at epoch 3 whose store is at a lower version, the edge is refused
 *       {@code STALE_TOPOLOGY}, re-subscribes from 0, and replaces its view with the epoch-3 snapshot. Every view a
 *       reader sees meanwhile is a complete view of one epoch: the epoch-2 view until the cutover, epoch-3 views
 *       after it, never a mix, an empty view, or the epoch-2 view again.</li>
 * </ul>
 */
@Timeout(120)
class EdgeTopologyEpochProcessTest {

    private static final Duration DEADLINE = Duration.ofSeconds(45);
    private static final long T0 = 1_700_000_000_000L;

    @TempDir
    Path tempDir;

    private final List<AutoCloseable> closeables = new ArrayList<>();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    /** The cluster signing epoch: every server signs above every delta any server signed before. */
    private final AtomicLong signingEpoch = new AtomicLong();
    private KeyPair clusterKey;
    private ConfigSigner signer;
    private Relay relay;
    private EdgeNodeMain edge;

    @BeforeEach
    void setUp() throws Exception {
        clusterKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        signer = new ConfigSigner(clusterKey);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (edge != null) {
            edge.shutdown();
        }
        for (AutoCloseable c : closeables.reversed()) {
            c.close();
        }
    }

    @Test
    void aFreshEdgeHydratesAtEpochTwoAndAPositionedReconnectResumes() throws Exception {
        Node epoch2 = node(2);
        epoch2.put("app/a", "a1");
        epoch2.put("app/b", "b2");
        epoch2.put("app/a", "a3");
        relay = closing(new Relay(epoch2.port()));
        edge = startEdge("edge-epoch2");

        await("the edge hydrates from the epoch-2 snapshot and adopts its epoch",
                () -> edge.core().topologyEpoch() == 2L && edge.core().currentVersion() == 3L);
        assertEquals(EdgeFrame.Mode.SNAPSHOT_FIRST, edge.core().mode());
        assertEquals(0, edge.core().staleTopologyRefusals(), "a cursor-0 SUBSCRIBE is served at any epoch");
        assertEquals("a3", read("app/a"));

        epoch2.put("app/b", "b4");
        epoch2.put("app/c", "c5");
        await("the stream tails at epoch 2", () -> edge.core().currentVersion() == 5L);

        long reconnectsBefore = reconnects();
        relay.dropAll();
        await("the edge reconnected", () -> reconnects() > reconnectsBefore);
        epoch2.put("app/a", "a6");
        await("the positioned resume tails past the reconnect", () -> edge.core().currentVersion() == 6L);

        assertEquals(EdgeFrame.Mode.TAIL, edge.core().mode(), "a positioned SUBSCRIBE at epoch 2 resumes");
        assertEquals(0, edge.core().staleTopologyRefusals());
        assertEquals(1, edge.core().snapshotsApplied(), "the reconnect resumed; it did not re-hydrate");
        assertEquals(0, edge.core().gapsDetected());
        assertEquals("a6", read("app/a"));
        assertEquals("b4", read("app/b"));
    }

    @Test
    void anEpochChangeMidLifeReplacesTheViewAndNoReaderSeesAMixedOrRolledBackView() throws Exception {
        Node epoch2 = node(2);
        for (int i = 1; i <= 8; i++) {
            epoch2.put("app/a", "e2-a-" + i);
        }
        epoch2.put("app/a", "e2-a");
        epoch2.put("app/b", "e2-b");
        relay = closing(new Relay(epoch2.port()));
        edge = startEdge("edge-epoch-change");
        await("hydrated at epoch 2", () -> edge.core().topologyEpoch() == 2L
                && edge.core().currentVersion() == 10L);

        // The epoch-3 node restarted with its store at version 4, below the edge's epoch-2 cursor.
        Node epoch3 = node(3, 4L, Map.of("app/a", "e3-a", "app/c", "e3-c"));

        ViewObserver observer = new ViewObserver();
        Thread observing = Thread.ofPlatform().daemon().start(observer);
        await("the observer saw the epoch-2 view", () -> observer.sawEpoch2);

        relay.switchTo(epoch3.port());
        relay.dropAll();
        await("the edge adopts epoch 3 and its snapshot", () -> edge.core().topologyEpoch() == 3L
                && edge.core().currentVersion() == 4L);
        epoch3.put("app/c", "e3-c-5");
        await("the stream tails at epoch 3", () -> edge.core().currentVersion() == 5L);
        observer.stop = true;
        observing.join(10_000);

        assertTrue(observer.violations.isEmpty(), "views a reader must never see: " + observer.violations);
        assertTrue(observer.sawEpoch2 && observer.sawEpoch3, "the observer saw both epochs' views");
        assertTrue(edge.core().staleTopologyRefusals() >= 1, "the positioned epoch-2 SUBSCRIBE was refused");
        assertEquals(0, edge.core().backwardSnapshotsRefused(),
                "the epoch-3 snapshot at 4 is not a backward one against the epoch-2 cursor 10");
        assertEquals(2, edge.core().snapshotsApplied());
        assertEquals("e3-a", read("app/a"));
        assertEquals("e3-c-5", read("app/c"));
        assertEquals(404, get("app/b").statusCode(), "a key only the epoch-2 store held is gone");

        long reconnectsBefore = reconnects();
        relay.dropAll();
        await("the edge reconnected", () -> reconnects() > reconnectsBefore);
        epoch3.put("app/a", "e3-a-6");
        await("a positioned resume at epoch 3 tails", () -> edge.core().currentVersion() == 6L);
        assertEquals(EdgeFrame.Mode.TAIL, edge.core().mode());
        assertEquals(2, edge.core().snapshotsApplied());
    }

    /**
     * Reads the edge's served view (the store every HTTP read is answered from) and a key over HTTP, continuously, and
     * records any view that is not a complete view of one epoch, or that returns to epoch 2 after epoch 3 appeared.
     */
    private final class ViewObserver implements Runnable {
        final List<String> violations = new CopyOnWriteArrayList<>();
        volatile boolean sawEpoch2;
        volatile boolean sawEpoch3;
        volatile boolean stop;

        @Override
        public void run() {
            while (!stop) {
                ConfigSnapshot view = edge.core().snapshot();
                String kind = classify(view);
                switch (kind) {
                    case "E2" -> {
                        if (sawEpoch3) {
                            violations.add("the epoch-2 view returned after epoch 3: " + describe(view));
                        }
                        sawEpoch2 = true;
                    }
                    case "E3" -> sawEpoch3 = true;
                    default -> violations.add(kind + ": " + describe(view));
                }
                try {
                    HttpResponse<String> r = get("app/a");
                    String body = r.body();
                    if (r.statusCode() != 200) {
                        violations.add("GET app/a answered " + r.statusCode() + " " + body);
                    } else if (body.equals("e2-a")) {
                        if (sawEpoch3) {
                            violations.add("GET app/a served the epoch-2 value after epoch 3");
                        }
                    } else if (!body.startsWith("e3-a")) {
                        violations.add("GET app/a served " + body);
                    }
                } catch (RuntimeException e) {
                    violations.add("GET app/a failed: " + e);
                }
            }
        }

        private String classify(ConfigSnapshot view) {
            String a = value(view, "app/a");
            if (view.version() == 10L && "e2-a".equals(a) && "e2-b".equals(value(view, "app/b"))
                    && value(view, "app/c") == null && view.data().size() == 2) {
                return "E2";
            }
            String c = value(view, "app/c");
            if (view.version() >= 4L && a != null && a.startsWith("e3-a") && c != null && c.startsWith("e3-c")
                    && value(view, "app/b") == null && view.data().size() == 2) {
                return "E3";
            }
            return "NOT ONE EPOCH'S COMPLETE VIEW";
        }

        private String describe(ConfigSnapshot view) {
            return "version " + view.version() + " a=" + value(view, "app/a") + " b=" + value(view, "app/b")
                    + " c=" + value(view, "app/c") + " size=" + view.data().size();
        }
    }

    private static String value(ConfigSnapshot view, String key) {
        VersionedValue vv = view.data().get(key);
        return vv == null ? null : new String(vv.valueUnsafe(), StandardCharsets.UTF_8);
    }

    /** A serving node: one shard's ring and store behind a {@link FanOutServer} at a fixed topology epoch. */
    private final class Node {
        final FanOutBuffer buffer = new FanOutBuffer(10_000);
        final AtomicReference<ConfigSnapshot> state;
        final FanOutServer server;

        Node(long topologyEpoch, long version, Map<String, String> data) throws IOException {
            HamtMap<String, VersionedValue> m = HamtMap.empty();
            for (Map.Entry<String, String> e : data.entrySet()) {
                m = m.put(e.getKey(), new VersionedValue(e.getValue().getBytes(StandardCharsets.UTF_8), version, T0));
            }
            state = new AtomicReference<>(new ConfigSnapshot(m, version, T0));
            buffer.startAfter(version);
            RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(new MetricsRegistry());
            server = new FanOutServer(Map.of(0, buffer), Map.of(0, new SnapshotReplaySource(state::get)),
                    new int[]{0}, target -> new int[]{0}, topologyEpoch,
                    new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), null, FanOutConfig.defaults(),
                    FanOutServer.DEFAULT_TRANSPORT_QUEUE_FRAMES, FanOutServer.DEFAULT_MAX_SESSIONS,
                    new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), metrics), metrics,
                    Clock.system(), null, null, EdgeCertGate.OFF);
            server.start();
        }

        int port() {
            return server.localPort();
        }

        /** A leader-signed commit of {@code key = value} at the next seq of this node's store. */
        void put(String key, String value) throws Exception {
            long seq = state.get().version() + 1;
            long epoch = signingEpoch.incrementAndGet();
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            List<ConfigMutation> muts = List.of(new ConfigMutation.Put(key, bytes));
            byte[] nonce = ByteBuffer.allocate(8).putLong(epoch * 7919L).array();
            ConfigDelta unsigned = new ConfigDelta(seq - 1, seq, muts, null, epoch, nonce);
            ConfigDelta delta = new ConfigDelta(seq - 1, seq, muts, signer.sign(unsigned.signingPayload()), epoch,
                    nonce);
            state.set(new ConfigSnapshot(state.get().data().put(key, new VersionedValue(bytes, seq, T0 + seq)), seq,
                    T0 + seq));
            buffer.publish(new CommitNotification(seq, System.currentTimeMillis(), delta));
        }
    }

    private Node node(long topologyEpoch) throws IOException {
        return node(topologyEpoch, 0L, Map.of());
    }

    private Node node(long topologyEpoch, long version, Map<String, String> data) throws IOException {
        Node n = new Node(topologyEpoch, version, data);
        closeables.add(n.server::close);
        return n;
    }

    private <T extends AutoCloseable> T closing(T c) {
        closeables.add(c);
        return c;
    }

    private EdgeNodeMain startEdge(String id) throws IOException {
        Path verifyKey = tempDir.resolve(id + "-verify.der");
        Files.write(verifyKey, clusterKey.getPublic().getEncoded());
        EdgeNodeConfig cfg = new EdgeNodeConfig(id,
                List.of(InetSocketAddress.createUnresolved("127.0.0.1", relay.port())), 0,
                tempDir.resolve(id + "-data"), verifyKey, List.of(), null, null, null, 50L,
                EdgeNodeConfig.DEFAULT_HEARTBEAT_SILENCE_FACTOR, EdgeNodeConfig.DEFAULT_POISON_MAX_RETRIES);
        return EdgeNodeMain.start(cfg);
    }

    private long reconnects() {
        return edge.metricsRegistry().counter("edge.reconnects").get();
    }

    private String read(String key) {
        HttpResponse<String> r = get(key);
        assertEquals(200, r.statusCode(), "GET " + key + ": " + r.body());
        return r.body();
    }

    private HttpResponse<String> get(String key) {
        try {
            return http.send(HttpRequest.newBuilder()
                            .uri(URI.create("http://127.0.0.1:" + edge.apiPort() + "/v1/config/" + key))
                            .timeout(Duration.ofSeconds(10)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new RuntimeException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
    }

    private void await(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + DEADLINE.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(5);
        }
        fail("not reached within " + DEADLINE + ": " + what + " (epoch " + edge.core().topologyEpoch()
                + ", version " + edge.core().currentVersion() + ", STALE_TOPOLOGY refusals "
                + edge.core().staleTopologyRefusals() + ")");
    }

    /**
     * A TCP relay: the edge's one configured endpoint. New connections go to the current backend; {@link #dropAll}
     * closes every relayed connection, so the edge reconnects to whichever backend is current.
     */
    private static final class Relay implements AutoCloseable {
        private final ServerSocket listener;
        private final Set<Socket> live = ConcurrentHashMap.newKeySet();
        private volatile int backendPort;

        Relay(int backendPort) throws IOException {
            this.backendPort = backendPort;
            this.listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            Thread.ofVirtual().start(this::acceptLoop);
        }

        int port() {
            return listener.getLocalPort();
        }

        void switchTo(int port) {
            backendPort = port;
        }

        void dropAll() {
            live.forEach(Relay::closeQuietly);
        }

        private void acceptLoop() {
            while (!listener.isClosed()) {
                Socket client;
                try {
                    client = listener.accept();
                } catch (IOException e) {
                    return;
                }
                try {
                    Socket upstream = new Socket(InetAddress.getLoopbackAddress(), backendPort);
                    live.add(client);
                    live.add(upstream);
                    pump(client, upstream);
                    pump(upstream, client);
                } catch (IOException e) {
                    closeQuietly(client);
                }
            }
        }

        private void pump(Socket from, Socket to) {
            Thread.ofVirtual().start(() -> {
                try (InputStream in = from.getInputStream(); OutputStream out = to.getOutputStream()) {
                    in.transferTo(out);
                } catch (IOException ignored) {
                    // either side closed
                } finally {
                    closeQuietly(from);
                    closeQuietly(to);
                    live.remove(from);
                    live.remove(to);
                }
            });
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
            dropAll();
        }
    }
}
