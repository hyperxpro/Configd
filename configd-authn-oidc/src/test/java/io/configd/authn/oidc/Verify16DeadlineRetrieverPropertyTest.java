package io.configd.authn.oidc;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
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
 * Round-16 properties of {@link DeadlineResourceRetriever}: interrupting the fetch's virtual thread closes the socket
 * it is blocked on, over HTTPS as over HTTP (the read sits inside the TLS record layer there), an interrupted caller
 * aborts its fetch, and many given-up fetches leave no connection open at the IdP.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class Verify16DeadlineRetrieverPropertyTest {

    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    private ServerSocket listener;
    private SSLSocketFactory savedDefault;

    @AfterEach
    void stop() throws InterruptedException {
        if (savedDefault != null) {
            HttpsURLConnection.setDefaultSSLSocketFactory(savedDefault);
        }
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
    void anHttpsFetchDrippedPastItsDeadlineFailsAndTheIdpSeesItsConnectionClosed(@TempDir Path dir)
            throws Exception {
        SSLContext ctx = selfSigned(dir);
        savedDefault = HttpsURLConnection.getDefaultSSLSocketFactory();
        HttpsURLConnection.setDefaultSSLSocketFactory(ctx.getSocketFactory());
        SSLServerSocket tls = (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket();
        tls.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        listener = tls;
        AtomicInteger open = new AtomicInteger();
        AtomicInteger closed = new AtomicInteger();
        startDrippingIdp(open, closed);
        DeadlineResourceRetriever r = new DeadlineResourceRetriever(1_000, 1_000, 65_536);
        URL url = URI.create("https://127.0.0.1:" + listener.getLocalPort() + "/jwks").toURL();
        long start = System.nanoTime();
        IOException failed = null;
        try {
            r.retrieveResource(url);
        } catch (IOException e) {
            failed = e;
        }
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(failed != null, "the dripped HTTPS fetch fails");
        assertTrue(tookMs < 2_000 + 1_000, "given up at the 2 s deadline, after " + tookMs + " ms: " + failed);
        awaitClosed(closed, 1, "the IdP sees the HTTPS connection closed after the deadline");
    }

    @Test
    void anInterruptedCallerAbortsItsFetchAndTheIdpSeesTheConnectionClosed() throws Exception {
        listener = new ServerSocket();
        listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        AtomicInteger open = new AtomicInteger();
        AtomicInteger closed = new AtomicInteger();
        startDrippingIdp(open, closed);
        DeadlineResourceRetriever r = new DeadlineResourceRetriever(10_000, 10_000, 65_536);
        URL url = URI.create("http://127.0.0.1:" + listener.getLocalPort() + "/jwks").toURL();
        AtomicReference<Object> outcome = new AtomicReference<>();
        AtomicReference<Boolean> stillInterrupted = new AtomicReference<>();
        Thread caller = Thread.ofPlatform().daemon().start(() -> {
            try {
                outcome.set(r.retrieveResource(url));
            } catch (Throwable t) {
                outcome.set(t);
            }
            stillInterrupted.set(Thread.currentThread().isInterrupted());
        });
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (open.get() == 0 && System.nanoTime() < until) {
            Thread.sleep(10);
        }
        Thread.sleep(300);
        caller.interrupt();
        caller.join(2_000);
        assertTrue(!caller.isAlive(), "the interrupted caller returns at once");
        assertInstanceOf(InterruptedIOException.class, outcome.get());
        assertEquals(Boolean.TRUE, stillInterrupted.get(), "the caller's interrupt status is kept");
        awaitClosed(closed, 1, "the IdP sees the interrupted fetch's connection closed");
    }

    /** Discovery shares the bound: a dripped discovery document fails boot within connect + read, not per read. */
    @Test
    void aDrippedDiscoveryDocumentIsGivenUpAtTheDeadline() throws Exception {
        listener = new ServerSocket();
        listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        AtomicInteger open = new AtomicInteger();
        AtomicInteger closed = new AtomicInteger();
        startDrippingIdp(open, closed);
        long start = System.nanoTime();
        AtomicReference<Object> outcome = new AtomicReference<>();
        Thread boot = Thread.ofPlatform().daemon().start(() -> {
            try {
                outcome.set(OidcDiscovery.resolveJwksUri("http://127.0.0.1:" + listener.getLocalPort(), 1_000, 1_000,
                        65_536));
            } catch (Throwable t) {
                outcome.set(t);
            }
        });
        boot.join(10_000);
        long tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(!boot.isAlive(), "discovery ended within 10 s");
        assertInstanceOf(IllegalStateException.class, outcome.get());
        assertTrue(tookMs < 2_000 + 1_000, "given up at the 2 s deadline, after " + tookMs + " ms: " + outcome.get());
        awaitClosed(closed, 1, "the IdP sees the discovery connection closed");
    }

    /** Twenty fetches given up one after another: each one's connection is closed, none is left open at the IdP. */
    @Test
    void manyGivenUpFetchesLeaveNoConnectionOpenAtTheIdp() throws Exception {
        listener = new ServerSocket();
        listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        AtomicInteger open = new AtomicInteger();
        AtomicInteger closed = new AtomicInteger();
        startDrippingIdp(open, closed);
        DeadlineResourceRetriever r = new DeadlineResourceRetriever(200, 200, 65_536);
        URL url = URI.create("http://127.0.0.1:" + listener.getLocalPort() + "/jwks").toURL();
        int n = 20;
        for (int i = 0; i < n; i++) {
            try {
                r.retrieveResource(url);
            } catch (IOException expected) {
                // the deadline
            }
        }
        awaitClosed(closed, n, "every given-up fetch's connection is closed (opened " + open.get() + ")");
        assertEquals(n, open.get(), "one connection per fetch");
    }

    private static void awaitClosed(AtomicInteger closed, int expected, String what) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (closed.get() < expected && System.nanoTime() < until) {
            Thread.sleep(20);
        }
        assertTrue(closed.get() >= expected, what + ": " + closed.get() + " of " + expected + " closed");
    }

    /** Every request: headers announcing 60 000 bytes, then a byte each 100 ms, until a write fails or EOF is read. */
    private void startDrippingIdp(AtomicInteger open, AtomicInteger closed) {
        Thread.ofPlatform().daemon().name("v16-dripping-idp").start(() -> {
            try {
                while (true) {
                    Socket s = listener.accept();
                    sockets.add(s);
                    Thread.ofVirtual().start(() -> {
                        try {
                            InputStream in = s.getInputStream();
                            int matched = 0;
                            byte[] end = "\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
                            for (int b; matched < end.length && (b = in.read()) >= 0; ) {
                                matched = b == end[matched] ? matched + 1 : (b == end[0] ? 1 : 0);
                            }
                            open.incrementAndGet();
                            OutputStream out = s.getOutputStream();
                            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 60000\r\n"
                                    + "\r\n{").getBytes(StandardCharsets.US_ASCII));
                            out.flush();
                            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                            while (System.nanoTime() < until) {
                                Thread.sleep(100);
                                out.write(' ');
                                out.flush();
                            }
                        } catch (IOException gone) {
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

    /** A self-signed EC certificate for 127.0.0.1 (30 days), minted with keytool; the context trusts it too. */
    private static SSLContext selfSigned(Path dir) throws Exception {
        Path ks = dir.resolve("idp.p12");
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "idp", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=127.0.0.1",
                "-ext", "SAN=ip:127.0.0.1", "-validity", "30", "-storetype", "PKCS12", "-keystore", ks.toString(),
                "-storepass", "changeit", "-keypass", "changeit").redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0 && Files.exists(ks), "keytool: " + out);
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(ks)) {
            store.load(in, "changeit".toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(store, "changeit".toCharArray());
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(store);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);
        return ctx;
    }
}
