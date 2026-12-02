package io.configd.client.http;

import io.configd.client.RetryPolicy;
import io.configd.client.UnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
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
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression test for round-15 finding V15-1: {@code ConfigdHttpClient.requestTimeout} bounds each attempt's whole
 * exchange, response body included.
 * <p>
 * The JDK cancels {@code HttpRequest.timeout} once the response <em>headers</em> arrive
 * ({@code MultiExchange.responseAsyncImpl}, {@code cancelTimer()}), so {@link LeaderRouter} waits for the complete
 * response against its own deadline and cancels the exchange when it passes. A node that answers the headers and then
 * sends the body a byte at a time, or not at all, is given up at the request timeout, the attempt counts as failed
 * under the retry policy (RFC 05 R6-3), and the node sees its connection closed rather than left open. A body longer
 * than {@link LeaderRouter#MAX_RESPONSE_BYTES} fails the attempt as well.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class Verify15HttpBodyStallFindingTest {

    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    private ServerSocket listener;
    private ConfigdHttpClient client;

    @AfterEach
    void stop() throws InterruptedException {
        // Bounded (JUnit's @Timeout does not cover lifecycle methods): closes on a daemon thread, waited 10 s.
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

    @ParameterizedTest(name = "drip={0}")
    @ValueSource(booleans = {false, true})
    void aNodeThatStallsTheBodyIsGivenUpAtTheRequestTimeout(boolean drip) throws Exception {
        AtomicLong bodyBytesSent = new AtomicLong();
        AtomicLong closedAtNanos = new AtomicLong();
        startStallingNode(drip, bodyBytesSent, closedAtNanos);
        client = ConfigdHttpClient.builder()
                .endpoints(NodeEndpoints.of(URI.create("http://127.0.0.1:" + listener.getLocalPort())))
                .allowPlaintext(true)
                .connectTimeout(Duration.ofSeconds(1))
                .requestTimeout(Duration.ofSeconds(1))
                .retryPolicy(new RetryPolicy(Duration.ofMillis(2), Duration.ofMillis(10), 1))
                .build();
        AtomicReference<Object> outcome = new AtomicReference<>();
        long start = System.nanoTime();
        Thread caller = Thread.ofPlatform().daemon().name("v15-http-caller").start(() -> {
            try {
                outcome.set(client.blocking().get("app/key", GetOptions.defaults()));
            } catch (Throwable t) {
                outcome.set(t);
            }
        });
        caller.join(8_000);
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        String detail = "drip=" + drip + ": after " + tookMs + " ms the call " + (caller.isAlive()
                ? "is still blocked" : "ended with " + outcome.get()) + "; the node sent " + bodyBytesSent.get()
                + " body bytes of 4096";
        System.out.println("V15-1 " + detail);
        assertTrue(!caller.isAlive(), "a 1 s request timeout, 1 attempt, ends the call within 8 s: " + detail);
        assertInstanceOf(UnavailableException.class, outcome.get(), "the timed-out attempt exhausts the budget");
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (closedAtNanos.get() == 0L && System.nanoTime() < until) {
            Thread.sleep(20);
        }
        assertTrue(closedAtNanos.get() != 0L, "the abandoned exchange's connection is closed: " + detail);
    }

    /** A node that answers with a body longer than the cap fails the attempt rather than being read in full. */
    @Test
    void aBodyLongerThanTheCapFailsTheAttempt() throws Exception {
        int length = LeaderRouter.MAX_RESPONSE_BYTES + 64 * 1024;
        listener = new ServerSocket();
        listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        Thread.ofPlatform().daemon().name("v15-oversize-node").start(() -> {
            try {
                while (true) {
                    Socket s = listener.accept();
                    sockets.add(s);
                    Thread.ofVirtual().start(() -> {
                        try {
                            readRequestHead(s.getInputStream());
                            OutputStream out = s.getOutputStream();
                            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n"
                                    + "X-Config-Version: 1\r\nContent-Length: " + length + "\r\n\r\n")
                                    .getBytes(StandardCharsets.US_ASCII));
                            out.write(new byte[length]);
                            out.flush();
                        } catch (IOException over) {
                            // the client gave up, or the test is over
                        }
                    });
                }
            } catch (IOException closed) {
                // the test is over
            }
        });
        client = ConfigdHttpClient.builder()
                .endpoints(NodeEndpoints.of(URI.create("http://127.0.0.1:" + listener.getLocalPort())))
                .allowPlaintext(true)
                .connectTimeout(Duration.ofSeconds(5))
                .requestTimeout(Duration.ofSeconds(20))
                .retryPolicy(new RetryPolicy(Duration.ofMillis(2), Duration.ofMillis(10), 1))
                .build();
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread caller = Thread.ofPlatform().daemon().start(() -> {
            try {
                outcome.set(client.blocking().get("app/key", GetOptions.defaults()));
            } catch (Throwable t) {
                outcome.set(t);
            }
        });
        caller.join(30_000);
        assertTrue(!caller.isAlive(), "the call ended");
        UnavailableException failed = assertInstanceOf(UnavailableException.class, outcome.get(),
                "a " + length + "-byte body fails the attempt");
        assertInstanceOf(IOException.class, failed.getCause(), "failed by the body cap: " + failed);
    }

    /** Control: a node that stalls before its headers is given up at the 1 s request timeout. */
    @org.junit.jupiter.api.Test
    void controlANodeThatStallsTheHeadersIsGivenUpAtTheRequestTimeout() throws Exception {
        listener = new ServerSocket();
        listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        Thread.ofPlatform().daemon().name("v15-silent-node").start(() -> {
            try {
                while (true) {
                    sockets.add(listener.accept()); // reads nothing, answers nothing
                }
            } catch (IOException closed) {
                // the test is over
            }
        });
        client = ConfigdHttpClient.builder()
                .endpoints(NodeEndpoints.of(URI.create("http://127.0.0.1:" + listener.getLocalPort())))
                .allowPlaintext(true)
                .connectTimeout(Duration.ofSeconds(1))
                .requestTimeout(Duration.ofSeconds(1))
                .retryPolicy(new RetryPolicy(Duration.ofMillis(2), Duration.ofMillis(10), 1))
                .build();
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread caller = Thread.ofPlatform().daemon().start(() -> {
            try {
                outcome.set(client.blocking().get("app/key", GetOptions.defaults()));
            } catch (Throwable t) {
                outcome.set(t);
            }
        });
        caller.join(8_000);
        assertTrue(!caller.isAlive() && outcome.get() instanceof RuntimeException,
                "a header stall ends at the request timeout: " + outcome.get());
    }

    /**
     * Answers each request with a 200 and a 4 KiB Content-Length, then a body byte every 200 ms or none at all, and
     * records when it finds the connection closed by the client.
     */
    private void startStallingNode(boolean drip, AtomicLong bodyBytesSent, AtomicLong closedAtNanos)
            throws IOException {
        listener = new ServerSocket();
        listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        Thread.ofPlatform().daemon().name("v15-stalling-node").start(() -> {
            try {
                while (true) {
                    Socket s = listener.accept();
                    sockets.add(s);
                    Thread.ofVirtual().start(() -> serve(s, drip, bodyBytesSent, closedAtNanos));
                }
            } catch (IOException closed) {
                // the test is over
            }
        });
    }

    private static void serve(Socket s, boolean drip, AtomicLong bodyBytesSent, AtomicLong closedAtNanos) {
        try {
            InputStream in = s.getInputStream();
            readRequestHead(in);
            OutputStream out = s.getOutputStream();
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nX-Config-Version: 1\r\n"
                    + "Content-Length: 4096\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            s.setSoTimeout(200); // the pace of the drip, and how often the node looks for the client's close
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
            while (System.nanoTime() < until) {
                if (drip) {
                    out.write('x');
                    out.flush();
                    bodyBytesSent.incrementAndGet();
                }
                try {
                    if (in.read() < 0) {
                        closedAtNanos.compareAndSet(0L, System.nanoTime());
                        return;
                    }
                } catch (SocketTimeoutException stillOpen) {
                    // nothing from the client: the connection is still open
                }
            }
        } catch (IOException closedOrOver) {
            // the client closed (a write or read failed), or the test is over
            closedAtNanos.compareAndSet(0L, System.nanoTime());
        }
    }

    /** Reads a request head (a GET has no body). */
    private static void readRequestHead(InputStream in) throws IOException {
        int matched = 0;
        byte[] end = "\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        for (int b; matched < end.length && (b = in.read()) >= 0; ) {
            matched = b == end[matched] ? matched + 1 : (b == end[0] ? 1 : 0);
        }
    }
}
