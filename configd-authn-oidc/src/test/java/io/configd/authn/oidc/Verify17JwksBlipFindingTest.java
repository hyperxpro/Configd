package io.configd.authn.oidc;

import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.JWK;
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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-17 verification of PR #117 ({@code retrying(true)} to {@code retrying(false)} in
 * {@link OidcIssuerConfig#buildJwkSource}).
 * <p>
 * Nimbus stacks the source as cache &gt; rate limiter &gt; outage tolerance &gt; (retry) &gt; URL fetch. The rate
 * limiter ({@code RateLimitedJWKSetSource}) admits two calls per {@code rateLimitMillis} window, counted from the first
 * call after the previous window closed, and every fetch passes through it: the cold fill, a TTL refresh, a
 * refresh-ahead, and an unknown-kid refetch. Its refusal, {@code RateLimitReachedException}, is not a
 * {@code JWKSetUnavailableException}, and the limiter sits above outage tolerance, so nothing serves stale keys
 * across it. With retry on, each admitted call got two fetch attempts; with retry off it gets one. A single failed
 * fetch on the second call of a window now spends the window, and the key that call was fetching is refused for the
 * rest of it, although the IdP is healthy again on the very next fetch.
 * <p>
 * The IdP here answers 503 on the scripted fetch numbers and the JWKS otherwise. Requests poll every 100 ms.
 */
@Tag("verify17-finding")
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class Verify17JwksBlipFindingTest {

    /** The production defaults ({@link OidcIssuerConfig#parse}), over plain http to a loopback IdP. */
    private static final OidcIssuerConfig.JwksSettings DEFAULTS = new OidcIssuerConfig.JwksSettings(
            600_000L, 15_000L, 60_000L, 30_000L, 3_600_000L, 2_000, 3_000, 65_536);

    private static final long POLL_MS = 100;

    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    private final AtomicInteger fetches = new AtomicInteger();
    private final Set<Integer> failingFetches = ConcurrentHashMap.newKeySet();
    private final AtomicReference<String> served = new AtomicReference<>();
    private final List<Long> fetchTimes = new CopyOnWriteArrayList<>();
    private ServerSocket listener;

    @AfterEach
    void stop() throws InterruptedException {
        List<Socket> toClose = new ArrayList<>(sockets);
        ServerSocket l = listener;
        Thread closer = Thread.ofPlatform().daemon().start(() -> {
            for (Socket s : toClose) {
                try {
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

    // ------------------------------------------------------------------------------------------------------------
    // Q3: key rotation. The cache was filled less than rateLimit ago (a boot fill, a TTL refresh, a refresh-ahead or
    // any earlier unknown-kid refetch opened the window), a token signed with the new kid arrives, and its refetch
    // fails once. Retry on: the retry fetches the new set, the token is accepted at once. Retry off: the window's
    // second call is spent, and the new kid is refused until the window reopens (default 30 s).
    // ------------------------------------------------------------------------------------------------------------

    @Test
    void aRotatedKeyIsAcceptedOnTheNextRequestAfterOneFailedRefetch() throws Exception {
        JWK k1 = ecKey("k1");
        JWK k2 = ecKey("k2");
        served.set(new JWKSet(k1).toString());
        startIdp();
        JWKSource<SecurityContext> source = source(DEFAULTS);
        assertTrue(select(source, "k1") instanceof List<?> l && !l.isEmpty(), "cache warm with k1");
        assertEquals(1, fetches.get());

        Thread.sleep(1_000); // inside the 30 s window the warm fill opened
        served.set(new JWKSet(List.of(k1, k2)).toString());
        failingFetches.add(1); // the first refetch for k2 blips once; the IdP is healthy from fetch 2 on

        Poll p = pollUntilServed(source, "k2", 40_000);
        System.out.println("V17 rotation, one failed refetch inside the window: " + p + " fetches=" + fetches.get());
        assertTrue(p.servedAfterMs() >= 0 && p.servedAfterMs() <= 2_000,
                "one failed refetch, then a healthy IdP: the new key should be accepted within 2 s, not after the "
                        + "rate-limit window; " + p);
    }

    // ------------------------------------------------------------------------------------------------------------
    // Q1: cold start. A blip of two failed fetches spends both calls of the first window with retry off (one request,
    // one fetch each); with retry on the first request's two attempts absorb it and the second request is served.
    // ------------------------------------------------------------------------------------------------------------

    @Test
    void coldStartTwoFailedFetchesThenHealthyIsServedOnTheNextRequest() throws Exception {
        served.set(new JWKSet(ecKey("k1")).toString());
        failingFetches.add(0);
        failingFetches.add(1);
        startIdp();
        JWKSource<SecurityContext> source = source(DEFAULTS);

        Poll p = pollUntilServed(source, "k1", 40_000);
        System.out.println("V17 cold start, two failed fetches: " + p + " fetches=" + fetches.get());
        assertTrue(p.servedAfterMs() >= 0 && p.servedAfterMs() <= 2_000,
                "two failed fetches, then a healthy IdP: tokens should be accepted within 2 s, not after the "
                        + "rate-limit window; " + p);
    }

    /** Q1 exactly as asked: one failed fetch at cold start. Expected to pass on both builds (one request refused). */
    @Test
    void coldStartOneFailedFetchIsServedOnTheNextRequest() throws Exception {
        served.set(new JWKSet(ecKey("k1")).toString());
        failingFetches.add(0);
        startIdp();
        JWKSource<SecurityContext> source = source(DEFAULTS);

        Poll p = pollUntilServed(source, "k1", 40_000);
        System.out.println("V17 cold start, one failed fetch: " + p + " fetches=" + fetches.get());
        assertTrue(p.servedAfterMs() >= 0 && p.servedAfterMs() <= 2_000, "served on the next request: " + p);
    }

    /** Q3 control: a rotation whose window is fresh (the last fetch is older than rateLimit) survives one blip. */
    @Test
    void controlARotationInAFreshWindowSurvivesOneFailedRefetch() throws Exception {
        JWK k1 = ecKey("k1");
        JWK k2 = ecKey("k2");
        served.set(new JWKSet(k1).toString());
        startIdp();
        OidcIssuerConfig.JwksSettings s = new OidcIssuerConfig.JwksSettings(
                600_000L, 15_000L, 60_000L, 2_000L, 3_600_000L, 2_000, 3_000, 65_536);
        JWKSource<SecurityContext> source = source(s);
        assertTrue(select(source, "k1") instanceof List<?> l && !l.isEmpty(), "cache warm with k1");
        Thread.sleep(2_500); // the 2 s window has closed
        served.set(new JWKSet(List.of(k1, k2)).toString());
        failingFetches.add(1);

        Poll p = pollUntilServed(source, "k2", 10_000);
        System.out.println("V17 rotation, one failed refetch in a fresh window: " + p + " fetches=" + fetches.get());
        assertTrue(p.servedAfterMs() >= 0 && p.servedAfterMs() <= 2_000, "served on the next request: " + p);
    }

    // ------------------------------------------------------------------------------------------------------------
    // Q2: warm cache expiry with one failed fetch. Outage tolerance covers it: no request is refused.
    // ------------------------------------------------------------------------------------------------------------

    /** Refresh-ahead on (refreshAhead + refreshTimeout < ttl), as with the defaults. */
    @Test
    void warmExpiryWithOneFailedFetchRefusesNothingRefreshAheadOn() throws Exception {
        warmExpiry(new OidcIssuerConfig.JwksSettings(4_000L, 500L, 1_500L, 1_000L, 60_000L, 1_000, 1_000, 65_536));
    }

    /** Refresh-ahead off (refreshAhead + refreshTimeout >= ttl). */
    @Test
    void warmExpiryWithOneFailedFetchRefusesNothingRefreshAheadOff() throws Exception {
        warmExpiry(new OidcIssuerConfig.JwksSettings(4_000L, 500L, 60_000L, 1_000L, 60_000L, 1_000, 1_000, 65_536));
    }

    /**
     * Property (passes): an IdP outage that outlasts the refresh-ahead margin and spans expiry. The hypothesis was that
     * failed refresh-ahead attempts spend the rate-limit window, so the foreground refresh at expiry is refused by the
     * rate limiter (which sits above outage tolerance). It did not reproduce: no request is refused.
     */
    @Test
    void anOutageAcrossExpiryWithRefreshAheadIsServedStaleThroughout() throws Exception {
        OidcIssuerConfig.JwksSettings s =
                new OidcIssuerConfig.JwksSettings(4_000L, 500L, 1_500L, 1_000L, 60_000L, 1_000, 1_000, 65_536);
        served.set(new JWKSet(ecKey("k1")).toString());
        for (int i = 1; i < 10_000; i++) {
            failingFetches.add(i); // the IdP is down from the second fetch on
        }
        startIdp();
        JWKSource<SecurityContext> source = source(s);
        long start = System.nanoTime();
        List<String> refusals = new ArrayList<>();
        while (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 2 * s.ttlMillis()) {
            Object r = select(source, "k1");
            if (!(r instanceof List<?> l && !l.isEmpty())) {
                refusals.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) + "ms:"
                        + (r instanceof Throwable t ? t.getClass().getSimpleName() : "no key"));
            }
            Thread.sleep(POLL_MS);
        }
        System.out.println("V17 sustained outage across expiry: refused=" + refusals.size() + " fetches="
                + fetches.get() + " " + refusals);
        assertEquals(List.of(), refusals, "outage tolerance (60 s) holds the keys through a 4 s outage");
    }

    private void warmExpiry(OidcIssuerConfig.JwksSettings s) throws Exception {
        served.set(new JWKSet(ecKey("k1")).toString());
        failingFetches.add(1); // the first fetch after the warm fill fails, whichever path makes it
        startIdp();
        JWKSource<SecurityContext> source = source(s);
        long start = System.nanoTime();
        int refused = 0;
        List<String> refusals = new ArrayList<>();
        while (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 3 * s.ttlMillis()) {
            Object r = select(source, "k1");
            if (!(r instanceof List<?> l && !l.isEmpty())) {
                refused++;
                refusals.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) + "ms:" + r);
            }
            Thread.sleep(POLL_MS);
        }
        List<Long> at = new ArrayList<>();
        for (long t : fetchTimes) {
            at.add(TimeUnit.NANOSECONDS.toMillis(t - start));
        }
        System.out.println("V17 warm expiry " + s + ": refused=" + refused + " fetches=" + fetches.get()
                + " fetchTimesMs=" + at + " " + refusals);
        assertEquals(0, refused, "outage tolerance covers one failed fetch at expiry: " + refusals);
        assertTrue(fetches.get() >= 3, "a later refresh succeeds after the failed one: fetches=" + fetches.get());
    }

    // ------------------------------------------------------------------------------------------------------------

    record Poll(long servedAfterMs, int refused, String firstRefusal, String lastRefusal) {
    }

    private Poll pollUntilServed(JWKSource<SecurityContext> source, String kid, long capMs) throws Exception {
        long start = System.nanoTime();
        int refused = 0;
        String first = null;
        String last = null;
        while (true) {
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            if (elapsed > capMs) {
                return new Poll(-1, refused, first, last);
            }
            Object r = select(source, kid);
            if (r instanceof List<?> l && !l.isEmpty()) {
                return new Poll(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), refused, first, last);
            }
            refused++;
            String why = r instanceof Throwable t ? t.getClass().getSimpleName() : "no matching key";
            if (first == null) {
                first = why;
            }
            last = why;
            Thread.sleep(POLL_MS);
        }
    }

    private JWKSource<SecurityContext> source(OidcIssuerConfig.JwksSettings s) throws Exception {
        return OidcIssuerConfig.buildJwkSource(
                URI.create("http://127.0.0.1:" + listener.getLocalPort() + "/jwks").toURL(), s);
    }

    private static Object select(JWKSource<SecurityContext> source, String kid) {
        try {
            return source.get(new JWKSelector(new JWKMatcher.Builder().keyID(kid).build()), null);
        } catch (Throwable t) {
            return t;
        }
    }

    private static JWK ecKey(String kid) throws Exception {
        return new ECKeyGenerator(Curve.P_256).keyID(kid).generate().toPublicJWK();
    }

    private void startIdp() throws IOException {
        listener = new ServerSocket();
        listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        Thread.ofPlatform().daemon().name("v17-idp").start(() -> {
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
            int n = fetches.getAndIncrement();
            fetchTimes.add(System.nanoTime());
            OutputStream out = s.getOutputStream();
            byte[] body = failingFetches.contains(n)
                    ? "unavailable".getBytes(StandardCharsets.US_ASCII)
                    : served.get().getBytes(StandardCharsets.UTF_8);
            String status = failingFetches.contains(n) ? "503 Service Unavailable" : "200 OK";
            out.write(("HTTP/1.1 " + status + "\r\nContent-Type: application/json\r\nContent-Length: " + body.length
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(body);
            out.flush();
        } catch (IOException over) {
            // the client gave up, or the test is over
        }
    }
}
