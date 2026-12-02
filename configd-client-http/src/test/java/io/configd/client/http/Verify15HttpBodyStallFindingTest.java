package io.configd.client.http;

import io.configd.client.RetryPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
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
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V15-1: {@code ConfigdHttpClient.requestTimeout} does not bound the response body.
 * <p>
 * {@link LeaderRouter#send} sets {@code HttpRequest.timeout(requestTimeout)} and calls {@code HttpClient.send} with
 * {@code BodyHandlers.ofByteArray()}. The JDK cancels the request timer once the response <em>headers</em> arrive
 * ({@code MultiExchange.responseAsyncImpl}, step 5 {@code cancelTimer()}), and the client sets no read timeout, so a
 * node that answers the headers and then sends the body a byte at a time, or not at all, holds the call for as long as
 * it likes: no attempt budget, retry or deadline of RFC 05 R6-3 ever runs. The test gives the client a 1 s request
 * timeout and a single attempt and expects the call to end within 8 s; it does not.
 */
@Tag("verify15-finding")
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
        startStallingNode(drip, bodyBytesSent);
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

    /** Answers each request with a 200 and a 4 KiB Content-Length, then a body byte every 200 ms or none at all. */
    private void startStallingNode(boolean drip, AtomicLong bodyBytesSent) throws IOException {
        listener = new ServerSocket();
        listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        Thread.ofPlatform().daemon().name("v15-stalling-node").start(() -> {
            try {
                while (true) {
                    Socket s = listener.accept();
                    sockets.add(s);
                    Thread.ofVirtual().start(() -> serve(s, drip, bodyBytesSent));
                }
            } catch (IOException closed) {
                // the test is over
            }
        });
    }

    private static void serve(Socket s, boolean drip, AtomicLong bodyBytesSent) {
        try {
            InputStream in = s.getInputStream();
            // Read the request head (a GET has no body).
            int matched = 0;
            byte[] end = "\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
            for (int b; matched < end.length && (b = in.read()) >= 0; ) {
                matched = b == end[matched] ? matched + 1 : (b == end[0] ? 1 : 0);
            }
            OutputStream out = s.getOutputStream();
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nX-Config-Version: 1\r\n"
                    + "Content-Length: 4096\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
            while (System.nanoTime() < until) {
                if (drip) {
                    out.write('x');
                    out.flush();
                    bodyBytesSent.incrementAndGet();
                }
                Thread.sleep(200);
            }
        } catch (IOException | InterruptedException over) {
            // the client gave up, or the test is over
        }
    }
}
