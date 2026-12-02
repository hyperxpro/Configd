package io.configd.transport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link BoundedConnect} keeps a name lookup within the connect timeout, using the test resolver of
 * {@link Verify15SlowDnsResolverProvider} (names under {@code .v15-slow.invalid} take 10 s to fail, names under
 * {@code .v15-fast.invalid} fail at once).
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BoundedConnectTest {

    @Test
    void aLookupTheResolverDoesNotAnswerIsGivenUpAtTheTimeout() throws Exception {
        String slow = "slow-" + System.nanoTime() + Verify15SlowDnsResolverProvider.SLOW_SUFFIX;
        long start = System.nanoTime();
        try (Socket s = new Socket()) {
            assertThrows(SocketTimeoutException.class, () -> BoundedConnect.connect(s, slow, 9, 500));
        }
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(tookMs >= 450 && tookMs < 3_000, "given up at the 500 ms timeout, after " + tookMs + " ms");
    }

    @Test
    void anAsyncLookupTheResolverDoesNotAnswerFailsAtTheTimeout() throws Exception {
        String slow = "slow-async-" + System.nanoTime() + Verify15SlowDnsResolverProvider.SLOW_SUFFIX;
        long start = System.nanoTime();
        CompletableFuture<InetSocketAddress> lookup = BoundedConnect.resolveAsync(slow, 9, 500);
        ExecutionException failed = assertThrows(ExecutionException.class, () -> lookup.get(5, TimeUnit.SECONDS));
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertInstanceOf(SocketTimeoutException.class, failed.getCause());
        assertTrue(tookMs >= 450 && tookMs < 3_000, "given up at the 500 ms timeout, after " + tookMs + " ms");
    }

    @Test
    void aNameThatDoesNotExistFailsAsAnUnknownHost() throws Exception {
        String missing = "missing-" + System.nanoTime() + Verify15SlowDnsResolverProvider.FAST_SUFFIX;
        try (Socket s = new Socket()) {
            assertThrows(UnknownHostException.class, () -> BoundedConnect.connect(s, missing, 9, 1_000));
        }
        ExecutionException failed = assertThrows(ExecutionException.class,
                () -> BoundedConnect.resolveAsync(missing, 9, 1_000).get(5, TimeUnit.SECONDS));
        assertInstanceOf(UnknownHostException.class, failed.getCause());
    }

    @Test
    void aNameThatResolvesConnectsAndKeepsTheHostName() throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("localhost"));
             Socket s = new Socket()) {
            BoundedConnect.connect(s, "localhost", listener.getLocalPort(), 1_000);
            assertTrue(s.isConnected());
            InetSocketAddress resolved = BoundedConnect.resolve("localhost", listener.getLocalPort(), 1_000);
            assertEquals("localhost", resolved.getHostString(), "the host name is kept for SNI and identification");
            assertEquals(resolved, BoundedConnect.resolveAsync("localhost", listener.getLocalPort(), 1_000)
                    .get(5, TimeUnit.SECONDS));
        }
    }
}
