package io.configd.conformance;

import io.configd.client.ConfigdClientConfig;
import io.configd.client.CredentialSource;
import io.configd.client.CursorStore;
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
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Verification round 6 findings against a live {@link FanOutServer}. Each test fails on purpose against b3cb9f1.
 *
 * <p>A <i>restarted</i> server is modelled exactly as {@code ConfigdServer} boots one: a new, empty
 * {@link FanOutBuffer} per shard (only commits applied after the boot reach it) over a store restored at version V.
 * {@code FanOutSessionCore.decideMode}'s own comment names the consequence for cursor 0 ("after a server restart
 * the ring retains only seqs > the restored version V"); these tests show what it does to the other cursors.
 */
@Tag("verify6-finding")
@Timeout(120)
class Verify6RealServerFindingsTest {

    private static final long T0 = 1_700_000_000_000L;
    private static final String TOKEN = "s3cr3t-verify6-token";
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

    // ---- property 3: the subscribe plane and a topology epoch change ----------------------------------------

    /**
     * RFC 02 W3-5 / RFC 06 F5-3 / RFC 07 E3-1 code 12 ("drop the cursor entirely and fully re-hydrate"): a serving
     * node at topology epoch 2 (a deployment whose descriptor was minted after a reshard). Subscription hard-codes
     * WatchCursor.INITIAL_TOPOLOGY_EPOCH in every SUBSCRIBE, the legacy plane's STALE_TOPOLOGY is an ERROR_CLOSE that
     * names no epoch, so the client can never learn epoch 2: it re-sends epoch 1 until its reconnect budget is spent.
     */
    @Tag("clause:F5-3")
    @Test
    void aSubscriptionHydratesAgainstAServerAtTopologyEpochTwo() throws Exception {
        startServer(2L, true);
        publishPut(1, "/app/a", "1");
        try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(null, Duration.ofSeconds(30)))) {
            Subscription sub = client.subscribeFullStore(SubscribeOptions.defaults());
            Throwable why = null;
            try {
                sub.awaitHydrated(Duration.ofSeconds(15));
            } catch (Exception | AssertionError e) {
                why = e;
            }
            assertTrue(why == null && sub.get("/app/a").isPresent(), "a subscription against a server at topology "
                    + "epoch 2 never hydrated: " + why + " (every SUBSCRIBE carries epoch 1; the ERROR_CLOSE("
                    + "STALE_TOPOLOGY) that refuses it names no epoch)");
        }
    }

    // ---- property 1: a server restart (its replay ring is lost) ----------------------------------------------

    /**
     * RFC 02 W2-6 / W6-1 ("no silent gap within the window ... readSince => Ok (contiguous) or Gap; never a silent
     * skip"), W6-3: the trusted-edge application holds the state at 3; the server committed 4 (DELETE /app/d) and 5
     * (/app/k=v5) and restarted before those events reached the client. The restarted node's ring is empty, so
     * FanOutBuffer.readSince(3) is Ok([]) (nothing was ever evicted from the new ring) and the watch is served TAIL
     * from 3. Commit 6 arrives; 4 and 5 are skipped without any signal: WATCH_EVENT carries no fromVersion, so the
     * driver cannot notice, and the application keeps /app/d and v3 for good.
     */
    @Tag("clause:W6-1")
    @Test
    void aTrustedWatchResumingAcrossAServerRestartMissesNoCommit() throws Exception {
        assertResumeAcrossRestart(WatchTarget.prefix("/app/"));
    }

    /**
     * The same on full_chain_verify: the driver does see the break (delta 6 starts at 5, its cursor is 3), but rule
     * 4 makes that a terminal ChainVerificationException, so an honest server restart ends the watch for good instead
     * of the W6-3 catch-up an honest server owes it.
     */
    @Tag("clause:W8-4a")
    @Test
    void aFullChainVerifyWatchResumingAcrossAServerRestartStaysAlive() throws Exception {
        assertResumeAcrossRestart(WatchTarget.prefix("/app/").with(WatchTarget.Flag.FULL_CHAIN_VERIFY));
    }

    private void assertResumeAcrossRestart(WatchTarget target) throws Exception {
        Map<String, String> at3 = new TreeMap<>(Map.of("/app/k", "v3", "/app/d", "d"));
        restoredStore(5, Map.of("/app/k", "v5")); // 4: DELETE /app/d, 5: PUT /app/k=v5 - both before the restart
        startServer(1L, false);
        try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(null, Duration.ofSeconds(30)))) {
            Watch watch = client.watch(target, WatchOptions.defaults().resume(WatchCursor.of(0, 3)));
            List<WatchEvent> events = collect(watch);
            watch.awaitCreated(Duration.ofSeconds(10));
            Thread.sleep(300); // the server has tailed the (empty) ring from the resume cursor
            publishPut(6, "/app/n", "v6");
            await("commit 6 reached the application, or the watch ended", () -> events.stream()
                    .anyMatch(e -> e.s() >= 6) || watch.terminalFuture().isDone());
            Map<String, String> app = applyOnto(at3, events);
            Throwable ended = endCause(watch);
            assertTrue(ended == null, (target.fullChainVerify() ? "full_chain_verify" : "trusted-edge")
                    + " watch ended on an honest server restart: " + ended);
            assertEquals(Map.of("/app/k", "v5", "/app/n", "v6"), app, "resumed at 3 across a server restart, the "
                    + "application holds " + app + ": commits 4 (DELETE /app/d) and 5 were skipped without a signal. "
                    + "Events: " + events);
        }
    }

    /**
     * RFC 06 F10-1f ("MUST NOT report the subscription hydrated before the view holds a complete state"; "The
     * reference server answers a cursor-0 SUBSCRIBE with SNAPSHOT_FIRST whenever it holds data"): a fresh client
     * subscribes to a node that restarted with its store at 5 and has not committed since. decideMode returns TAIL
     * for latestSeq < 0, so awaitHydrated() returns with an empty view while the server holds /app/k.
     */
    @Tag("clause:F10-1f")
    @Test
    void aSubscriptionToARestartedServerIsNeverHydratedWithAnEmptyView() throws Exception {
        restoredStore(5, Map.of("/app/k", "v5"));
        startServer(1L, false);
        try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(null, Duration.ofSeconds(30)))) {
            Subscription sub = client.subscribeFullStore(SubscribeOptions.defaults());
            long at = sub.awaitHydrated(Duration.ofSeconds(10));
            assertTrue(sub.get("/app/k").isPresent(), "awaitHydrated() returned (at " + at + ") with view size "
                    + sub.view().size() + ", but the restarted server holds /app/k=v5 at version 5");
        }
    }

    /**
     * RFC 06 F10-1f (the floor; "a server that holds data at or above a non-zero floor answers with a snapshot"),
     * property 5: a restarted client process (persisted floor 5) and a restarted server (store at 5, no commit since).
     * The server answers the cursor-0 SUBSCRIBE TAIL (ring empty), the driver refuses TAIL above a zero floor and
     * reconnects, the server answers TAIL again, and the reconnect budget runs out: an honest restart wedges the floor
     * until the next commit, or for good once the client gives up.
     */
    @Tag("clause:F10-1f")
    @Test
    void aRestartedSubscriberHydratesFromARestartedServerHoldingItsFloor() throws Exception {
        restoredStore(5, Map.of("/app/k", "v5"));
        startServer(1L, false);
        InMemoryCursorStore cursors = new InMemoryCursorStore();
        cursors.save("sub:full", WatchCursor.of(0, 5L));
        try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(cursors, Duration.ofSeconds(30)))) {
            Subscription sub = client.subscribeFullStore(SubscribeOptions.defaults());
            Throwable why = null;
            try {
                sub.awaitHydrated(Duration.ofSeconds(15));
            } catch (Exception e) {
                why = e;
            }
            assertTrue(why == null && sub.get("/app/k").isPresent(), "a subscriber with floor 5 never hydrated from "
                    + "a server that holds version 5: " + why);
        }
    }

    // ---- property 6: close() from inside onNext on a full_chain_verify watch -------------------------------

    /**
     * Property 6: an application that closes its full_chain_verify watch from inside onNext. Watch.close() closes the
     * EdgeSession, whose onSessionClosed runs FullChainWatch.awaitQuiescent(), which queues a task on the delivery
     * lane and waits for it - from the delivery lane itself (awaitQuietly guards the loop, outbound and persistence
     * lanes, not the delivery lane). It is saved only by the handshake-timeout bound, so the callback stalls for the
     * whole handshakeTimeoutMs (6 s here, 2 s by default).
     */
    @Test
    void closingAFullChainVerifyWatchFromOnNextReturnsPromptly() throws Exception {
        startServer(1L, true);
        HostileServerLimits d = HostileServerLimits.defaults();
        HostileServerLimits limits = new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), 6_000, 30_000,
                d.maxSnapshotTotalBytes(), d.maxSnapshotChunks());
        AtomicLong closeMillis = new AtomicLong(-1);
        AtomicReference<WatchCursor> cursorInside = new AtomicReference<>();
        try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(null, Duration.ofSeconds(30), limits))) {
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

    // ---------------------------------------------------------------------------------------------------

    /** The store a restarted node comes back with: version {@code v} holding {@code data}; its ring is empty. */
    private void restoredStore(long v, Map<String, String> data) {
        HamtMap<String, VersionedValue> m = HamtMap.empty();
        for (Map.Entry<String, String> e : data.entrySet()) {
            m = m.put(e.getKey(), new VersionedValue(e.getValue().getBytes(StandardCharsets.UTF_8), v, T0));
        }
        state.set(new ConfigSnapshot(m, v, T0));
    }

    private void startServer(long topologyEpoch, boolean freshKey) throws Exception {
        if (clusterKey == null || freshKey) {
            clusterKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            signer = new ConfigSigner(clusterKey);
        }
        MetricsRegistry registry = new MetricsRegistry();
        RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(registry);
        buffer = new FanOutBuffer(10_000);
        SlowConsumerGovernor governor = new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), metrics);
        server = new FanOutServer(Map.of(0, buffer), Map.of(0, new SnapshotReplaySource(state::get)),
                new int[]{0}, SINGLE_SHARD, topologyEpoch,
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

    private ConfigdClientConfig config(CursorStore cursors, Duration maxStaleness) {
        HostileServerLimits d = HostileServerLimits.defaults();
        return config(cursors, maxStaleness, new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(),
                d.handshakeTimeoutMs(), 30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks()));
    }

    private ConfigdClientConfig config(CursorStore cursors, Duration maxStaleness, HostileServerLimits limits) {
        ConfigdClientConfig.Builder b = ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", server.localPort())
                .allowPlaintext(true)
                .verifyWith(clusterKey.getPublic())
                .credentialSource(CredentialSource.staticBearer(TOKEN))
                .retryPolicy(new RetryPolicy(Duration.ofMillis(10), Duration.ofMillis(100), 8))
                .fullChainMaxStaleness(maxStaleness)
                .limits(limits);
        if (cursors != null) {
            b.cursorStore(cursors);
        }
        return b.build();
    }

    private static AuthenticatorChain bearerChain() {
        Map<String, String> m = Map.of("configd.auth.bearer.token", TOKEN,
                "configd.auth.bearer.principal", "edge-verify6-svc");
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

    private static List<WatchEvent> collect(Watch watch) {
        List<WatchEvent> events = new CopyOnWriteArrayList<>();
        subscribe(watch, events::add);
        return events;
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

    /** The application's rule on one shard: a BASE replaces, CHANGES apply in order. */
    private static Map<String, String> applyOnto(Map<String, String> start, List<WatchEvent> events) {
        Map<String, String> app = new TreeMap<>(start);
        for (WatchEvent e : events) {
            if (e.isBase()) {
                app.clear();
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

    private static Throwable endCause(Watch watch) {
        if (!watch.terminalFuture().isDone()) {
            return null;
        }
        try {
            watch.terminalFuture().getNow(null);
            return new IllegalStateException("closed");
        } catch (java.util.concurrent.CompletionException e) {
            return e.getCause();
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
