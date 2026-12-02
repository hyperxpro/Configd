package io.configd.authn.oidc;

import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.JWKMatcher;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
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
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-16 finding V16-1: a JWKS refresh holds the cache's refresh lock for twice the bound the round-15 fix documents.
 * <p>
 * {@link DeadlineResourceRetriever} bounds one fetch at {@code connectTimeoutMs + readTimeoutMs}, and
 * {@link OidcIssuerConfig} documents that "a JWKS or discovery fetch ends within connectTimeoutMs + readTimeoutMs in
 * all" and that {@code refreshTimeoutMs} "is how long a request waits for a refresh that another request is running".
 * But {@link OidcIssuerConfig#buildJwkSource} also turns on Nimbus's {@code retrying(true)}, and the
 * {@code RetryingJWKSetSource} sits under the cache: a refresh whose fetch hits the deadline fetches once more, under
 * the same lock. The lock is held for {@code 2 x (connect + read)}. A request that arrives during the refresh and whose
 * {@code refreshTimeoutMs} is above the documented bound but below twice it is refused ("Timeout while waiting for
 * cache refresh"), while the refreshing request itself is served the stale keys by the outage-tolerance layer: during
 * an IdP brown-out, outage tolerance serves one request and fails the ones queued behind it. Nothing validates
 * {@code refreshTimeoutMs} against the fetch bound.
 */
@Tag("verify16-finding")
@Timeout(value = 90, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class Verify16JwksRefreshRetryFindingTest {

    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    private ServerSocket listener;

    @AfterEach
    void stop() throws InterruptedException {
        // Bounded (JUnit's @Timeout does not cover lifecycle methods): closes on a daemon thread, waited 10 s.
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

    /**
     * connect 1 s + read 1 s = a documented 2 s bound on a fetch; refreshTimeout 3 s, above it. The IdP answers the
     * first fetch, then drips. Once the 1.5 s TTL has passed, request A refreshes; request B arrives 300 ms later.
     */
    @Test
    void aRequestWaitingLongerThanTheDocumentedFetchBoundIsStillRefusedDuringABrownOut() throws Exception {
        Outcome o = brownOut(3_000L);
        System.out.println("V16-1 refreshTimeout 3000 ms: " + o);
        assertTrue(o.refresherServed(), "the refreshing request is served stale keys (outage tolerance): " + o);
        assertTrue(o.waiterServed(),
                "refreshTimeout 3000 ms exceeds the documented 2000 ms fetch bound, so a request queued behind the "
                        + "refresh is served as the refreshing one is: " + o);
    }

    /** Control: a refreshTimeout above twice the fetch bound serves the queued request too. */
    @Test
    void controlARefreshTimeoutAboveTwiceTheFetchBoundServesTheQueuedRequest() throws Exception {
        Outcome o = brownOut(6_000L);
        System.out.println("V16-1 control refreshTimeout 6000 ms: " + o);
        assertTrue(o.refresherServed() && o.waiterServed(), "both served: " + o);
    }

    record Outcome(Object refresher, long refresherMs, Object waiter, long waiterMs, int fetches) {
        boolean refresherServed() {
            return refresher instanceof List<?> keys && !keys.isEmpty();
        }

        boolean waiterServed() {
            return waiter instanceof List<?> keys && !keys.isEmpty();
        }
    }

    private Outcome brownOut(long refreshTimeoutMs) throws Exception {
        String jwks = new JWKSet(new ECKeyGenerator(Curve.P_256).keyID("k1").generate().toPublicJWK()).toString();
        AtomicInteger fetches = new AtomicInteger();
        startIdp(jwks, fetches);
        // ttl 1.5 s; refreshAhead + refreshTimeout >= ttl turns refresh-ahead off; rate limit 100 ms; outage 60 s.
        OidcIssuerConfig.JwksSettings settings = new OidcIssuerConfig.JwksSettings(
                1_500L, refreshTimeoutMs, 60_000L, 100L, 60_000L, 1_000, 1_000, 65_536);
        JWKSource<SecurityContext> source = OidcIssuerConfig.buildJwkSource(
                URI.create("http://127.0.0.1:" + listener.getLocalPort() + "/jwks").toURL(), settings);
        AtomicReference<Object> warm = new AtomicReference<>();
        Thread w = fetch(source, warm);
        w.join(5_000);
        assertTrue(warm.get() instanceof List<?> keys && !keys.isEmpty(), "the cache is warm: " + warm.get());
        Thread.sleep(1_700); // the TTL passes; the IdP now drips
        AtomicReference<Object> refresher = new AtomicReference<>();
        AtomicReference<Object> waiter = new AtomicReference<>();
        long aStart = System.nanoTime();
        Thread a = fetch(source, refresher);
        Thread.sleep(300);
        long bStart = System.nanoTime();
        Thread b = fetch(source, waiter);
        a.join(15_000);
        long aMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - aStart);
        b.join(15_000);
        long bMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - bStart);
        return new Outcome(refresher.get(), aMs, waiter.get(), bMs, fetches.get());
    }

    private static Thread fetch(JWKSource<SecurityContext> source, AtomicReference<Object> outcome) {
        return Thread.ofPlatform().daemon().name("v16-jwks-caller").start(() -> {
            try {
                outcome.set(source.get(new JWKSelector(new JWKMatcher.Builder().build()), null));
            } catch (Throwable t) {
                outcome.set(t);
            }
        });
    }

    /** Answers the first JWKS fetch at once; every later one announces 60 000 bytes and drips one every 300 ms. */
    private void startIdp(String jwks, AtomicInteger fetches) throws IOException {
        listener = new ServerSocket();
        listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        Thread.ofPlatform().daemon().name("v16-idp").start(() -> {
            try {
                while (true) {
                    Socket s = listener.accept();
                    sockets.add(s);
                    boolean drip = fetches.getAndIncrement() > 0;
                    Thread.ofVirtual().start(() -> serve(s, drip, jwks));
                }
            } catch (IOException closed) {
                // the test is over
            }
        });
    }

    private static void serve(Socket s, boolean drip, String jwks) {
        try {
            InputStream in = s.getInputStream();
            int matched = 0;
            byte[] end = "\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
            for (int b; matched < end.length && (b = in.read()) >= 0; ) {
                matched = b == end[matched] ? matched + 1 : (b == end[0] ? 1 : 0);
            }
            OutputStream out = s.getOutputStream();
            if (!drip) {
                byte[] body = jwks.getBytes(StandardCharsets.UTF_8);
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + body.length
                        + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.write(body);
                out.flush();
                return;
            }
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 60000\r\n"
                    + "Connection: close\r\n\r\n{").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (System.nanoTime() < until) {
                Thread.sleep(300);
                out.write(' ');
                out.flush();
            }
        } catch (IOException | InterruptedException over) {
            // the client gave up, or the test is over
        }
    }
}
