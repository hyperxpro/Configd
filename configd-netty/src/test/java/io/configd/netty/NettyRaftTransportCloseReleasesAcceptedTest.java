package io.configd.netty;

import io.configd.common.NodeId;
import io.configd.transport.FrameCodec;
import io.configd.transport.MessageType;
import io.configd.transport.RaftWireProtocol;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.uring.IoUring;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@link NettyRaftTransport#close()} must close every accepted connection, so the peer on the other end
 * sees FIN/RST and re-dials. This is the rejoin precondition: a peer's outbound channel is send-only, so
 * if our accepted end merely leaks, the kernel keeps the connection ESTABLISHED and ACKs every frame the
 * peer sends into a receive buffer nobody reads - TCP_USER_TIMEOUT never fires on ACKed data - and the
 * peer replicates into that dead socket instead of to our restarted instance on the same port.
 *
 * <p>Event-loop teardown does not guarantee the close: with {@code shutdownGracefully(0, ...)} requested
 * while the loop is running tasks, Netty before 4.2.21 terminates the loop without closing its registered
 * channels (netty/netty#17897). The test parks the worker inside a task across {@code close()} to force
 * exactly that window, on every available tier.
 */
@Timeout(60)
class NettyRaftTransportCloseReleasesAcceptedTest {

    private static final String WORKER_THREADS_PROP = "configd.raft.netty.workerThreads";

    private NettyRaftTransport transport;

    @AfterEach
    void tearDown() {
        if (transport != null) {
            transport.close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"nio", "epoll", "io_uring"})
    void closeSendsFinOnAcceptedConnectionEvenWhenWorkerIsRunningTasks(String tier) throws Exception {
        assumeTrue(!"epoll".equals(tier) || Epoll.isAvailable(), "epoll unavailable on this host");
        assumeTrue(!"io_uring".equals(tier) || IoUring.isAvailable(), "io_uring unavailable on this host");

        CountDownLatch delivered = new CountDownLatch(1);
        transport = newTransport(tier, delivered);
        transport.start();

        try (Socket peer = new Socket()) {
            peer.connect(new InetSocketAddress("127.0.0.1", transport.localPort()), 2_000);
            // A delivered frame proves the connection was accepted and registered on the worker loop.
            peer.getOutputStream().write(RaftWireProtocol.encodeWire(2,
                    new FrameCodec.Frame(MessageType.HEARTBEAT, 0, 1L, new byte[0])));
            peer.getOutputStream().flush();
            assertTrue(delivered.await(5, TimeUnit.SECONDS), "the accepted connection must deliver a frame");

            EventLoopGroup worker = transport.workerGroup();
            CountDownLatch parked = new CountDownLatch(1);
            worker.next().execute(() -> {
                parked.countDown();
                // Held until shutdown is requested (or a cap, so a close() that first waits on this loop
                // still proceeds): close() then lands while the loop is inside runAllTasks.
                long capNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1_500);
                while (!worker.isShuttingDown() && System.nanoTime() < capNanos) {
                    Thread.onSpinWait();
                }
            });
            assertTrue(parked.await(5, TimeUnit.SECONDS), "the worker loop must pick up the parking task");

            transport.close();
            transport = null;

            assertPeerSeesConnectionClosed(peer);
        }
    }

    private static NettyRaftTransport newTransport(String tier, CountDownLatch delivered) {
        // Both are read once in the constructor; restore immediately so nothing leaks into other tests.
        String savedTier = System.getProperty(NettyTransport.PROP);
        String savedWorkers = System.getProperty(WORKER_THREADS_PROP);
        System.setProperty(NettyTransport.PROP, tier);
        System.setProperty(WORKER_THREADS_PROP, "1"); // one worker loop, so the parked loop owns the channel
        try {
            NettyRaftTransport t = new NettyRaftTransport(NodeId.of(1), new InetSocketAddress("127.0.0.1", 0),
                    Map.of(), null, msg -> delivered.countDown());
            assertEquals(tier, t.transportTier());
            return t;
        } finally {
            restore(NettyTransport.PROP, savedTier);
            restore(WORKER_THREADS_PROP, savedWorkers);
        }
    }

    /** FIN reads as EOF and RST as a reset; either proves the accepted fd was closed. A timeout means it leaked. */
    private static void assertPeerSeesConnectionClosed(Socket peer) throws IOException {
        peer.setSoTimeout(5_000);
        InputStream in = peer.getInputStream();
        try {
            assertEquals(-1, in.read(), "the transport must close, not write to, the accepted connection");
        } catch (SocketTimeoutException leaked) {
            fail("close() left the accepted connection open: the peer saw neither FIN nor RST within 5s, so it"
                    + " would keep sending into a socket nobody reads instead of re-dialling");
        } catch (IOException reset) {
            // RST: the accepted end was closed with data unread - closed all the same.
        }
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }
}
