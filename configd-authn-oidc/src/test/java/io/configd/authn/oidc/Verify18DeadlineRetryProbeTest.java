package io.configd.authn.oidc;

import com.nimbusds.jose.util.Resource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-18 probes of the in-deadline retry in {@link DeadlineResourceRetriever}. These measure and print; they assert
 * only what the change promises (the total bound, no retry of a slow failure, discovery absorbing one blip, no leak).
 * Anything that looked like a defect is in a {@code Verify18*FindingTest}.
 */
@Timeout(value = 180, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class Verify18DeadlineRetryProbeTest {

    /** What the scripted IdP does with request number {@code n} (0-based), after reading its request head. */
    interface Behaviour {
        void serve(int n, Socket s, OutputStream out) throws Exception;
    }

    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicInteger closedSeen = new AtomicInteger();
    private final AtomicLong bodyBytesWritten = new AtomicLong();
    private final List<Long> requestTimes = new CopyOnWriteArrayList<>();
    private ServerSocket listener;
    private volatile Behaviour behaviour;

    @AfterEach
    void stop() throws InterruptedException {
        List<Socket> toClose = new ArrayList<>(sockets);
        ServerSocket l = listener;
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
        });
        closer.join(10_000);
        assertTrue(!closer.isAlive(), "teardown did not finish within 10 s");
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Q1: total bound
    // ---------------------------------------------------------------------------------------------------------------

    @Test
    void aFirstAttemptFailingJustBeforeHalfThenAStalledRetryEndsWithinOneDeadline() throws Exception {
        // connect 400 + read 600 = 1000 ms. The retry's stall is a drip (one byte per 100 ms), so neither the read
        // timeout nor anything but the deadline ends it.
        int connect = 400;
        int read = 600;
        long d = connect + read;
        List<Long> elapsed = new ArrayList<>();
        for (long failAt : new long[] {300, 400, 450, 480, 490}) {
            requests.set(0);
            behaviour = (n, s, out) -> {
                if (n == 0) {
                    Thread.sleep(failAt);
                    status(out, "503 Service Unavailable", "down");
                } else {
                    drip(out);
                }
            };
            startIdpIfNeeded();
            DeadlineResourceRetriever r = new DeadlineResourceRetriever(connect, read, 65_536);
            long t0 = System.nanoTime();
            IOException e = assertThrows(IOException.class, () -> r.retrieveResource(url()));
            long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            elapsed.add(ms);
            System.out.println("V18 Q1 failAt=" + failAt + " elapsed=" + ms + " requests=" + requests.get() + " -> "
                    + e.getClass().getSimpleName() + ": " + e.getMessage() + " suppressed="
                    + List.of(e.getSuppressed()).stream().map(x -> x.getClass().getSimpleName()).toList());
            assertTrue(ms <= d + 300, "first+retry must end within one deadline (+300 ms slack): " + ms + " ms");
        }
        System.out.println("V18 Q1 elapsed per failAt " + elapsed);
    }

    @Test
    void aFirstAttemptFailingPastHalfIsNotRetried() throws Exception {
        behaviour = (n, s, out) -> {
            Thread.sleep(n == 0 ? 560 : 0);
            status(out, "503 Service Unavailable", "down");
        };
        startIdpIfNeeded();
        DeadlineResourceRetriever r = new DeadlineResourceRetriever(400, 600, 65_536);
        long t0 = System.nanoTime();
        assertThrows(IOException.class, () -> r.retrieveResource(url()));
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        System.out.println("V18 Q1b fail at 560/1000: elapsed=" + ms + " requests=" + requests.get());
        assertEquals(1, requests.get(), "no retry with less than half the deadline left");
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Q2: what is retried
    // ---------------------------------------------------------------------------------------------------------------

    @Test
    void whichFastFailuresAreRetried() throws Exception {
        startIdpIfNeeded();
        String big = "x".repeat(4_096);
        String[][] cases = {
                {"404 Not Found", "nope"},
                {"401 Unauthorized", "who"},
                {"403 Forbidden", "no"},
                {"429 Too Many Requests", "slow down"},
                {"503 Service Unavailable", "down"},
                {"200 OK", big},                       // over the 1024-byte limit
                {"200 OK", "<html>not json</html>"},  // a non-JSON 200
                {"302 Found", ""},                    // redirect to http://127.0.0.1:1/ (refused)
        };
        List<String> report = new ArrayList<>();
        for (String[] c : cases) {
            requests.set(0);
            bodyBytesWritten.set(0);
            behaviour = (n, s, out) -> {
                if (c[0].startsWith("302")) {
                    out.write(("HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:1/x\r\nContent-Length: 0\r\n"
                            + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                } else {
                    status(out, c[0], c[1]);
                }
            };
            DeadlineResourceRetriever r = new DeadlineResourceRetriever(400, 600, 1_024);
            String outcome;
            try {
                Resource res = r.retrieveResource(url());
                outcome = "OK(" + res.getContent().length() + " chars)";
            } catch (IOException e) {
                outcome = e.getClass().getSimpleName() + ": " + e.getMessage();
            }
            Thread.sleep(100);
            report.add(c[0] + " len=" + c[1].length() + " -> requests=" + requests.get() + " bodyBytesWritten="
                    + bodyBytesWritten.get() + " outcome=" + outcome);
        }
        report.forEach(l -> System.out.println("V18 Q2 " + l));
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Q4: thread / socket leak over 50 fast failures then 50 stalls
    // ---------------------------------------------------------------------------------------------------------------

    @Test
    void fiftyFastFailuresThenFiftyStallsLeakNoThreadAndNoConnection() throws Exception {
        int connect = 100;
        int read = 200;
        AtomicInteger phase = new AtomicInteger(0); // 0 fast 503, 1 drip, 2 silent stall
        behaviour = (n, s, out) -> {
            switch (phase.get()) {
                case 0 -> status(out, "503 Service Unavailable", "down");
                case 1 -> drip(out);
                default -> awaitClose(s);
            }
        };
        startIdpIfNeeded();
        // Fetcher threads are recorded through a URL handler that opens the real connection to the IdP.
        List<Thread> fetchers = new CopyOnWriteArrayList<>();
        URL real = url();
        URL traced = new URL(null, real.toString(), new URLStreamHandler() {
            @Override
            protected URLConnection openConnection(URL u) throws IOException {
                fetchers.add(Thread.currentThread());
                return real.openConnection();
            }
        });
        Thread.sleep(500);
        int platformBefore = Thread.getAllStackTraces().size();
        long mxBefore = ManagementFactory.getThreadMXBean().getThreadCount();
        DeadlineResourceRetriever r = new DeadlineResourceRetriever(connect, read, 65_536);

        int[] counts = new int[3];
        String[] lastErr = new String[3];
        for (int p = 0; p < 3; p++) {
            phase.set(p);
            int before = requests.get();
            for (int i = 0; i < 50; i++) {
                try {
                    r.retrieveResource(traced);
                } catch (IOException e) {
                    counts[p]++;
                    lastErr[p] = e.getClass().getSimpleName() + ": " + e.getMessage();
                }
            }
            System.out.println("V18 Q4 phase " + p + ": failures=" + counts[p] + " requests=" + (requests.get() - before)
                    + " last=" + lastErr[p]);
        }
        long deadlineAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadlineAt
                && (closedSeen.get() < requests.get() || fetchers.stream().anyMatch(Thread::isAlive))) {
            Thread.sleep(50);
        }
        long alive = fetchers.stream().filter(Thread::isAlive).count();
        int platformAfter = Thread.getAllStackTraces().size();
        long mxAfter = ManagementFactory.getThreadMXBean().getThreadCount();
        System.out.println("V18 Q4 requests=" + requests.get() + " closedSeenByIdp=" + closedSeen.get()
                + " fetcherThreads=" + fetchers.size() + " aliveFetchers=" + alive + " platformThreads "
                + platformBefore + "->" + platformAfter + " mxThreads " + mxBefore + "->" + mxAfter);
        assertEquals(150, counts[0] + counts[1] + counts[2]);
        assertEquals(requests.get(), closedSeen.get(), "every IdP connection is closed by the client");
        assertEquals(0, alive, "no fetcher virtual thread outlives its fetch");
        assertEquals(fetchers.size(), requests.get(), "each fetcher thread made one request");
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Q5: discovery absorbs one blip at boot
    // ---------------------------------------------------------------------------------------------------------------

    @Test
    void discoveryAbsorbsOne503AtBoot() throws Exception {
        startIdpIfNeeded();
        String issuer = "http://127.0.0.1:" + listener.getLocalPort();
        String meta = "{\"issuer\":\"" + issuer + "\",\"jwks_uri\":\"https://idp.example/jwks\"}";
        behaviour = (n, s, out) -> status(out, n == 0 ? "503 Service Unavailable" : "200 OK", n == 0 ? "down" : meta);
        URL jwks = OidcDiscovery.resolveJwksUri(issuer, 2_000, 3_000, 65_536);
        System.out.println("V18 Q5 503 blip: jwks=" + jwks + " requests=" + requests.get() + " gapMs=" + gaps());
        assertEquals("https://idp.example/jwks", jwks.toString());
        assertEquals(2, requests.get());
    }

    @Test
    void discoveryAbsorbsOneResetAtBoot() throws Exception {
        startIdpIfNeeded();
        String issuer = "http://127.0.0.1:" + listener.getLocalPort();
        String meta = "{\"issuer\":\"" + issuer + "\",\"jwks_uri\":\"https://idp.example/jwks\"}";
        behaviour = (n, s, out) -> {
            if (n == 0) {
                s.setSoLinger(true, 0);
                s.close();
            } else {
                status(out, "200 OK", meta);
            }
        };
        URL jwks = OidcDiscovery.resolveJwksUri(issuer, 2_000, 3_000, 65_536);
        System.out.println("V18 Q5 reset blip: jwks=" + jwks + " requests=" + requests.get() + " gapMs=" + gaps());
        assertEquals("https://idp.example/jwks", jwks.toString());
    }

    /** A refused connection (the IdP restarting) is retried at once, with no pause: measured, not asserted. */
    @Test
    void discoveryAgainstARefusingPortRetriesImmediately() throws Exception {
        ServerSocket probe = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        int port = probe.getLocalPort();
        probe.close();
        long t0 = System.nanoTime();
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> OidcDiscovery.resolveJwksUri("http://127.0.0.1:" + port, 2_000, 3_000, 65_536));
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        Throwable cause = e.getCause();
        System.out.println("V18 Q5 refused: elapsed=" + ms + " cause=" + cause + " suppressed="
                + List.of(cause.getSuppressed()));
        assertTrue(cause.getSuppressed().length == 1, "the refused fetch was tried twice");
    }

    // ---------------------------------------------------------------------------------------------------------------

    private String gaps() {
        List<Long> g = new ArrayList<>();
        for (int i = 1; i < requestTimes.size(); i++) {
            g.add(TimeUnit.NANOSECONDS.toMillis(requestTimes.get(i) - requestTimes.get(i - 1)));
        }
        return g.toString();
    }

    private URL url() throws Exception {
        return URI.create("http://127.0.0.1:" + listener.getLocalPort() + "/jwks").toURL();
    }

    private void status(OutputStream out, String status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        out.write(("HTTP/1.1 " + status + "\r\nContent-Type: application/json\r\nContent-Length: " + b.length
                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
        for (int off = 0; off < b.length; off += 512) {
            int len = Math.min(512, b.length - off);
            out.write(b, off, len);
            out.flush();
            bodyBytesWritten.addAndGet(len);
        }
    }

    /** Status line and headers one byte per 50 ms, forever, until the client closes. */
    private static void drip(OutputStream out) throws Exception {
        byte[] head = "HTTP/1.1 200 OK\r\nX-Pad: ".getBytes(StandardCharsets.US_ASCII);
        for (byte b : head) {
            out.write(b);
            out.flush();
            Thread.sleep(50);
        }
        while (true) {
            out.write('a');
            out.flush();
            Thread.sleep(50);
        }
    }

    private static void awaitClose(Socket s) throws IOException {
        InputStream in = s.getInputStream();
        while (in.read() >= 0) {
            // discard
        }
        throw new IOException("closed by client");
    }

    private void startIdpIfNeeded() throws IOException {
        if (listener != null) {
            return;
        }
        listener = new ServerSocket();
        listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 200);
        Thread.ofPlatform().daemon().name("v18-idp").start(() -> {
            try {
                while (true) {
                    Socket s = listener.accept();
                    sockets.add(s);
                    Thread.ofVirtual().start(() -> serve(s));
                }
            } catch (IOException closed) {
                // the test is over
            }
        });
    }

    private void serve(Socket s) {
        boolean clientClosed = false;
        try {
            InputStream in = s.getInputStream();
            int matched = 0;
            byte[] end = "\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
            for (int b; matched < end.length && (b = in.read()) >= 0; ) {
                matched = b == end[matched] ? matched + 1 : (b == end[0] ? 1 : 0);
            }
            int n = requests.getAndIncrement();
            requestTimes.add(System.nanoTime());
            behaviour.serve(n, s, s.getOutputStream());
            // a finished response: wait for the client's close
            s.shutdownOutput();
            while (in.read() >= 0) {
                // discard
            }
            clientClosed = true;
        } catch (Exception e) {
            clientClosed = true; // write or read failed: the client closed or reset
        } finally {
            if (clientClosed) {
                closedSeen.incrementAndGet();
            }
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }
}
