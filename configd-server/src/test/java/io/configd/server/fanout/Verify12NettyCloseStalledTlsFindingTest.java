package io.configd.server.fanout;

import io.configd.common.Clock;
import io.configd.distribution.FanOutBuffer;
import io.configd.distribution.SnapshotReplaySource;
import io.configd.distribution.fanout.FanOutConfig;
import io.configd.distribution.fanout.SlowConsumerGovernor;
import io.configd.distribution.fanout.SlowConsumerPolicyConfig;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.observability.MetricsRegistry;
import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import io.configd.store.VersionedValue;
import io.configd.transport.TlsConfig;
import io.configd.transport.TlsManager;
import io.netty.buffer.PoolArenaMetric;
import io.netty.buffer.PooledByteBufAllocator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-12 finding V12-4: {@code NettyFanOutServer.close()} leaves the channel of a TLS client that is not reading
 * open, with its queued frames, after it returns: the client never sees the end of the connection and the server
 * process keeps the descriptor and the pooled buffers.
 *
 * <p>{@code close()} closes every tracked channel with {@code channels.close()} through the pipeline, so the
 * {@code SslHandler} writes a close_notify behind the bytes the client has not read and closes the channel only once
 * that is out or its close_notify flush timeout (3 s) fires. {@code TrackedChannels.closeAll} waits 2 s for it, then
 * {@code close()} shuts the worker group down with {@code shutdownGracefully(0, 2 s)}: the pending 3 s timeout never
 * runs, and Netty 4.2.20 terminates a loop shut down that way without closing its registered channels (#17897). The
 * #111 teardown closes from {@code pipeline().firstContext()}, below the {@code SslHandler}, exactly to avoid that
 * wait; {@code close()} does not.
 *
 * <p>Fifty TLS clients subscribe to an 8 MiB store and read nothing until the server's writes stall; then the server
 * is closed, with its worker loops busy in a task when it shuts them down (see {@link #parkEveryLoopUntilShutdown}),
 * and each client drains what it is sent: within 15 s each must see the end of the stream (EOF or reset).
 * The server's pooled buffers (its own allocator, no thread caches) must also all be released. Plaintext is the
 * control: without an {@code SslHandler} the close is immediate.
 */
@Timeout(value = 180, unit = TimeUnit.SECONDS)
class Verify12NettyCloseStalledTlsFindingTest {

    private static final char[] PASS = "changeit".toCharArray();
    private static final long T0 = 1_700_000_000_000L;

    private static Path dir;

    private NettyFanOutServer server;
    private final List<Socket> clients = new ArrayList<>();

    @BeforeAll
    static void fixture() throws Exception {
        dir = Files.createTempDirectory("configd-v12-netty-close-");
        for (String who : List.of("server", "client")) {
            keytool("-genkeypair", "-alias", who, "-keyalg", "EC", "-groupname", "secp256r1", "-sigalg",
                    "SHA256withECDSA", "-dname", "CN=" + (who.equals("server") ? "localhost" : "edge-v12") + ",O=t",
                    "-ext", "san=dns:localhost,ip:127.0.0.1", "-storetype", "PKCS12", "-keystore",
                    dir.resolve(who + ".p12").toString(), "-storepass", "changeit", "-keypass", "changeit",
                    "-validity", "1");
            keytool("-exportcert", "-alias", who, "-keystore", dir.resolve(who + ".p12").toString(), "-storepass",
                    "changeit", "-rfc", "-file", dir.resolve(who + ".pem").toString());
            keytool("-importcert", "-alias", who, "-file", dir.resolve(who + ".pem").toString(), "-keystore",
                    dir.resolve("trust.p12").toString(), "-storepass", "changeit", "-storetype", "PKCS12",
                    "-noprompt");
        }
    }

    @AfterAll
    static void dropFixture() throws IOException {
        if (dir == null) {
            return;
        }
        try (var paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        }
    }

    @AfterEach
    void stop() throws InterruptedException {
        for (Socket s : clients) {
            try {
                // SO_TIMEOUT 0 first: an SSLSocket close otherwise waits up to SO_TIMEOUT for a byte from a peer that
                // is open but silent (SSLSocketInputRecord.deplete), which a leaked server channel is.
                s.setSoTimeout(0);
                s.setSoLinger(true, 0);
                s.close();
            } catch (IOException ignored) {
            }
        }
        if (server != null) {
            // On a thread of its own and waited for a bounded time: close() is under test here, and one that hangs
            // must fail the run rather than hold it.
            Thread closer = Thread.ofPlatform().daemon().start(server::close);
            closer.join(10_000);
            assertTrue(!closer.isAlive(), "server.close() did not return within 10 s");
        }
    }

    @ParameterizedTest(name = "tls={0} clients={1}")
    @CsvSource({"false,50", "true,50"})
    void closeEndsEveryConnectionAndReleasesItsFrames(boolean tls, int n) throws Exception {
        TlsManager tlsManager = tls ? new TlsManager(new TlsConfig(dir.resolve("server.pem"),
                dir.resolve("server.p12"), dir.resolve("trust.p12"), true, List.of("TLS_AES_256_GCM_SHA384"),
                List.of("TLSv1.3"), PASS)) : null;
        ConfigSnapshot store = largeStore(16);
        RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(new MetricsRegistry());
        server = new NettyFanOutServer(new InetSocketAddress("127.0.0.1", 0), tlsManager, new FanOutBuffer(16),
                new SnapshotReplaySource(() -> store), FanOutConfig.defaults(), 8, 64,
                new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), metrics), metrics, Clock.system());
        PooledByteBufAllocator pool = new PooledByteBufAllocator(true, 1, 1,
                PooledByteBufAllocator.defaultPageSize(), PooledByteBufAllocator.defaultMaxOrder(), 0, 0, false);
        server.useAllocator(pool);
        server.start();
        for (int i = 0; i < n; i++) {
            Socket s = tls ? clientContext().getSocketFactory().createSocket() : new Socket();
            s.setReceiveBufferSize(16 * 1024);
            s.connect(new InetSocketAddress("127.0.0.1", server.localPort()), 2_000);
            clients.add(s);
            if (s instanceof SSLSocket ssl) {
                ssl.startHandshake();
            }
            s.getOutputStream().write(EdgeFrameCodec.encode(
                    new EdgeFrame.Subscribe(true, List.of(), 0L, -1L, "edge-v12-close-" + i)));
            s.getOutputStream().flush();
        }
        long last = -1;
        long stableSince = System.nanoTime();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < deadline) {
            long now = server.bytesWrittenToClients();
            if (now != last) {
                last = now;
                stableSince = System.nanoTime();
            } else if (now > 0 && System.nanoTime() - stableSince > 1_000_000_000L) {
                break;
            }
            Thread.sleep(50);
        }
        assertTrue(activeAllocations(pool) > 0, "precondition: frames are queued in pooled buffers");

        parkEveryLoopUntilShutdown(server.workerGroup());
        server.close();
        server = null;

        // Every client drains concurrently against one deadline, so a connection left open costs only itself.
        long endBy = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        List<java.util.concurrent.CompletableFuture<String>> drains = new ArrayList<>();
        for (Socket s : clients) {
            drains.add(java.util.concurrent.CompletableFuture.supplyAsync(() -> drainToEnd(s, endBy),
                    java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()));
        }
        List<String> outcomes = new ArrayList<>();
        int ended = 0;
        for (var d : drains) {
            String outcome = d.get(30, TimeUnit.SECONDS);
            outcomes.add(outcome);
            if (outcome.startsWith("end")) {
                ended++;
            }
        }
        long left = activeAllocations(pool);
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (left > 0 && System.nanoTime() < deadline) {
            Thread.sleep(50);
            left = activeAllocations(pool);
        }
        String detail = "tls=" + tls + ": after NettyFanOutServer.close() " + ended + " of " + n
                + " clients that had stopped reading saw the end of the connection within 15 s " + outcomes
                + "; the server still holds " + left + " pooled buffers";
        System.out.println("V12-4 " + detail);
        assertTrue(ended == n, detail);
        assertTrue(left == 0, detail);
    }

    /**
     * Holds each worker loop inside a task until shutdown is requested, the window in which Netty before 4.2.21
     * terminates a loop without closing its registered channels (netty#17897; see
     * {@code NettyFanOutServerCloseReleasesAcceptedTest}). A loop busy with tasks when {@code close()} shuts the group
     * down lands there naturally: without the park this test fails in about one run in three on a 2-core box. The cap
     * outlasts {@code close()}'s own waits on the loops (2 s per loop, then 2 s for the channels).
     */
    private static void parkEveryLoopUntilShutdown(io.netty.channel.EventLoopGroup group) throws InterruptedException {
        int loops = 0;
        for (io.netty.util.concurrent.EventExecutor ignored : group) {
            loops++;
        }
        java.util.concurrent.CountDownLatch parked = new java.util.concurrent.CountDownLatch(loops);
        for (io.netty.util.concurrent.EventExecutor loop : group) {
            loop.execute(() -> {
                parked.countDown();
                long capNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                while (!group.isShuttingDown() && System.nanoTime() < capNanos) {
                    try {
                        Thread.sleep(5);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            });
        }
        assertTrue(parked.await(5, TimeUnit.SECONDS), "every worker loop must pick up the parking task");
    }

    /** Reads and discards until EOF/reset ("end ...") or until {@code endBy} with the connection still up. */
    private static String drainToEnd(Socket s, long endByNanos) {
        long read = 0;
        byte[] buf = new byte[64 * 1024];
        try {
            InputStream in = s.getInputStream();
            while (true) {
                long leftMs = TimeUnit.NANOSECONDS.toMillis(endByNanos - System.nanoTime());
                if (leftMs <= 0) {
                    return "open after " + read + " bytes";
                }
                s.setSoTimeout((int) Math.max(1, leftMs));
                int r = in.read(buf);
                if (r < 0) {
                    return "end: EOF after " + read + " bytes";
                }
                read += r;
            }
        } catch (SocketTimeoutException open) {
            return "open after " + read + " bytes";
        } catch (IOException e) {
            return "end: " + e.getClass().getSimpleName() + " after " + read + " bytes";
        }
    }

    private static long activeAllocations(PooledByteBufAllocator pool) {
        long active = 0L;
        for (PoolArenaMetric arena : pool.metric().directArenas()) {
            active += arena.numActiveAllocations();
        }
        for (PoolArenaMetric arena : pool.metric().heapArenas()) {
            active += arena.numActiveAllocations();
        }
        return active;
    }

    private static ConfigSnapshot largeStore(int values) {
        byte[] v = new byte[512 * 1024];
        java.util.Arrays.fill(v, (byte) 'x');
        HamtMap<String, VersionedValue> data = HamtMap.empty();
        for (int i = 0; i < values; i++) {
            data = data.put("big/" + i, new VersionedValue(v, 1L, T0));
        }
        return new ConfigSnapshot(data, 1L, T0);
    }

    private static SSLContext clientContext() throws Exception {
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(load(dir.resolve("client.p12")), PASS);
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(load(dir.resolve("trust.p12")));
        SSLContext ctx = SSLContext.getInstance("TLSv1.3");
        ctx.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);
        return ctx;
    }

    private static KeyStore load(Path p) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(p)) {
            ks.load(in, PASS);
        }
        return ks;
    }

    private static void keytool(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        cmd.addAll(List.of(args));
        int rc = new ProcessBuilder(cmd).redirectErrorStream(true).inheritIO().start().waitFor();
        assertTrue(rc == 0, "keytool failed: " + cmd);
    }
}
