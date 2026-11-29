package io.configd.client.edge;

import io.configd.client.ConfigdClientConfig;
import io.configd.client.edge.session.EdgeSession;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round 3 (c): {@code EdgeSession.close()} racing a connect in flight. close() closed the connection it could see
 * (the previous one, or none), then the in-flight {@code doConnect} published the connection it had just opened:
 * nothing ever closed it, so its socket and reader thread leaked for the life of the process. The connect is held
 * deterministically inside its TLS handshake (the server accepts and then waits) while close() runs.
 */
@Timeout(60)
class EdgeSessionCloseRaceTest {

    @TempDir
    static Path certDir;
    static CertFixtures certs;

    @BeforeAll
    static void generateCerts() throws Exception {
        certs = new CertFixtures(certDir);
    }

    @Test
    void aConnectionOpenedByAConnectInFlightWhenTheSessionClosesIsClosedNotLeaked() throws Exception {
        SSLServerSocket listener = (SSLServerSocket) certs.serverContext(false).getServerSocketFactory()
                .createServerSocket();
        listener.bind(new InetSocketAddress("127.0.0.1", 0));
        listener.setNeedClientAuth(true);
        CountDownLatch accepted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch clientClosed = new CountDownLatch(1);
        Thread server = Thread.ofVirtual().start(() -> {
            try (SSLSocket s = (SSLSocket) listener.accept()) {
                accepted.countDown();
                release.await(); // hold the client inside its handshake until the session has closed
                s.startHandshake();
                s.setSoTimeout(30_000);
                if (s.getInputStream().read() < 0) {
                    clientClosed.countDown(); // EOF: the client closed the connection
                }
            } catch (java.net.SocketTimeoutException leaked) {
                // the client kept the connection open: the leak
            } catch (IOException closedByPeer) {
                clientClosed.countDown(); // reset / close_notify mid-read: also the client closing
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2);
        try {
            ConfigdClientConfig config = ConfigdClientConfig.builder()
                    .endpoint("localhost", listener.getLocalPort())
                    .tls(certs.clientMutualTls())
                    .build();
            EdgeSession session = new EdgeSession(config, scheduler, AuthMode.of(config), "race", null);
            CompletableFuture<Void> connect = session.connect();
            assertTrue(accepted.await(20, TimeUnit.SECONDS), "the connect is in flight");

            session.close(); // sees no connection yet
            release.countDown(); // the handshake completes and doConnect publishes its connection

            assertTrue(clientClosed.await(15, TimeUnit.SECONDS),
                    "the connection the in-flight connect opened is closed by it, not leaked");
            ExecutionException ee = assertThrows(ExecutionException.class, () -> connect.get(20, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, ee.getCause(), "the connect reports the closed session");
        } finally {
            release.countDown();
            listener.close();
            server.interrupt();
            server.join(10_000);
            scheduler.shutdownNow();
        }
    }
}
