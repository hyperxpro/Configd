package io.configd.server.fanout;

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
import io.configd.distribution.wire.WatchCursor;
import io.configd.observability.MetricsRegistry;
import io.configd.store.ConfigSnapshot;
import io.netty.channel.EventLoopGroup;
import io.netty.util.concurrent.EventExecutor;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * {@link NettyFanOutServer#close()} must close every subscriber connection itself: a subscriber whose
 * connection is leaked open never sees the disconnect it needs to fail over to another server. With
 * {@code shutdownGracefully(0, ...)} requested while a worker loop is running tasks, Netty before 4.2.21
 * terminates the loop without closing its registered channels (netty/netty#17897); the workers are parked
 * inside a task across {@code close()} to force exactly that window.
 *
 * <p>Token auth is on and the connection never authenticates, so no session loop exists: an established
 * session's own loop would also close the channel when it sees {@code running=false}, racing the loop's
 * termination and masking the leak on some runs. Only the server's {@code close()} can close it here.
 */
@Timeout(60)
class NettyFanOutServerCloseReleasesAcceptedTest {

    private NettyFanOutServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.close();
        }
    }

    @Test
    void closeClosesSubscriberConnectionEvenWhenWorkersAreRunningTasks() throws Exception {
        RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(new MetricsRegistry());
        Map<Integer, CommitNotificationSource> sources = Map.of(0, new FanOutBuffer(1_000));
        Map<Integer, ReplaySource> replays = Map.of(0, new SnapshotReplaySource(() -> ConfigSnapshot.EMPTY));
        server = new NettyFanOutServer(sources, replays, new int[]{0}, t -> new int[]{0},
                WatchCursor.INITIAL_TOPOLOGY_EPOCH, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0),
                null, FanOutConfig.defaults(), FanOutServer.DEFAULT_TRANSPORT_QUEUE_FRAMES,
                FanOutServer.DEFAULT_MAX_SESSIONS,
                new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), metrics), metrics, Clock.system(),
                null, new EdgeAuthConfig(bearerChain(), 16_384, 8_192, 60_000L), EdgeCertGate.OFF);
        server.start();

        try (Socket subscriber = new Socket()) {
            subscriber.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort()), 2_000);
            awaitAccepted(server);

            parkEveryLoopUntilShutdown(server.workerGroup());
            server.close();
            server = null;

            assertPeerSeesConnectionClosed(subscriber);
        }
    }

    private static AuthenticatorChain bearerChain() {
        Map<String, String> m = Map.of(
                "configd.auth.bearer.token", "never-presented",
                "configd.auth.bearer.principal", "edge");
        ConfigSource cfg = new ConfigSource() {
            @Override public Optional<String> getString(String key) {
                return Optional.ofNullable(m.get(key));
            }
            @Override public Set<String> keysWithPrefix(String prefix) {
                return m.keySet().stream().filter(k -> k.startsWith(prefix)).collect(Collectors.toSet());
            }
        };
        return AuthenticatorChain.build(List.of("bearer"), cfg);
    }

    private static void awaitAccepted(NettyFanOutServer server) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (server.acceptedConnections() < 1 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(server.acceptedConnections() >= 1, "the subscriber connection must be accepted and registered");
    }

    /** Holds each loop inside a task until shutdown is requested (capped, so a close() that waits on the loops still proceeds). */
    private static void parkEveryLoopUntilShutdown(EventLoopGroup group) throws InterruptedException {
        int loops = 0;
        for (EventExecutor ignored : group) {
            loops++;
        }
        CountDownLatch parked = new CountDownLatch(loops);
        for (EventExecutor loop : group) {
            loop.execute(() -> {
                parked.countDown();
                long capNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1_500);
                while (!group.isShuttingDown() && System.nanoTime() < capNanos) {
                    Thread.onSpinWait();
                }
            });
        }
        assertTrue(parked.await(5, TimeUnit.SECONDS), "every worker loop must pick up the parking task");
    }

    /** FIN reads as EOF and RST as a reset; either proves the accepted fd was closed. A timeout means it leaked. */
    private static void assertPeerSeesConnectionClosed(Socket peer) throws IOException {
        peer.setSoTimeout(5_000);
        try {
            while (peer.getInputStream().read() != -1) {
                // drain any teardown frame the server wrote before closing
            }
        } catch (SocketTimeoutException leaked) {
            fail("close() left the subscriber connection open: it saw neither FIN nor RST within 5s");
        } catch (IOException reset) {
            // RST: closed all the same
        }
    }
}
