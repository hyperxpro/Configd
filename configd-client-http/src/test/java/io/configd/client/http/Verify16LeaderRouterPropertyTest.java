package io.configd.client.http;

import io.configd.client.RetryPolicy;
import io.configd.client.UnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ProtocolException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-16 properties of {@link LeaderRouter}'s per-attempt deadline and body cap: a cancelled exchange closes its
 * connection and does not poison the next request, a chunked body over the cap and an oversized header block fail the
 * attempt cleanly, and many timed-out attempts neither leave connections open nor grow the client's threads.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class Verify16LeaderRouterPropertyTest {

    private static final String OK = "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n"
            + "X-Config-Version: 1\r\nContent-Length: 2\r\n\r\nok";

    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    private ServerSocket listener;
    private ConfigdHttpClient client;

    @AfterEach
    void stop() throws InterruptedException {
        List<Socket> toClose = new ArrayList<>(sockets);
        ServerSocket l = listener;
        ConfigdHttpClient c = client;
        Thread closer = Thread.ofPlatform().daemon().start(() -> {
            for (Socket s : toClose) {
                try {
                    s.setSoLinger(true, 0);
                    s.close();
                } catch (IOException ignored) {
                }
            }
            if (l != null) {
                try {
                    l.close();
                } catch (IOException ignored) {
                }
            }
            if (c != null) {
                c.close();
            }
        });
        closer.join(10_000);
        assertTrue(!closer.isAlive(), "teardown did not finish within 10 s");
    }

    interface Behaviour {
        /** Serves request number {@code n} (from 0, across connections) on {@code s}; returns false to stop. */
        boolean serve(int n, Socket s, InputStream in, OutputStream out) throws IOException, InterruptedException;
    }

    private void startNode(Behaviour behaviour, AtomicInteger connections, AtomicInteger closed) throws IOException {
        listener = new ServerSocket();
        listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        AtomicInteger requests = new AtomicInteger();
        Thread.ofPlatform().daemon().name("v16-node").start(() -> {
            try {
                while (true) {
                    Socket s = listener.accept();
                    sockets.add(s);
                    connections.incrementAndGet();
                    Thread.ofVirtual().start(() -> {
                        try {
                            InputStream in = s.getInputStream();
                            OutputStream out = s.getOutputStream();
                            while (readRequestHead(in)) {
                                if (!behaviour.serve(requests.getAndIncrement(), s, in, out)) {
                                    return;
                                }
                            }
                            closed.incrementAndGet(); // EOF from the client
                        } catch (IOException e) {
                            closed.incrementAndGet();
                        } catch (InterruptedException over) {
                            // the test is over
                        }
                    });
                }
            } catch (IOException over) {
                // the test is over
            }
        });
    }

    private ConfigdHttpClient client(Duration requestTimeout, int attempts) {
        return ConfigdHttpClient.builder()
                .endpoints(NodeEndpoints.of(URI.create("http://127.0.0.1:" + listener.getLocalPort())))
                .allowPlaintext(true)
                .connectTimeout(Duration.ofSeconds(2))
                .requestTimeout(requestTimeout)
                .retryPolicy(new RetryPolicy(Duration.ofMillis(2), Duration.ofMillis(10), attempts))
                .build();
    }

    private Object get(ConfigdHttpClient c, long joinMs) throws InterruptedException {
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread caller = Thread.ofPlatform().daemon().start(() -> {
            try {
                outcome.set(c.blocking().get("app/key", GetOptions.defaults()));
            } catch (Throwable t) {
                outcome.set(t);
            }
        });
        caller.join(joinMs);
        assertTrue(!caller.isAlive(), "the call ended within " + joinMs + " ms");
        return outcome.get();
    }

    /** The first exchange stalls mid-body and is cancelled; the next request is answered, on a fresh connection. */
    @Test
    void aCancelledExchangeClosesItsConnectionAndTheNextRequestSucceeds() throws Exception {
        AtomicInteger connections = new AtomicInteger();
        AtomicInteger closed = new AtomicInteger();
        startNode((n, s, in, out) -> {
            if (n == 0) {
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nX-Config-Version: 1\r\n"
                        + "Content-Length: 4096\r\n\r\nxx").getBytes(StandardCharsets.US_ASCII));
                out.flush();
                return true; // waits for the next request head: an EOF or a reset ends it
            }
            out.write(OK.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            return true;
        }, connections, closed);
        client = client(Duration.ofMillis(800), 1);
        Object first = get(client, 8_000);
        assertInstanceOf(UnavailableException.class, first, "the stalled body fails the attempt");
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (closed.get() == 0 && System.nanoTime() < until) {
            Thread.sleep(10);
        }
        assertEquals(1, closed.get(), "the cancelled exchange's connection is closed");
        Object second = get(client, 8_000);
        System.out.println("V16 LR pool: second=" + second + " connections=" + connections.get());
        assertTrue(!(second instanceof Throwable), "the next request is answered: " + second);
        assertEquals(2, connections.get(), "the next request went out on a fresh connection");
    }

    /** A chunked body (no Content-Length) longer than the cap fails the attempt with the cap's IOException. */
    @Test
    void aChunkedBodyOverTheCapFailsTheAttempt() throws Exception {
        AtomicInteger connections = new AtomicInteger();
        AtomicInteger closed = new AtomicInteger();
        AtomicInteger sentChunks = new AtomicInteger();
        startNode((n, s, in, out) -> {
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nX-Config-Version: 1\r\n"
                    + "Transfer-Encoding: chunked\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            byte[] chunk = new byte[64 * 1024];
            byte[] head = (Integer.toHexString(chunk.length) + "\r\n").getBytes(StandardCharsets.US_ASCII);
            for (int i = 0; i < 1_000; i++) { // 64 MiB at most
                out.write(head);
                out.write(chunk);
                out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                sentChunks.incrementAndGet();
            }
            out.flush();
            return false;
        }, connections, closed);
        client = client(Duration.ofSeconds(20), 1);
        long start = System.nanoTime();
        Object outcome = get(client, 30_000);
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        System.out.println("V16 LR chunked: " + outcome + " after " + tookMs + " ms, " + sentChunks.get()
                + " chunks of 64 KiB written");
        UnavailableException u = assertInstanceOf(UnavailableException.class, outcome);
        assertInstanceOf(IOException.class, u.getCause(), "failed by the cap: " + u);
        assertTrue(!(u.getCause() instanceof java.net.http.HttpTimeoutException), "not by the timeout: " + u);
        assertTrue(sentChunks.get() < 200, "the client stopped reading near the 2 MiB cap: " + sentChunks.get());
    }

    /** A header block far over any sane size fails the attempt with a protocol error, not after the timeout. */
    @Test
    void anOversizedHeaderBlockFailsTheAttemptCleanly() throws Exception {
        AtomicInteger connections = new AtomicInteger();
        AtomicInteger closed = new AtomicInteger();
        AtomicInteger sentHeaders = new AtomicInteger();
        startNode((n, s, in, out) -> {
            out.write("HTTP/1.1 200 OK\r\nX-Config-Version: 1\r\n".getBytes(StandardCharsets.US_ASCII));
            String filler = "X-Filler-%d: " + "a".repeat(1_000) + "\r\n";
            for (int i = 0; i < 20_000; i++) { // 20 MB at most
                out.write(String.format(filler, i).getBytes(StandardCharsets.US_ASCII));
                sentHeaders.incrementAndGet();
            }
            out.write("Content-Length: 2\r\n\r\nok".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            return false;
        }, connections, closed);
        client = client(Duration.ofSeconds(20), 1);
        long start = System.nanoTime();
        Object outcome = get(client, 30_000);
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        System.out.println("V16 LR headers: " + outcome + " cause " + (outcome instanceof Throwable t
                ? t.getCause() : null) + " after " + tookMs + " ms, " + sentHeaders.get() + " headers written");
        UnavailableException u = assertInstanceOf(UnavailableException.class, outcome);
        assertInstanceOf(ProtocolException.class, u.getCause(), "a protocol error: " + u.getCause());
        assertTrue(tookMs < 10_000, "well before the 20 s request timeout: " + tookMs + " ms");
    }

    /** Thirty attempts that each time out mid-body: every connection closed, the JVM's thread count flat. */
    @Test
    void manyTimedOutAttemptsLeakNeitherConnectionsNorThreads() throws Exception {
        AtomicInteger connections = new AtomicInteger();
        AtomicInteger closed = new AtomicInteger();
        startNode((n, s, in, out) -> {
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nX-Config-Version: 1\r\n"
                    + "Content-Length: 4096\r\n\r\nxx").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            return true;
        }, connections, closed);
        client = client(Duration.ofMillis(200), 1);
        get(client, 8_000); // warm: the client's selector and executor threads exist
        var threads = ManagementFactory.getThreadMXBean();
        int before = threads.getThreadCount();
        int n = 30;
        for (int i = 0; i < n; i++) {
            assertInstanceOf(UnavailableException.class, get(client, 8_000));
        }
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (closed.get() < n + 1 && System.nanoTime() < until) {
            Thread.sleep(20);
        }
        Thread.sleep(500);
        int after = threads.getThreadCount();
        System.out.println("V16 LR leak: threads " + before + " -> " + after + ", connections " + connections.get()
                + ", closed " + closed.get() + ", peak " + threads.getPeakThreadCount());
        assertEquals(n + 1, closed.get(), "every timed-out exchange's connection is closed");
        assertTrue(after - before <= 4, "the platform thread count stays flat: " + before + " -> " + after);
    }

    /** Reads one request head; false at EOF. A GET carries no body. */
    private static boolean readRequestHead(InputStream in) throws IOException {
        int matched = 0;
        byte[] end = "\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        boolean any = false;
        int b;
        while (matched < end.length) {
            try {
                b = in.read();
            } catch (SocketTimeoutException e) {
                continue;
            }
            if (b < 0) {
                return false;
            }
            any = true;
            matched = b == end[matched] ? matched + 1 : (b == end[0] ? 1 : 0);
        }
        return any;
    }
}
