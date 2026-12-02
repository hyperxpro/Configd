package io.configd.authn.oidc;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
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
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression test for round-18 finding V18-1: an interrupted caller starts no fetch, neither the retry after a failed
 * first attempt nor a first attempt when it is already interrupted on entry.
 * <p>
 * The interrupt is placed exactly between the attempts. The first attempt fails with an {@link IOException} whose
 * {@code toString()} interrupts the thread calling it when that thread is the caller: {@code FutureTask.report} builds
 * the {@code ExecutionException} on the caller's thread, after the first fetch has completed, and that constructor calls
 * {@code cause.toString()}. So the interrupt lands after attempt 1 is over and before {@code retrieveResource} decides
 * to retry. The URL's handler opens the real connection to a loopback IdP from the second call on, so the test sees
 * both whether the retry's fetcher thread ran and whether the IdP received a request from it.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class Verify18RetryAfterInterruptFindingTest {

    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    private final AtomicInteger idpRequests = new AtomicInteger();
    private ServerSocket listener;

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

    /** Fails the first attempt; interrupts the caller when the caller stringifies it. */
    static final class InterruptingFailure extends IOException {
        private final transient Thread caller;

        InterruptingFailure(Thread caller) {
            super("HTTP 503: Service Unavailable");
            this.caller = caller;
        }

        @Override
        public String toString() {
            if (Thread.currentThread() == caller) {
                caller.interrupt();
            }
            return super.toString();
        }
    }

    @Test
    void aCallerInterruptedBetweenAttemptsStartsNoRetry() throws Exception {
        startIdp();
        URL real = URI.create("http://127.0.0.1:" + listener.getLocalPort() + "/jwks").toURL();
        int rounds = 30;
        int retryThreadsRun = 0;
        int retriesReachingIdp = 0;
        int retryFetchersAlive = 0;
        List<String> outcomes = new ArrayList<>();
        for (int i = 0; i < rounds; i++) {
            AtomicInteger opens = new AtomicInteger();
            List<Thread> retryFetchers = new CopyOnWriteArrayList<>();
            AtomicReference<Thread> callerRef = new AtomicReference<>();
            URL traced = new URL(null, real.toString(), new URLStreamHandler() {
                @Override
                protected URLConnection openConnection(URL u) throws IOException {
                    if (opens.getAndIncrement() == 0) {
                        throw new InterruptingFailure(callerRef.get());
                    }
                    retryFetchers.add(Thread.currentThread());
                    return real.openConnection();
                }
            });
            int idpBefore = idpRequests.get();
            AtomicReference<Object> result = new AtomicReference<>();
            AtomicReference<Boolean> stillInterrupted = new AtomicReference<>();
            DeadlineResourceRetriever r = new DeadlineResourceRetriever(2_000, 3_000, 65_536);
            Thread caller = Thread.ofPlatform().unstarted(() -> {
                try {
                    result.set(r.retrieveResource(traced));
                } catch (Throwable t) {
                    result.set(t);
                }
                stillInterrupted.set(Thread.currentThread().isInterrupted());
            });
            callerRef.set(caller);
            caller.start();
            caller.join(10_000);
            assertTrue(!caller.isAlive(), "the caller returns");
            Thread.sleep(300); // let a started retry reach the IdP, or end
            for (Thread t : retryFetchers) {
                t.join(2_000);
                if (t.isAlive()) {
                    retryFetchersAlive++;
                }
            }
            if (opens.get() > 1) {
                retryThreadsRun++;
            }
            int reached = idpRequests.get() - idpBefore;
            retriesReachingIdp += reached;
            Object res = result.get();
            outcomes.add((res instanceof Throwable t ? t.getClass().getSimpleName() : "OK") + "/opens=" + opens.get()
                    + "/idp=" + reached + "/interrupted=" + stillInterrupted.get());
        }
        System.out.println("V18 Q3 rounds=" + rounds + " retryThreadsRun=" + retryThreadsRun + " retriesReachingIdp="
                + retriesReachingIdp + " retryFetchersAliveAfter2s=" + retryFetchersAlive + " " + outcomes);
        assertEquals(0, retryFetchersAlive, "no retry fetcher outlives the interrupted call");
        assertEquals(0, retriesReachingIdp,
                "a caller interrupted after the first attempt failed must not send the IdP a retry request");
        assertEquals(0, retryThreadsRun, "a caller interrupted after the first attempt failed must not start a retry");
    }

    /**
     * The same gap one step earlier, in {@code attempt} itself (it predates the retry): a caller that is already
     * interrupted when it calls {@code retrieveResource} gets an {@code InterruptedIOException}, but the fetch thread
     * has been started first and its request reaches the IdP.
     */
    @Test
    void aCallerAlreadyInterruptedSendsTheIdpNoRequest() throws Exception {
        startIdp();
        URL real = URI.create("http://127.0.0.1:" + listener.getLocalPort() + "/jwks").toURL();
        int rounds = 30;
        int reachedIdp = 0;
        List<String> outcomes = new ArrayList<>();
        for (int i = 0; i < rounds; i++) {
            int before = idpRequests.get();
            AtomicReference<Object> result = new AtomicReference<>();
            DeadlineResourceRetriever r = new DeadlineResourceRetriever(2_000, 3_000, 65_536);
            Thread caller = Thread.ofPlatform().start(() -> {
                Thread.currentThread().interrupt();
                try {
                    result.set(r.retrieveResource(real));
                } catch (Throwable t) {
                    result.set(t);
                }
            });
            caller.join(10_000);
            Thread.sleep(300);
            int reached = idpRequests.get() - before;
            reachedIdp += reached;
            Object res = result.get();
            outcomes.add((res instanceof Throwable t ? t.getClass().getSimpleName() : "OK") + "/idp=" + reached);
        }
        System.out.println("V18 Q3b pre-interrupted rounds=" + rounds + " reachedIdp=" + reachedIdp + " " + outcomes);
        assertEquals(0, reachedIdp, "an already-interrupted caller must not send the IdP a request");
    }

    private void startIdp() throws IOException {
        listener = new ServerSocket();
        listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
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
        try (s) {
            InputStream in = s.getInputStream();
            int matched = 0;
            byte[] end = "\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
            for (int b; matched < end.length && (b = in.read()) >= 0; ) {
                matched = b == end[matched] ? matched + 1 : (b == end[0] ? 1 : 0);
            }
            if (matched < end.length) {
                return; // closed before a full request
            }
            idpRequests.incrementAndGet();
            byte[] body = "{\"keys\":[]}".getBytes(StandardCharsets.US_ASCII);
            OutputStream out = s.getOutputStream();
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + body.length
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(body);
            out.flush();
        } catch (IOException over) {
            // the client gave up
        }
    }
}
