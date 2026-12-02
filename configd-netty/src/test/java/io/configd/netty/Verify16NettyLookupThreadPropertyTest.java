package io.configd.netty;

import io.configd.common.NodeId;
import io.configd.transport.FrameCodec;
import io.configd.transport.MessageType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-16 property of the Netty Raft transport's per-dial lookup: every lookup of a peer's configured name runs on a
 * {@code name-lookup} virtual thread, never on an event loop, and a name whose lookups fail for a while is reached
 * once they answer again.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class Verify16NettyLookupThreadPropertyTest {

    private final List<NettyRaftTransport> transports = new CopyOnWriteArrayList<>();

    @AfterEach
    void stop() throws InterruptedException {
        List<NettyRaftTransport> toShut = new ArrayList<>(transports);
        Thread closer = Thread.ofPlatform().daemon().start(() -> toShut.forEach(NettyRaftTransport::close));
        closer.join(10_000);
        assertTrue(!closer.isAlive(), "teardown did not finish within 10 s");
    }

    @Test
    void lookupsRunOffTheEventLoopAndAFlappingNameIsReachedOnceItAnswers() throws Exception {
        String name = "flap-" + System.nanoTime() + ".r16.test";
        NettySlowDnsResolverProvider.fail(name);
        CountDownLatch reached = new CountDownLatch(1);
        NettyRaftTransport peer = new NettyRaftTransport(NodeId.of(3), new InetSocketAddress("127.0.0.1", 0),
                Map.of(), null, msg -> reached.countDown());
        transports.add(peer);
        peer.start();
        NettyRaftTransport node = new NettyRaftTransport(NodeId.of(1), new InetSocketAddress("127.0.0.1", 0),
                Map.of(NodeId.of(3), InetSocketAddress.createUnresolved(name, peer.localPort())), null, msg -> { });
        transports.add(node);
        node.start();
        assertTrue(!sendUntil(node, reached, 4_000L), "precondition: not reached while the lookups fail");
        NettySlowDnsResolverProvider.map(name, InetAddress.getByName("127.0.0.1"));
        long healedAt = System.nanoTime();
        boolean ok = sendUntil(node, reached, 40_000L);
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - healedAt);
        List<String> threads = NettySlowDnsResolverProvider.LOOKUP_THREADS.stream()
                .filter(s -> s.startsWith(name + "@")).toList();
        System.out.println("V16 netty flap: reached=" + ok + " " + tookMs + " ms after the resolver healed; lookups "
                + threads);
        assertTrue(ok && tookMs <= 10_000 + 6_400 + 3_000, "reached after healing: " + tookMs + " ms");
        assertTrue(!threads.isEmpty() && threads.stream().allMatch(t -> t.contains("@virtual:name-lookup")),
                "every lookup ran on a name-lookup virtual thread, none on an event loop: " + threads);
    }

    private static boolean sendUntil(NettyRaftTransport node, CountDownLatch reached, long withinMs)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(withinMs);
        while (System.nanoTime() < deadline) {
            node.send(NodeId.of(3), new FrameCodec.Frame(MessageType.APPEND_ENTRIES, 1, 1L, new byte[16]));
            if (reached.await(100, TimeUnit.MILLISECONDS)) {
                return true;
            }
        }
        return false;
    }
}
