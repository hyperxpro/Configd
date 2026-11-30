package io.configd.conformance;

import io.configd.client.ConfigdClientConfig;
import io.configd.client.CredentialSource;
import io.configd.client.HostileServerLimits;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.RetryPolicy;
import io.configd.client.edge.ConfigdEdgeClient;
import io.configd.common.Clock;
import io.configd.common.auth.AuthenticatorChain;
import io.configd.common.config.ConfigSource;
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
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 10, finding V10-2 end to end: an edge node's legacy whole-store hydration (the client's
 * {@code subscribeFullStore}, the SUBSCRIBE path {@code EdgeStreamClient} uses) against a live {@link FanOutServer}
 * (production JDK transport, session loop, driver and governor, all defaults) through a TCP proxy that passes the
 * server's bytes at 2 MB/s, a 16 Mbit/s link. The store is 48 MiB, so the snapshot needs about 25 s of link time. See
 * {@code io.configd.distribution.fanout.Verify10LegacyHeartbeatFindingTest} for the mechanism: once the snapshot is
 * queued the session offers a HEARTBEAT every 250 ms into a queue the link drains at two 1 MiB frames a second, the
 * first refused one closes the session, and the client starts again from cursor 0.
 */
@Tag("verify10-finding")
@Timeout(300)
class Verify10RealServerLegacyHydrateFindingTest {

    private static final String TOKEN = "example-verify10-legacy-hydrate-token";
    private static final String PRINCIPAL = "edge-verify10-legacy-svc";
    private static final long LINK_BYTES_PER_SECOND = 2_000_000L;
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
    private ServerSocket proxy;
    private final AtomicLong bytesToClient = new AtomicLong();
    private final AtomicLong connections = new AtomicLong();

    @AfterEach
    void stop() throws IOException {
        if (proxy != null) {
            proxy.close();
        }
        if (server != null) {
            server.close();
        }
    }

    @Test
    void anEdgeNodeOnA16MbitLinkHydratesA48MiBStore() throws Exception {
        byte[] v = new byte[512 * 1024];
        java.util.Arrays.fill(v, (byte) 'x');
        HamtMap<String, VersionedValue> data = HamtMap.empty();
        for (int i = 0; i < 96; i++) {
            data = data.put("/a/big" + i, new VersionedValue(v, 5_000L, 0L));
        }
        ConfigSnapshot store = new ConfigSnapshot(data, 5_000L, 0L);
        FanOutBuffer buffer = new FanOutBuffer(10_000);
        buffer.startAfter(5_000L);
        MetricsRegistry registry = new MetricsRegistry();
        RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(registry);
        SlowConsumerGovernor governor = new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), metrics);
        Map<Integer, CommitNotificationSource> sources = Map.of(0, buffer);
        Map<Integer, ReplaySource> replays = Map.of(0, new SnapshotReplaySource(() -> store));
        server = new FanOutServer(sources, replays, new int[]{0}, t -> new int[]{0}, 1L,
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), null, FanOutConfig.defaults(),
                FanOutServer.DEFAULT_TRANSPORT_QUEUE_FRAMES, FanOutServer.DEFAULT_MAX_SESSIONS,
                governor, metrics, Clock.system(),
                ROOT_GRANT, new EdgeAuthConfig(bearerChain(), 16_384, 8_192, Duration.ofHours(1).toMillis()),
                EdgeCertGate.OFF);
        server.start();
        int proxyPort = startSlowLinkProxy(server.localPort());

        try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(proxyPort))) {
            io.configd.client.edge.Subscription sub = client.subscribeFullStore(
                    io.configd.client.edge.SubscribeOptions.defaults());
            long start = System.nanoTime();
            Exception failure = null;
            try {
                sub.awaitHydrated(Duration.ofSeconds(150));
            } catch (java.util.concurrent.TimeoutException e) {
                failure = e;
            }
            long secs = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start);
            long carried = bytesToClient.get();
            assertTrue(failure == null, "a 48 MiB store did not hydrate in " + secs + " s over a link that carried "
                    + carried + " bytes (" + (carried / Math.max(1, secs)) + " B/s, " + (carried >> 20)
                    + " MiB, enough for " + (carried / (48L << 20)) + " full snapshots) in " + connections.get()
                    + " connections; the server closed " + registry.counter("edge.fanout.sessions_closed.transport_gone")
                    .get() + " sessions as transport_gone (a refused HEARTBEAT); the governor holds the identity "
                    + governor.state(PRINCIPAL));
        }
    }

    /** A loopback proxy: the client's bytes go through at once, the server's at {@link #LINK_BYTES_PER_SECOND}. */
    private int startSlowLinkProxy(int upstreamPort) throws IOException {
        proxy = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread acceptor = new Thread(() -> {
            while (!proxy.isClosed()) {
                try {
                    Socket down = proxy.accept();
                    connections.incrementAndGet();
                    Socket up = new Socket();
                    up.setReceiveBufferSize(16 * 1024);
                    up.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), upstreamPort));
                    pump(down.getInputStream(), up.getOutputStream(), Long.MAX_VALUE, null);
                    pump(up.getInputStream(), down.getOutputStream(), LINK_BYTES_PER_SECOND, bytesToClient);
                } catch (IOException e) {
                    return;
                }
            }
        }, "verify10-proxy-accept");
        acceptor.setDaemon(true);
        acceptor.start();
        return proxy.getLocalPort();
    }

    private static void pump(InputStream in, OutputStream out, long bytesPerSecond, AtomicLong counter) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[4 * 1024];
            long startNanos = System.nanoTime();
            long sent = 0;
            try (in; out) {
                int n;
                while ((n = in.read(buf)) >= 0) {
                    out.write(buf, 0, n);
                    out.flush();
                    sent += n;
                    if (counter != null) {
                        counter.addAndGet(n);
                    }
                    if (bytesPerSecond != Long.MAX_VALUE) {
                        long dueNanos = startNanos + sent * 1_000_000_000L / bytesPerSecond;
                        long wait = dueNanos - System.nanoTime();
                        if (wait > 0) {
                            TimeUnit.NANOSECONDS.sleep(wait);
                        }
                    }
                }
            } catch (IOException | InterruptedException e) {
                // the connection ended
            }
        }, "verify10-proxy-pump");
        t.setDaemon(true);
        t.start();
    }

    /** The client's default limits: its read-idle deadline is a socket timeout, which a steady link never trips. */
    private static ConfigdClientConfig config(int port) throws Exception {
        return ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", port)
                .allowPlaintext(true)
                .verifyWith(KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPublic())
                .credentialSource(CredentialSource.staticBearer(TOKEN))
                .cursorStore(new InMemoryCursorStore())
                .retryPolicy(new RetryPolicy(Duration.ofMillis(10), Duration.ofMillis(100), 50))
                .limits(HostileServerLimits.defaults())
                .build();
    }

    private static AuthenticatorChain bearerChain() {
        Map<String, String> m = Map.of("configd.auth.bearer.token", TOKEN,
                "configd.auth.bearer.principal", PRINCIPAL);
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
