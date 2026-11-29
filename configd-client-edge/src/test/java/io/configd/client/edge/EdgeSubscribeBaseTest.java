package io.configd.client.edge;

import io.configd.client.ConfigdClientConfig;
import io.configd.client.HostileServerLimits;
import io.configd.client.RetryPolicy;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigMutation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A subscription that re-hydrates from a snapshot hands it to the stream as a base (RFC 06 F6-6b): an application
 * that keeps only what the stream tells it ends up holding exactly {@link Subscription#view()}, including when keys
 * disappeared while the client was behind, disconnected, or not running.
 */
@Timeout(60)
class EdgeSubscribeBaseTest {

    @Test
    void aKeyDeletedWhileDisconnectedIsDeletedFromTheStream() throws Exception {
        KeyPair leader = StreamFixtures.ed25519();
        ConfigDelta d1 = StreamFixtures.signedPut(leader, 0, 1, 1, "app/a", "1");
        ConfigDelta d2 = StreamFixtures.signedPut(leader, 1, 2, 2, "creds/revoked", "secret");
        CountDownLatch ready = new CountDownLatch(1);
        AtomicReference<Long> resumedAt = new AtomicReference<>();
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            EdgeFrame.Subscribe subscribe = (EdgeFrame.Subscribe) conn.readFrame();
            if (conn.index == 1) {
                ready.await(10, TimeUnit.SECONDS);
                conn.send(new EdgeFrame.SubscribeOk(2L, EdgeFrame.Mode.TAIL));
                conn.send(StreamFixtures.notify(1, 100, d1));
                conn.send(StreamFixtures.notify(2, 100, d2));
                return; // drop; the credential is revoked at 4 while the client is away
            }
            resumedAt.set(subscribe.resumeCursor());
            conn.send(new EdgeFrame.SubscribeOk(5L, EdgeFrame.Mode.SNAPSHOT_FIRST));
            sendSnapshot(conn, 5, StreamFixtures.entries("app/a", "1"));
            conn.parkUntilClosed();
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port(), leader))) {
                Subscription sub = client.subscribeFullStore(SubscribeOptions.defaults());
                Mirror app = Mirror.subscribe(sub);
                ready.countDown();

                await("the reconnect's snapshot is applied", () -> sub.view().currentVersion() == 5);
                assertEquals(2L, resumedAt.get(), "the client resumed at its cursor; the server answered with a base");
                awaitMirror(app, sub);
                assertNull(app.naive.get("creds/revoked"), "the deleted credential must not stay live: " + app.received);
                assertTrue(hasDelete(app, "creds/revoked", 5),
                        "the deletion is a DELETE change a handler can act on: " + app.received);
                assertTrue(app.received.getLast().isBase(), "the base closes with BASE: " + app.received);
            }
        }
    }

    @Test
    void aReBootstrapAfterAGapReplacesChangedDeletedAndNewKeys() throws Exception {
        KeyPair leader = StreamFixtures.ed25519();
        CountDownLatch ready = new CountDownLatch(1);
        AtomicReference<Long> rebootstrapAt = new AtomicReference<>();
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            EdgeFrame.Subscribe subscribe = (EdgeFrame.Subscribe) conn.readFrame();
            if (conn.index == 1) {
                ready.await(10, TimeUnit.SECONDS);
                conn.send(new EdgeFrame.SubscribeOk(3L, EdgeFrame.Mode.TAIL));
                conn.send(StreamFixtures.notify(1, 100, StreamFixtures.signedPut(leader, 0, 1, 1, "a", "1")));
                conn.send(StreamFixtures.notify(2, 100, StreamFixtures.signedPut(leader, 1, 2, 2, "b", "1")));
                conn.send(StreamFixtures.notify(3, 100, StreamFixtures.signedPut(leader, 2, 3, 3, "c", "1")));
                // 3 -> 4 is never delivered: a chain gap, so the client re-bootstraps from a snapshot.
                conn.send(StreamFixtures.notify(5, 100, StreamFixtures.signedPut(leader, 4, 5, 5, "x", "1")));
                conn.parkUntilClosed();
                return;
            }
            rebootstrapAt.set(subscribe.resumeCursor());
            conn.send(new EdgeFrame.SubscribeOk(9L, EdgeFrame.Mode.SNAPSHOT_FIRST));
            sendSnapshot(conn, 9, StreamFixtures.entries("a", "1", "b", "2", "d", "4"));
            conn.send(StreamFixtures.notify(10, 100, StreamFixtures.signedPut(leader, 9, 10, 10, "e", "5")));
            conn.parkUntilClosed();
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port(), leader))) {
                Subscription sub = client.subscribeFullStore(SubscribeOptions.defaults());
                Mirror app = Mirror.subscribe(sub);
                ready.countDown();

                await("the tail after the base is applied", () -> sub.view().currentVersion() == 10);
                assertEquals(0L, rebootstrapAt.get(), "a gap re-bootstraps from scratch");
                awaitMirror(app, sub);
                assertEquals(Map.of("a", "1", "b", "2", "d", "4", "e", "5"), app.naiveStrings());
                assertTrue(hasDelete(app, "c", 9), "c was deleted inside the gap: " + app.received);
            }
        }
    }

    @Test
    void aBaseReplacesEveryPrefixOfTheSubscriptionAtOnce() throws Exception {
        // The subscribe plane has one position for the whole subscription (it is never split by shard), so one
        // base replaces every prefix together: a key under one prefix can disappear while another prefix changes.
        KeyPair leader = StreamFixtures.ed25519();
        CountDownLatch ready = new CountDownLatch(1);
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            conn.readFrame();
            if (conn.index == 1) {
                ready.await(10, TimeUnit.SECONDS);
                conn.send(new EdgeFrame.SubscribeOk(3L, EdgeFrame.Mode.TAIL));
                conn.send(StreamFixtures.notify(1, 100, StreamFixtures.signedPut(leader, 0, 1, 1, "acl/alice", "allow")));
                conn.send(StreamFixtures.notify(2, 100, StreamFixtures.signedPut(leader, 1, 2, 2, "flags/beta", "on")));
                conn.send(StreamFixtures.notify(3, 100, StreamFixtures.signedPut(leader, 2, 3, 3, "creds/svc", "k1")));
                return;
            }
            conn.send(new EdgeFrame.SubscribeOk(7L, EdgeFrame.Mode.SNAPSHOT_FIRST));
            sendSnapshot(conn, 7, StreamFixtures.entries("acl/bob", "allow", "flags/beta", "off", "creds/svc", "k1"));
            conn.parkUntilClosed();
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port(), leader))) {
                Subscription sub = client.subscribePrefixes(List.of("acl/", "flags/", "creds/"),
                        SubscribeOptions.defaults());
                Mirror app = Mirror.subscribe(sub);
                ready.countDown();

                await("the snapshot is applied", () -> sub.view().currentVersion() == 7);
                awaitMirror(app, sub);
                assertEquals(Map.of("acl/bob", "allow", "flags/beta", "off", "creds/svc", "k1"), app.naiveStrings());
                assertEquals(1, app.received.stream().filter(ConfigChange::isBase).count(),
                        "one base for the whole subscription, not one per prefix: " + app.received);
            }
        }
    }

    @Test
    void anEmptySnapshotDeletesEverythingAndStillClosesWithBase() throws Exception {
        KeyPair leader = StreamFixtures.ed25519();
        CountDownLatch ready = new CountDownLatch(1);
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            conn.readFrame();
            if (conn.index == 1) {
                ready.await(10, TimeUnit.SECONDS);
                conn.send(new EdgeFrame.SubscribeOk(2L, EdgeFrame.Mode.TAIL));
                conn.send(StreamFixtures.notify(1, 100, StreamFixtures.signedPut(leader, 0, 1, 1, "a", "1")));
                conn.send(StreamFixtures.notify(2, 100, StreamFixtures.signedPut(leader, 1, 2, 2, "b", "2")));
                conn.send(StreamFixtures.notify(6, 100, StreamFixtures.signedPut(leader, 5, 6, 6, "z", "9")));
                conn.parkUntilClosed();
                return;
            }
            conn.send(new EdgeFrame.SubscribeOk(6L, EdgeFrame.Mode.SNAPSHOT_FIRST));
            sendSnapshot(conn, 6, Map.of());
            conn.parkUntilClosed();
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port(), leader))) {
                Subscription sub = client.subscribeFullStore(SubscribeOptions.defaults());
                Mirror app = Mirror.subscribe(sub);
                ready.countDown();

                await("the empty snapshot is applied", () -> sub.view().currentVersion() == 6);
                assertEquals(0, sub.view().size());
                awaitMirror(app, sub);
                assertTrue(app.naive.isEmpty() && app.durable.isEmpty(), "everything is gone: " + app.received);
                assertTrue(hasDelete(app, "a", 6) && hasDelete(app, "b", 6), app.received.toString());
                assertEquals(ConfigChange.base(6), app.received.getLast());
            }
        }
    }

    @Test
    void aRestartedProcessDropsWhatWasDeletedWhileItWasDown() throws Exception {
        // The previous process left the application holding two keys. The new process has an empty view, so no
        // view diff can name the deleted one: only the closing BASE can.
        KeyPair leader = StreamFixtures.ed25519();
        CountDownLatch ready = new CountDownLatch(1);
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            conn.readFrame();
            ready.await(10, TimeUnit.SECONDS);
            conn.send(new EdgeFrame.SubscribeOk(8L, EdgeFrame.Mode.SNAPSHOT_FIRST));
            sendSnapshot(conn, 8, StreamFixtures.entries("app/a", "new"));
            conn.parkUntilClosed();
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port(), leader))) {
                Subscription sub = client.subscribeFullStore(SubscribeOptions.defaults());
                Mirror app = new Mirror();
                app.durable.put("app/a", new Held(utf8("old"), 1));
                app.durable.put("creds/revoked", new Held(utf8("secret"), 2));
                sub.subscribe(app);
                ready.countDown();

                await("the first snapshot after the restart is applied", () -> sub.view().currentVersion() == 8);
                awaitMirror(app, sub);
                assertNull(app.durable.get("creds/revoked"), "the revoked credential must not survive the restart");
                assertEquals("new", new String(app.durable.get("app/a").value(), StandardCharsets.UTF_8));
            }
        }
    }

    @Test
    void aSlowConsumerOnAnotherThreadConvergesAcrossRepeatedReHydrations() throws Exception {
        KeyPair leader = StreamFixtures.ed25519();
        Script script = new Script(leader, new Random(0x5EED_BA5EL), 8);
        CountDownLatch ready = new CountDownLatch(1);
        ExecutorService consumer = Executors.newSingleThreadExecutor();
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            EdgeFrame.Subscribe subscribe = (EdgeFrame.Subscribe) conn.readFrame();
            if (conn.index == 1) {
                ready.await(10, TimeUnit.SECONDS);
            }
            script.serve(conn, subscribe.resumeCursor());
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port(), leader))) {
                Subscription sub = client.subscribeFullStore(SubscribeOptions.defaults());
                Mirror app = new Mirror(consumer);
                sub.subscribe(app);
                ready.countDown();

                await("every connection of the script was served", script::finished);
                long last = script.version();
                await("the view reached the script's last version", () -> sub.view().currentVersion() == last);
                awaitMirror(app, sub);
                assertEquals(script.model(), app.naiveStrings(), "the view and the stream hold the server's state");
                assertTrue(app.received.stream().filter(ConfigChange::isBase).count() >= script.snapshotsSent(),
                        "every snapshot reached the stream as a base: " + script.snapshotsSent());
            } finally {
                consumer.shutdownNow();
            }
        }
    }

    @Test
    void aBaseChangeNamesTheWholeSubscriptionAndNoWatchEventCarriesOne() {
        ConfigChange base = ConfigChange.base(3);
        assertEquals("", base.key());
        assertTrue(base.isBase());
        assertNull(base.value());
        assertThrows(IllegalArgumentException.class, () -> new ConfigChange("k", ConfigChange.Kind.BASE, null, 3));
        assertThrows(IllegalArgumentException.class,
                () -> new ConfigChange("", ConfigChange.Kind.BASE, new byte[0], 3));
        assertThrows(IllegalArgumentException.class, () -> new WatchEvent(0, 3, 0, List.of(base)));
        assertThrows(IllegalArgumentException.class, () -> WatchEvent.base(0, 3, 0, List.of(base)));
    }

    // ---- harness -----------------------------------------------------------------------------------------------

    record Held(byte[] value, long version) {
    }

    /**
     * An application that keeps only what the stream tells it, two ways: {@code naive} applies PUT and DELETE and
     * ignores BASE (state that lives as long as the subscription); {@code durable} also applies BASE, dropping every
     * key whose latest change is below the base's version (state that can outlive the subscription).
     */
    static final class Mirror implements Flow.Subscriber<ConfigChange> {
        final Map<String, Held> naive = new ConcurrentHashMap<>();
        final Map<String, Held> durable = new ConcurrentHashMap<>();
        final List<ConfigChange> received = new CopyOnWriteArrayList<>();
        private final ExecutorService requester;
        private final AtomicInteger delivered = new AtomicInteger();
        private volatile Flow.Subscription subscription;

        Mirror() {
            this(null);
        }

        /** With a {@code requester}, demand is one change at a time, requested from that thread. */
        Mirror(ExecutorService requester) {
            this.requester = requester;
        }

        static Mirror subscribe(Subscription sub) {
            Mirror m = new Mirror();
            sub.subscribe(m);
            return m;
        }

        @Override
        public void onSubscribe(Flow.Subscription s) {
            subscription = s;
            s.request(requester == null ? Long.MAX_VALUE : 1);
        }

        @Override
        public void onNext(ConfigChange c) {
            received.add(c);
            switch (c.kind()) {
                case PUT -> {
                    naive.put(c.key(), new Held(c.value(), c.version()));
                    durable.put(c.key(), new Held(c.value(), c.version()));
                }
                case DELETE -> {
                    naive.remove(c.key());
                    durable.remove(c.key());
                }
                case BASE -> durable.values().removeIf(h -> h.version() < c.version());
            }
            if (requester != null) {
                if (delivered.incrementAndGet() % 7 == 0) {
                    Thread.yield();
                }
                requester.execute(() -> subscription.request(1));
            }
        }

        @Override
        public void onError(Throwable throwable) {
        }

        @Override
        public void onComplete() {
        }

        Map<String, String> naiveStrings() {
            Map<String, String> m = new LinkedHashMap<>();
            naive.forEach((k, h) -> m.put(k, new String(h.value(), StandardCharsets.UTF_8)));
            return m;
        }

        boolean mirrors(Subscription sub) {
            return same(naive, sub) && same(durable, sub);
        }

        void assertMirrors(Subscription sub) {
            assertTrue(same(naive, sub), "PUT/DELETE alone must reproduce the view: " + naiveStrings()
                    + " view size " + sub.view().size() + " stream " + received);
            assertTrue(same(durable, sub), "PUT/DELETE/BASE must reproduce the view: " + durable.keySet()
                    + " view size " + sub.view().size() + " stream " + received);
        }

        private static boolean same(Map<String, Held> state, Subscription sub) {
            if (state.size() != sub.view().size()) {
                return false;
            }
            for (Map.Entry<String, Held> e : state.entrySet()) {
                byte[] inView = sub.view().get(e.getKey()).orElse(null);
                if (inView == null || !java.util.Arrays.equals(inView, e.getValue().value())) {
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * A seeded server history over several connections. Each connection opens with a snapshot when the client has
     * missed anything (or asks from 0), then streams signed puts and deletes, then ends by dropping the connection
     * (after which changes the client never sees are committed) or by skipping a delta (a gap). The last one parks.
     */
    static final class Script {
        private final KeyPair leader;
        private final Random rng;
        private final int connections;
        private final Map<String, String> model = new LinkedHashMap<>();
        private long version;
        private long deliveredThrough = -1;
        private boolean missed;
        private int served;
        private int snapshotsSent;

        Script(KeyPair leader, Random rng, int connections) {
            this.leader = leader;
            this.rng = rng;
            this.connections = connections;
        }

        synchronized boolean finished() {
            return served >= connections;
        }

        synchronized long version() {
            return version;
        }

        synchronized int snapshotsSent() {
            return snapshotsSent;
        }

        synchronized Map<String, String> model() {
            return new LinkedHashMap<>(model);
        }

        void serve(MockEdgeServer.Conn conn, long resume) throws Exception {
            boolean last;
            synchronized (this) {
                int index = served;
                last = index == connections - 1;
                if (resume == 0 || missed || resume != deliveredThrough) {
                    conn.send(new EdgeFrame.SubscribeOk(version, EdgeFrame.Mode.SNAPSHOT_FIRST));
                    sendSnapshot(conn, version, model);
                    snapshotsSent++;
                    missed = false;
                } else {
                    conn.send(new EdgeFrame.SubscribeOk(version, EdgeFrame.Mode.TAIL));
                }
                int deltas = 3 + rng.nextInt(6);
                for (int i = 0; i < deltas; i++) {
                    conn.send(StreamFixtures.notify(version + 1, 100, nextDelta()));
                }
                deliveredThrough = version;
                if (!last && rng.nextBoolean()) {
                    // A gap: the next delta is withheld and the one after it is sent.
                    nextDelta();
                    conn.send(StreamFixtures.notify(version + 1, 100, nextDelta()));
                    deliveredThrough = -1;
                } else if (!last) {
                    // Sometimes committed while the client is away, so its resume needs a snapshot.
                    int hidden = rng.nextInt(3);
                    for (int i = 0; i < hidden; i++) {
                        nextDelta();
                    }
                    missed = hidden > 0;
                }
                served++;
            }
            if (last || deliveredThrough == -1) {
                conn.parkUntilClosed();
            }
        }

        /** Commits one random put or delete to the model and returns it as the signed delta. */
        private ConfigDelta nextDelta() throws Exception {
            List<String> existing = new ArrayList<>(model.keySet());
            ConfigMutation mutation;
            if (!existing.isEmpty() && rng.nextInt(3) == 0) {
                String key = existing.get(rng.nextInt(existing.size()));
                model.remove(key);
                mutation = new ConfigMutation.Delete(key);
            } else {
                String key = "k" + rng.nextInt(12);
                String value = "v" + rng.nextInt(1000);
                model.put(key, value);
                mutation = new ConfigMutation.Put(key, utf8(value));
            }
            long from = version;
            version++;
            return StreamFixtures.signed(leader, from, version, version, List.of(mutation));
        }
    }

    private static void sendSnapshot(MockEdgeServer.Conn conn, long seq, Map<String, String> entries)
            throws Exception {
        for (EdgeFrame f : StreamFixtures.snapshotFrames(seq, entries, 16)) {
            conn.send(f);
        }
    }

    /** Gives the stream time to catch up with the view, then requires it to have. */
    private static void awaitMirror(Mirror app, Subscription sub) {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!app.mirrors(sub) && System.nanoTime() < deadline) {
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        app.assertMirrors(sub);
    }

    private static boolean hasDelete(Mirror app, String key, long version) {
        return app.received.stream().anyMatch(c -> c.isDelete() && c.key().equals(key) && c.version() == version);
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static ConfigdClientConfig config(int port, KeyPair leader) {
        HostileServerLimits d = HostileServerLimits.defaults();
        return ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", port)
                .allowPlaintext(true)
                .verifyWith(leader.getPublic())
                .retryPolicy(new RetryPolicy(Duration.ofMillis(5), Duration.ofMillis(50), 20))
                .limits(new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                        30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks()))
                .build();
    }

    private static void await(String description, BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        fail("timed out awaiting: " + description);
    }
}
