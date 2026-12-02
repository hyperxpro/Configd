package io.configd.transport;

import io.configd.common.NodeId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-16 properties of the per-dial name lookup of the JDK Raft transport and of {@link BoundedConnect}: a peer name
 * whose lookups fail for a while is reached once they succeed again (after the JVM's 10 s negative cache and the
 * backoff accrued meanwhile), every lookup runs on a virtual thread, and fifty lookups hung in the resolver at once do
 * not stall unrelated virtual-thread work.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class Verify16ReresolutionPropertyTest {

    private final List<TcpRaftTransport> transports = new CopyOnWriteArrayList<>();

    @AfterEach
    void stop() throws InterruptedException {
        List<TcpRaftTransport> toShut = new ArrayList<>(transports);
        Thread closer = Thread.ofPlatform().daemon().start(() -> toShut.forEach(TcpRaftTransport::close));
        closer.join(10_000);
        assertTrue(!closer.isAlive(), "teardown did not finish within 10 s");
    }

    @Test
    void aPeerWhoseLookupsFailForAWhileIsReachedOnceTheyAnswerAgain() throws Exception {
        String name = "flap-" + System.nanoTime() + ".r16.test";
        Verify15SlowDnsResolverProvider.fail(name);
        CountDownLatch reached = new CountDownLatch(1);
        TcpRaftTransport peer = new TcpRaftTransport(NodeId.of(3), new InetSocketAddress("127.0.0.1", 0), Map.of(),
                null, msg -> reached.countDown());
        transports.add(peer);
        peer.start();
        TcpRaftTransport node = new TcpRaftTransport(NodeId.of(1), new InetSocketAddress("127.0.0.1", 0),
                Map.of(NodeId.of(3), InetSocketAddress.createUnresolved(name, peer.localPort())), null, msg -> { });
        transports.add(node);
        node.start();
        assertTrue(!sendUntil(node, reached, 4_000L), "precondition: not reached while the lookups fail");
        int failedLookups = lookups(name).size();
        Verify15SlowDnsResolverProvider.map(name, InetAddress.getByName("127.0.0.1"));
        long healedAt = System.nanoTime();
        boolean ok = sendUntil(node, reached, 40_000L);
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - healedAt);
        List<String> threads = lookups(name);
        System.out.println("V16 flap: reached=" + ok + " " + tookMs + " ms after the resolver healed; lookups "
                + failedLookups + " while failing (negative cache 10 s), " + threads.size() + " in all: " + threads);
        assertTrue(ok && tookMs <= 10_000 + 6_400 + 3_000,
                "reached within the 10 s negative cache plus the backoff accrued: " + tookMs + " ms");
        assertTrue(threads.stream().allMatch(t -> t.contains("@virtual:name-lookup")),
                "every lookup ran on a name-lookup virtual thread: " + threads);
    }

    /**
     * Fifty lookups the resolver holds for 10 s, given up at 200 ms each; meanwhile 500 virtual threads each sleep
     * 5 ms and finish. The test resolver sleeps, so its lookups unmount; the JDK's own resolver blocks in native code
     * inside {@code Blocker.begin()}, which lets the scheduler add a carrier for it (up to 256).
     */
    @Test
    void fiftyHungLookupsDoNotStallOtherVirtualThreads() throws Exception {
        List<Thread> givers = new ArrayList<>();
        CountDownLatch givenUp = new CountDownLatch(50);
        for (int i = 0; i < 50; i++) {
            String slow = "hung-" + i + "-" + System.nanoTime() + Verify15SlowDnsResolverProvider.SLOW_SUFFIX;
            givers.add(Thread.ofPlatform().daemon().start(() -> {
                try {
                    BoundedConnect.resolve(slow, 9, 200);
                } catch (SocketTimeoutException expected) {
                    givenUp.countDown();
                } catch (IOException other) {
                    // counted as not given up
                }
            }));
        }
        assertTrue(givenUp.await(10, TimeUnit.SECONDS), "every lookup given up at its timeout: " + givenUp.getCount());
        long start = System.nanoTime();
        CountDownLatch done = new CountDownLatch(500);
        for (int i = 0; i < 500; i++) {
            Thread.ofVirtual().start(() -> {
                try {
                    Thread.sleep(5);
                } catch (InterruptedException ignored) {
                }
                done.countDown();
            });
        }
        boolean all = done.await(10, TimeUnit.SECONDS);
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        System.out.println("V16 hung lookups: 500 virtual threads finished in " + tookMs + " ms with 50 lookups hung");
        assertTrue(all && tookMs < 2_000, "other virtual-thread work is not stalled: " + tookMs + " ms");
    }

    /** A 700 ms lookup leaves the connect 300 ms of the 1000 ms timeout: a blackholed address fails at ~1000 ms. */
    @Test
    void theConnectAfterASlowLookupGetsOnlyWhatIsLeftOfTheTimeout() throws Exception {
        String name = "slowok-" + System.nanoTime() + ".r16.test";
        Verify15SlowDnsResolverProvider.map(name, InetAddress.getByName("10.255.255.1")); // blackholed
        Verify15SlowDnsResolverProvider.delay(name, 700L);
        long start = System.nanoTime();
        IOException failed = null;
        try (java.net.Socket s = new java.net.Socket()) {
            BoundedConnect.connect(s, name, 9, 1_000);
        } catch (IOException e) {
            failed = e;
        }
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        System.out.println("V16 jdk remainder: " + failed + " after " + tookMs + " ms");
        assertTrue(failed instanceof SocketTimeoutException, "the connect timed out: " + failed);
        assertTrue(tookMs >= 900 && tookMs < 1_500, "lookup and connect within 1000 ms together: " + tookMs + " ms");
    }

    private static List<String> lookups(String name) {
        return Verify15SlowDnsResolverProvider.LOOKUP_THREADS.stream().filter(s -> s.startsWith(name + "@")).toList();
    }

    private static boolean sendUntil(TcpRaftTransport node, CountDownLatch reached, long withinMs)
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
