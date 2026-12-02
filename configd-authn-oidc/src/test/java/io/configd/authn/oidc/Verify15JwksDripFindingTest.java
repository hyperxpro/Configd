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
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V15-2: the JWKS fetch is bounded per read only.
 * <p>
 * {@link OidcIssuerConfig#buildJwkSource} hands Nimbus a {@code DefaultResourceRetriever(connectTimeoutMs,
 * readTimeoutMs, sizeLimitBytes)}: {@code readTimeoutMs} is {@code HttpURLConnection.setReadTimeout}, a bound on each
 * read. {@code refreshTimeoutMs} is the time <em>other</em> callers wait for the refresh lock, not a bound on the
 * fetch. An IdP (or anything answering at the JWKS URL) that sends its body a byte every 300 ms holds the fetching
 * request for up to {@code sizeLimitBytes x readTimeoutMs} (65 536 x 3 s, about 55 h, by default), and holds the
 * refresh lock meanwhile, so every other caller times out on the lock even once the IdP answers promptly again.
 */
@Tag("verify15-finding")
@Timeout(value = 90, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class Verify15JwksDripFindingTest {

    /** ttl 600 s, refreshTimeout 1 s, refreshAhead 60 s, rateLimit 30 s, outage 3600 s, connect 1 s, read 1 s. */
    private static final OidcIssuerConfig.JwksSettings SETTINGS = new OidcIssuerConfig.JwksSettings(
            600_000L, 1_000L, 60_000L, 30_000L, 3_600_000L, 1_000, 1_000, 65_536);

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

    @Test
    void aJwksFetchDrippedAByteAtATimeIsGivenUpWithinTheConfiguredBounds() throws Exception {
        AtomicLong dripped = new AtomicLong();
        startIdp(Integer.MAX_VALUE, null, dripped);
        JWKSource<SecurityContext> source = OidcIssuerConfig.buildJwkSource(
                URI.create("http://127.0.0.1:" + listener.getLocalPort() + "/jwks").toURL(), SETTINGS);
        AtomicReference<Object> outcome = new AtomicReference<>();
        long start = System.nanoTime();
        Thread caller = fetch(source, outcome);
        caller.join(8_000);
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        String detail = "after " + tookMs + " ms the fetch " + (caller.isAlive() ? "is still running"
                : "ended with " + outcome.get()) + "; the IdP dripped " + dripped.get() + " bytes";
        System.out.println("V15-2 drip " + detail);
        assertTrue(!caller.isAlive(), "connect 1 s, read 1 s, refresh 1 s: the fetch ends within 8 s: " + detail);
    }

    /** The first fetch is dripped; from then on the IdP answers at once. A later caller still gets no keys. */
    @Test
    void anIdpThatAnswersAgainIsNotHeardWhileOneDrippedFetchHoldsTheRefresh() throws Exception {
        String jwks = new JWKSet(new ECKeyGenerator(Curve.P_256).keyID("k1").generate().toPublicJWK()).toString();
        AtomicLong dripped = new AtomicLong();
        startIdp(1, jwks, dripped);
        JWKSource<SecurityContext> source = OidcIssuerConfig.buildJwkSource(
                URI.create("http://127.0.0.1:" + listener.getLocalPort() + "/jwks").toURL(), SETTINGS);
        AtomicReference<Object> first = new AtomicReference<>();
        Thread dripping = fetch(source, first);
        Thread.sleep(2_000); // the first fetch is under way, and dripped
        AtomicReference<Object> later = new AtomicReference<>();
        long start = System.nanoTime();
        Thread caller = fetch(source, later);
        caller.join(8_000);
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        String detail = "a caller 2 s after the dripped fetch got " + (caller.isAlive() ? "nothing yet"
                : later.get()) + " after " + tookMs + " ms; the dripped fetch is "
                + (dripping.isAlive() ? "still running" : "over (" + first.get() + ")") + ", " + dripped.get()
                + " bytes in";
        System.out.println("V15-2 recovery " + detail);
        assertTrue(later.get() instanceof List<?> keys && !keys.isEmpty(),
                "the IdP answers promptly again, so a later caller gets its keys: " + detail);
    }

    /** Control: an IdP that answers at once serves its keys. */
    @Test
    void controlAPromptIdpServesItsKeys() throws Exception {
        String jwks = new JWKSet(new ECKeyGenerator(Curve.P_256).keyID("k1").generate().toPublicJWK()).toString();
        startIdp(0, jwks, new AtomicLong());
        JWKSource<SecurityContext> source = OidcIssuerConfig.buildJwkSource(
                URI.create("http://127.0.0.1:" + listener.getLocalPort() + "/jwks").toURL(), SETTINGS);
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread caller = fetch(source, outcome);
        caller.join(8_000);
        assertTrue(outcome.get() instanceof List<?> keys && keys.size() == 1, "keys served: " + outcome.get());
    }

    private static Thread fetch(JWKSource<SecurityContext> source, AtomicReference<Object> outcome) {
        return Thread.ofPlatform().daemon().name("v15-jwks-caller").start(() -> {
            try {
                outcome.set(source.get(new JWKSelector(new JWKMatcher.Builder().build()), null));
            } catch (Throwable t) {
                outcome.set(t);
            }
        });
    }

    /**
     * An IdP whose first {@code drippedRequests} JWKS responses announce 60 000 bytes and send one every 300 ms;
     * later ones get {@code jwks} at once.
     */
    private void startIdp(int drippedRequests, String jwks, AtomicLong dripped) throws IOException {
        listener = new ServerSocket();
        listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        AtomicInteger served = new AtomicInteger();
        Thread.ofPlatform().daemon().name("v15-idp").start(() -> {
            try {
                while (true) {
                    Socket s = listener.accept();
                    sockets.add(s);
                    boolean drip = served.getAndIncrement() < drippedRequests;
                    Thread.ofVirtual().start(() -> serve(s, drip, jwks, dripped));
                }
            } catch (IOException closed) {
                // the test is over
            }
        });
    }

    private static void serve(Socket s, boolean drip, String jwks, AtomicLong dripped) {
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
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write('{');
            out.flush();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (System.nanoTime() < until) {
                Thread.sleep(300);
                out.write(' ');
                out.flush();
                dripped.incrementAndGet();
            }
        } catch (IOException | InterruptedException over) {
            // the client gave up, or the test is over
        }
    }
}
