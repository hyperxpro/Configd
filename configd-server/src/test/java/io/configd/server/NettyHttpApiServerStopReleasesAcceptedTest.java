package io.configd.server;

import io.configd.api.HealthService;
import io.configd.common.NodeId;
import io.configd.observability.MetricsRegistry;
import io.configd.observability.PrometheusExporter;
import io.configd.store.VersionedConfigStore;
import io.netty.channel.EventLoopGroup;
import io.netty.util.concurrent.EventExecutor;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * {@link NettyHttpApiServer#stop()} must close every accepted connection itself. With
 * {@code shutdownGracefully(0, ...)} requested while a worker loop is running tasks, Netty before 4.2.21
 * terminates the loop without closing its registered channels (netty/netty#17897), so a client would
 * hold a connection to a stopped server that never answers and never closes. The workers are parked
 * inside a task across {@code stop()} to force exactly that window.
 */
@Timeout(60)
class NettyHttpApiServerStopReleasesAcceptedTest {

    private NettyHttpApiServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop();
        }
    }

    @Test
    void stopClosesAcceptedConnectionEvenWhenWorkersAreRunningTasks() throws Exception {
        server = new NettyHttpApiServer(
                0, null, new HealthService(), new PrometheusExporter(new MetricsRegistry()),
                new VersionedConfigStore(), null, null,
                null, null, StrongReadPolicy.defaultPolicy(),
                (scope, key) -> NodeId.of(1), null, null);
        server.start();

        try (Socket client = new Socket()) {
            client.connect(new InetSocketAddress("127.0.0.1", server.port()), 2_000);
            awaitAccepted(server);

            parkEveryLoopUntilShutdown(server.workerGroup());
            server.stop();
            server = null;

            assertClientSeesConnectionClosed(client);
        }
    }

    private static void awaitAccepted(NettyHttpApiServer server) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (server.acceptedConnections() < 1 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(server.acceptedConnections() >= 1, "the client connection must be accepted and registered");
    }

    /** Holds each loop inside a task until shutdown is requested (capped, so a stop() that waits on the loops still proceeds). */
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
    private static void assertClientSeesConnectionClosed(Socket client) throws IOException {
        client.setSoTimeout(5_000);
        try {
            while (client.getInputStream().read() != -1) {
                // drain anything the server wrote before closing
            }
        } catch (SocketTimeoutException leaked) {
            fail("stop() left the accepted connection open: the client saw neither FIN nor RST within 5s");
        } catch (IOException reset) {
            // RST: closed all the same
        }
    }
}
