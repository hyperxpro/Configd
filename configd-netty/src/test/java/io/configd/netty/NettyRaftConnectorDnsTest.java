package io.configd.netty;

import io.configd.common.NodeId;
import io.configd.transport.FrameCodec;
import io.configd.transport.MessageType;
import io.configd.transport.RaftWireProtocol;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A peer whose name did not resolve at boot reaches the Netty transport as an unresolved address
 * ({@code new InetSocketAddress(host, port)} leaves it so). Netty's {@code Bootstrap} would resolve it with the JDK
 * resolver on the worker event loop, blocking every channel that loop serves for as long as the resolver takes. The
 * transport resolves it off the loop, within the connect timeout, so a dial to another peer on the same loop is not
 * held behind the lookup (RFC 06 F13-7).
 * <p>
 * The test resolver ({@link NettySlowDnsResolverProvider}) fails names under {@code .netty-slow.invalid} after 10 s.
 * With one worker loop, peer 2 is such a name and peer 3 a real node; peer 3 is reached within the connect timeout plus
 * 3 s of slack.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class NettyRaftConnectorDnsTest {

    private static final String WORKER_THREADS_PROP = "configd.raft.netty.workerThreads";

    private final List<NettyRaftTransport> transports = new CopyOnWriteArrayList<>();

    @AfterEach
    void stop() throws InterruptedException {
        // Bounded (JUnit's @Timeout does not cover lifecycle methods): closes on a daemon thread, waited 10 s.
        List<NettyRaftTransport> toShut = new ArrayList<>(transports);
        Thread closer = Thread.ofPlatform().daemon().start(() -> toShut.forEach(NettyRaftTransport::close));
        closer.join(10_000);
        assertTrue(!closer.isAlive(), "teardown did not finish within 10 s");
    }

    @Test
    void aPeerWhoseNameTheResolverIsSlowToAnswerDoesNotHoldTheEventLoop() throws Exception {
        CountDownLatch delivered = new CountDownLatch(1);
        NettyRaftTransport three = new NettyRaftTransport(NodeId.of(3), new InetSocketAddress("127.0.0.1", 0),
                Map.of(), null, msg -> delivered.countDown());
        transports.add(three);
        three.start();

        String slowName = "peer2-" + System.nanoTime() + NettySlowDnsResolverProvider.SLOW_SUFFIX;
        InetSocketAddress unresolved = InetSocketAddress.createUnresolved(slowName, 9);
        String prior = System.getProperty(WORKER_THREADS_PROP);
        NettyRaftTransport one;
        System.setProperty(WORKER_THREADS_PROP, "1"); // one loop: a lookup on it would hold off every other dial
        try {
            one = new NettyRaftTransport(NodeId.of(1), new InetSocketAddress("127.0.0.1", 0),
                    Map.of(NodeId.of(2), unresolved,
                            NodeId.of(3), new InetSocketAddress("127.0.0.1", three.localPort())),
                    null, msg -> { });
        } finally {
            if (prior == null) {
                System.clearProperty(WORKER_THREADS_PROP);
            } else {
                System.setProperty(WORKER_THREADS_PROP, prior);
            }
        }
        transports.add(one);
        one.start();

        long dialAt = System.nanoTime();
        one.send(NodeId.of(2), new FrameCodec.Frame(MessageType.APPEND_ENTRIES, 1, 1L, new byte[16]));
        Thread.sleep(200);
        boolean got = false;
        while (!got && System.nanoTime() - dialAt < TimeUnit.SECONDS.toNanos(20)) {
            one.send(NodeId.of(3), new FrameCodec.Frame(MessageType.APPEND_ENTRIES, 1, 1L, new byte[16]));
            got = delivered.await(250, TimeUnit.MILLISECONDS);
        }
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - dialAt);
        long boundMs = RaftWireProtocol.CONNECT_TIMEOUT_MS + 3_000L;
        String detail = "peer 2 (" + slowName + ") dialed first; peer 3 " + (got ? "reached after " + tookMs + " ms"
                : "NOT reached within 20 s") + " (connect timeout " + RaftWireProtocol.CONNECT_TIMEOUT_MS
                + " ms, + 3 s slack)";
        System.out.println("netty-dns " + detail);
        assertTrue(got && tookMs <= boundMs, "a slow lookup does not hold the event loop: " + detail);
    }
}
