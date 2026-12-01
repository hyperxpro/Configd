package io.configd.server.fanout;

import io.configd.common.Clock;
import io.configd.common.auth.CredentialExpiryPolicy;
import io.configd.common.auth.RevocationPolicy;
import io.configd.distribution.CommitNotificationSource;
import io.configd.distribution.FanOutBuffer;
import io.configd.distribution.ReplaySource;
import io.configd.distribution.SnapshotReplaySource;
import io.configd.distribution.fanout.FanOutConfig;
import io.configd.distribution.fanout.ShardResolver;
import io.configd.distribution.fanout.SlowConsumerGovernor;
import io.configd.distribution.fanout.SlowConsumerPolicyConfig;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.ErrorCode;
import io.configd.distribution.wire.WatchCursor;
import io.configd.observability.MetricsRegistry;
import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import io.configd.store.VersionedValue;
import io.configd.transport.TlsConfig;
import io.configd.transport.TlsManager;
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
import java.io.DataInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-12 finding V12-1: a client that reads promptly does not get its farewell when the frames queued ahead of it
 * take longer than {@code FanOutServer.BYE_WRITE_TIMEOUT_MS} (2 s) to drain at the client's read rate; it gets a
 * reset in the middle of a snapshot instead.
 *
 * <p>RFC 06 F10-3 (as amended by #111): "A driver that is not reading therefore gets a reset with no
 * {@code ERROR_CLOSE} ...; one that reads promptly gets the framed code." Both transports bound the farewell by an
 * absolute 2 s from the teardown, not by the client's read progress: the Netty deadline is scheduled when the
 * farewell is written ({@code NettyFanOutServer.writeByeThenClose}) and resets the channel whatever the client has
 * read meanwhile; the JDK teardown joins the writer for 2 s and resets the socket if it is still draining
 * ({@code FanOutServer.Connection.teardown}). With the default 64-frame queue of 1 MiB snapshot chunks, a reader at
 * 6 MB/s needs up to ~11 s to drain it, and any reader slower than (queued bytes / 2 s) loses the farewell.
 *
 * <p>Conforming trigger: the client's mTLS certificate reaches notAfter (enforced, leeway 0) while it is hydrating, so
 * the farewell is {@code CREDENTIAL_EXPIRED}, which tells a driver to renew its certificate rather than retry with it.
 * The client reads continuously at a paced 6 MB/s. Control: the same client hydrating a store small enough to drain
 * long before notAfter gets the code. Before #111 the Netty transport closed only in the farewell's write listener,
 * so this client got the code there however long the drain took (the JDK transport already dropped it after 2 s).
 */
@Timeout(value = 180, unit = TimeUnit.SECONDS)
class Verify12PromptReaderFarewellFindingTest {

    private static final char[] PASS = "changeit".toCharArray();
    private static final long T0 = 1_700_000_000_000L;
    /** Paced read rate: a prompt reader on a ~50 Mbit/s path. */
    private static final long READ_BYTES_PER_SECOND = 6L * 1024 * 1024;
    private static final ShardResolver SINGLE_SHARD = t -> new int[]{0};

    private static Path dir;
    private static String priorFirstFrameDeadline;

    private FanOutEndpoint server;

    @BeforeAll
    static void fixture() throws Exception {
        priorFirstFrameDeadline = System.setProperty(FanOutServer.FIRST_FRAME_DEADLINE_PROP, "120000");
        dir = Files.createTempDirectory("configd-v12-farewell-");
        keytool("-genkeypair", "-alias", "server", "-keyalg", "EC", "-groupname", "secp256r1",
                "-sigalg", "SHA256withECDSA", "-dname", "CN=localhost,O=configd-test",
                "-ext", "san=dns:localhost,ip:127.0.0.1", "-validity", "1", "-storetype", "PKCS12",
                "-keystore", dir.resolve("server.p12").toString(), "-storepass", "changeit", "-keypass", "changeit");
        keytool("-exportcert", "-alias", "server", "-keystore", dir.resolve("server.p12").toString(),
                "-storepass", "changeit", "-rfc", "-file", dir.resolve("server.pem").toString());
    }

    @AfterAll
    static void dropFixture() throws IOException {
        if (priorFirstFrameDeadline == null) {
            System.clearProperty(FanOutServer.FIRST_FRAME_DEADLINE_PROP);
        } else {
            System.setProperty(FanOutServer.FIRST_FRAME_DEADLINE_PROP, priorFirstFrameDeadline);
        }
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
        if (server != null) {
            // On a thread of its own and waited for a bounded time: close() is under test here, and one that hangs
            // must fail the run rather than hold it.
            Thread closer = Thread.ofPlatform().daemon().start(server::close);
            closer.join(10_000);
            assertTrue(!closer.isAlive(), "server.close() did not return within 10 s");
        }
    }

    /**
     * @param halfMiBValues store size in 512 KiB values; 256 = 128 snapshot chunks of 1 MiB, still hydrating at
     *                      notAfter (finding); 4 = 2 chunks, long done by then (control)
     */
    @ParameterizedTest(name = "{0} values={1}")
    @CsvSource({"JDK,4", "NETTY,4", "JDK,256", "NETTY,256"})
    void aPromptReaderGetsItsFarewellAfterTheQueuedFrames(String transport, int halfMiBValues) throws Exception {
        // A fresh client certificate whose notAfter is ~14 s out (keytool's startdate has second granularity).
        Path run = Files.createTempDirectory(dir, "run-");
        Path clientKs = run.resolve("client.p12");
        Path trust = run.resolve("trust.p12");
        keytool("-genkeypair", "-alias", "client", "-keyalg", "EC", "-groupname", "secp256r1",
                "-sigalg", "SHA256withECDSA", "-dname", "CN=edge-v12-farewell,O=configd-test",
                "-ext", "san=dns:localhost,ip:127.0.0.1", "-startdate", "-23H-59M-46S", "-validity", "1",
                "-storetype", "PKCS12", "-keystore", clientKs.toString(), "-storepass", "changeit",
                "-keypass", "changeit");
        keytool("-exportcert", "-alias", "client", "-keystore", clientKs.toString(), "-storepass", "changeit",
                "-rfc", "-file", run.resolve("client.pem").toString());
        keytool("-importcert", "-alias", "server", "-file", dir.resolve("server.pem").toString(),
                "-keystore", trust.toString(), "-storepass", "changeit", "-storetype", "PKCS12", "-noprompt");
        keytool("-importcert", "-alias", "client", "-file", run.resolve("client.pem").toString(),
                "-keystore", trust.toString(), "-storepass", "changeit", "-storetype", "PKCS12", "-noprompt");
        long notAfter = ((java.security.cert.X509Certificate) load(clientKs).getCertificate("client"))
                .getNotAfter().getTime();

        int port = startMtlsServer("NETTY".equals(transport), trust, largeStore(halfMiBValues));
        SSLContext ctx = clientContext(clientKs, trust);
        try (SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 2_000);
            s.setSoTimeout(20_000);
            s.startHandshake();
            s.getOutputStream().write(EdgeFrameCodec.encode(
                    new EdgeFrame.Subscribe(true, List.of(), 0L, -1L, "edge-v12-farewell")));
            s.getOutputStream().flush();
            long subscribedAt = System.currentTimeMillis();
            assertTrue(notAfter - subscribedAt > 4_000L,
                    "precondition: subscribed " + (notAfter - subscribedAt) + " ms before notAfter");

            PacedInputStream paced = new PacedInputStream(s.getInputStream(), READ_BYTES_PER_SECOND);
            DataInputStream in = new DataInputStream(paced);
            int chunks = 0;
            EdgeFrame last = null;
            String end = "farewell";
            while (true) {
                EdgeFrame f;
                try {
                    f = readFrame(in);
                } catch (IOException e) {
                    end = e.toString();
                    break;
                }
                if (f == null) {
                    end = "EOF";
                    break;
                }
                last = f;
                if (f instanceof EdgeFrame.SnapshotChunk) {
                    chunks++;
                }
                if (f instanceof EdgeFrame.ErrorClose) {
                    break;
                }
            }
            long endedAt = System.currentTimeMillis();
            String detail = transport + ": a client reading continuously at " + paced.rate() + " B/s (target "
                    + READ_BYTES_PER_SECOND + ") read " + paced.total() + " bytes (" + chunks + " snapshot chunks of "
                    + (halfMiBValues / 2) + "); its certificate's notAfter was " + (notAfter - subscribedAt)
                    + " ms after SUBSCRIBE and the stream ended " + (endedAt - notAfter) + " ms after notAfter by "
                    + end + "; last frame " + (last == null ? "none" : last.getClass().getSimpleName());
            System.out.println("V12-1 " + detail);
            EdgeFrame.ErrorClose bye = assertInstanceOf(EdgeFrame.ErrorClose.class, last,
                    "a client that reads promptly gets the framed code (RFC 06 F10-3): " + detail);
            assertEquals(ErrorCode.CREDENTIAL_EXPIRED, bye.code(), detail);
        }
    }

    /** Hands out at most 16 KiB per read and sleeps to keep the running average at {@code rate} bytes/s. */
    private static final class PacedInputStream extends FilterInputStream {
        private final long rate;
        private final long start = System.nanoTime();
        private long total;

        PacedInputStream(InputStream in, long rate) {
            super(in);
            this.rate = rate;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, Math.min(len, 16 * 1024));
            if (n > 0) {
                total += n;
                long aheadNanos = total * 1_000_000_000L / rate - (System.nanoTime() - start);
                if (aheadNanos > 0) {
                    try {
                        TimeUnit.NANOSECONDS.sleep(aheadNanos);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted", e);
                    }
                }
            }
            return n;
        }

        long total() {
            return total;
        }

        long rate() {
            return total * 1_000_000_000L / Math.max(1L, System.nanoTime() - start);
        }
    }

    private int startMtlsServer(boolean netty, Path trust, ConfigSnapshot store) throws Exception {
        TlsManager tlsManager = new TlsManager(new TlsConfig(dir.resolve("server.pem"), dir.resolve("server.p12"),
                trust, true, List.of("TLS_AES_256_GCM_SHA384"), List.of("TLSv1.3"), PASS));
        // Enforced notAfter, leeway 0: the connection is torn down CREDENTIAL_EXPIRED at the certificate's notAfter.
        EdgeCertGate gate = new EdgeCertGate(RevocationPolicy.OFF, null,
                new CredentialExpiryPolicy(0.20, 30_000L, 300_000L, 0.10, 300_000L, 3_600_000L, 0L), true);
        RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(new MetricsRegistry());
        SlowConsumerGovernor governor = new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), metrics);
        InetSocketAddress bind = new InetSocketAddress("127.0.0.1", 0);
        Map<Integer, CommitNotificationSource> sources = Map.of(0, new FanOutBuffer(16));
        Map<Integer, ReplaySource> replays = Map.of(0, new SnapshotReplaySource(() -> store));
        server = netty
                ? new NettyFanOutServer(sources, replays, new int[]{0}, SINGLE_SHARD,
                        WatchCursor.INITIAL_TOPOLOGY_EPOCH, bind, tlsManager, FanOutConfig.defaults(),
                        FanOutServer.DEFAULT_TRANSPORT_QUEUE_FRAMES, FanOutServer.DEFAULT_MAX_SESSIONS,
                        governor, metrics, Clock.system(), null, null, gate)
                : new FanOutServer(sources, replays, new int[]{0}, SINGLE_SHARD,
                        WatchCursor.INITIAL_TOPOLOGY_EPOCH, bind, tlsManager, FanOutConfig.defaults(),
                        FanOutServer.DEFAULT_TRANSPORT_QUEUE_FRAMES, FanOutServer.DEFAULT_MAX_SESSIONS,
                        governor, metrics, Clock.system(), null, null, gate);
        server.start();
        return server.localPort();
    }

    private static EdgeFrame readFrame(DataInputStream in) throws IOException {
        int length;
        try {
            length = in.readInt();
        } catch (java.io.EOFException eof) {
            return null;
        }
        byte[] header = {(byte) (length >>> 24), (byte) (length >>> 16), (byte) (length >>> 8), (byte) length};
        byte[] frame = new byte[EdgeFrameCodec.peekLength(header)];
        System.arraycopy(header, 0, frame, 0, 4);
        in.readFully(frame, 4, frame.length - 4);
        return EdgeFrameCodec.decode(frame);
    }

    /** {@code values} of 512 KiB (one shared array): two per 1 MiB snapshot chunk. */
    private static ConfigSnapshot largeStore(int values) {
        byte[] v = new byte[512 * 1024];
        java.util.Arrays.fill(v, (byte) 'x');
        HamtMap<String, VersionedValue> data = HamtMap.empty();
        for (int i = 0; i < values; i++) {
            data = data.put("big/" + i, new VersionedValue(v, 1L, T0));
        }
        return new ConfigSnapshot(data, 1L, T0);
    }

    private static SSLContext clientContext(Path keyStore, Path trust) throws Exception {
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(load(keyStore), PASS);
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(load(trust));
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
