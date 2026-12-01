package io.configd.server.fanout;

import io.configd.common.Clock;
import io.configd.distribution.FanOutBuffer;
import io.configd.distribution.SnapshotReplaySource;
import io.configd.distribution.fanout.FanOutConfig;
import io.configd.distribution.fanout.FanOutSessionMetrics;
import io.configd.distribution.fanout.SlowConsumerGovernor;
import io.configd.distribution.fanout.SlowConsumerPolicyConfig;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.observability.MetricsRegistry;
import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import io.configd.store.VersionedValue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-13 finding V13-2: the no-progress bound is not the "2 s in which the socket takes no byte" RFC 06 F10-3 states.
 * Both transports sample the write count at fixed 2 s steps counted from the teardown ({@code BoundedFarewell.Watchdog}
 * reschedules itself every {@code BYE_WRITE_TIMEOUT_MS}; {@code FanOutServer.awaitWriterWhileItWrites} joins the writer
 * in 2 s slices) and reset only at a step whose whole preceding step saw no byte. A client that stops reading just
 * after a step is therefore reset almost two steps later: up to 4 s without a byte, not 2 s.
 *
 * <p>RFC 06 F10-3 (#113): "resets the connection ... when either of two bounds runs out first: 2 s
 * ({@code FanOutServer.BYE_WRITE_TIMEOUT_MS}) pass in which the socket takes no byte of them". A client reads its
 * snapshot at 10 MB/s, sends a corrupt frame (teardown {@code FRAME_CORRUPT}, behind ~64 MiB of queued frames), keeps
 * reading for 2.2 s after it, then stops reading. The server's socket takes its last byte within milliseconds of the
 * stop; by the RFC the connection is released 2 s later. The test allows 2 s + 900 ms after the later of the teardown
 * and the stop.
 *
 * <p>Control ({@code readAfterTeardownMs = -1000}): the client stops reading 1 s before the teardown, so its buffers
 * are full when the farewell is queued and the first 2 s step sees no byte: released 2 s after the teardown.
 */
@Tag("verify13-finding")
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class Verify13StallDetectionGranularityFindingTest {

    private static final long T0 = 1_700_000_000_000L;
    private static final long RATE = 10L * 1024 * 1024;

    private FanOutEndpoint server;
    private final List<Socket> clients = new ArrayList<>();

    @AfterEach
    void stop() throws InterruptedException {
        // Bounded (JUnit's @Timeout does not cover lifecycle methods): closes on a daemon thread, waited 10 s.
        List<Socket> toClose = new ArrayList<>(clients);
        FanOutEndpoint s = server;
        Thread closer = Thread.ofPlatform().daemon().start(() -> {
            for (Socket c : toClose) {
                try {
                    c.setSoLinger(true, 0);
                    c.close();
                } catch (IOException ignored) {
                }
            }
            if (s != null) {
                s.close();
            }
        });
        closer.join(10_000);
        assertTrue(!closer.isAlive(), "teardown did not finish within 10 s");
    }

    @ParameterizedTest(name = "{0} readAfterTeardownMs={1}")
    @CsvSource({"JDK,-1000", "NETTY,-1000", "JDK,2200", "NETTY,2200"})
    void aClientThatStopsReadingIsReleasedTwoSecondsAfterTheLastByte(String transport, long readAfterTeardownMs)
            throws Exception {
        SlowConsumerGovernor governor = new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), quiet());
        ConfigSnapshot store = largeStore(256);
        RegistryFanOutSessionMetrics metrics = new RegistryFanOutSessionMetrics(new MetricsRegistry());
        InetSocketAddress bind = new InetSocketAddress("127.0.0.1", 0);
        server = "JDK".equals(transport)
                ? new FanOutServer(bind, null, new FanOutBuffer(16), new SnapshotReplaySource(() -> store),
                        FanOutConfig.defaults(), FanOutServer.DEFAULT_TRANSPORT_QUEUE_FRAMES, 16, governor, metrics,
                        Clock.system())
                : new NettyFanOutServer(bind, null, new FanOutBuffer(16), new SnapshotReplaySource(() -> store),
                        FanOutConfig.defaults(), FanOutServer.DEFAULT_TRANSPORT_QUEUE_FRAMES, 16, governor, metrics,
                        Clock.system());
        server.start();
        BooleanSupplier released = server instanceof NettyFanOutServer n
                ? () -> n.acceptedConnections() == 0
                : () -> ((FanOutServer) server).bytesWrittenToClients() == 0L;

        Socket client = new Socket();
        client.setReceiveBufferSize(64 * 1024);
        client.connect(new InetSocketAddress("127.0.0.1", server.localPort()), 2_000);
        clients.add(client);
        client.setSoTimeout(10_000);
        client.getOutputStream().write(EdgeFrameCodec.encode(
                new EdgeFrame.Subscribe(true, List.of(), 0L, -1L, "edge-v13-granularity")));
        client.getOutputStream().flush();
        PacedInputStream paced = new PacedInputStream(client.getInputStream(), RATE);
        byte[] buf = new byte[16 * 1024];
        readUntil(paced, buf, System.nanoTime() + TimeUnit.SECONDS.toNanos(1));

        long stoppedAt = 0L;
        if (readAfterTeardownMs < 0) {
            stoppedAt = System.nanoTime();
            Thread.sleep(-readAfterTeardownMs);
        }
        byte[] corrupt = EdgeFrameCodec.encode(new EdgeFrame.CursorAck(1L));
        corrupt[corrupt.length - 1] ^= 0x5A;
        client.getOutputStream().write(corrupt);
        client.getOutputStream().flush();
        long tornDownAt = System.nanoTime();
        long before = paced.total();
        if (readAfterTeardownMs >= 0) {
            readUntil(paced, buf, tornDownAt + TimeUnit.MILLISECONDS.toNanos(readAfterTeardownMs));
            stoppedAt = System.nanoTime();
        }
        long readAfter = paced.total() - before;
        long lastByteAt = Math.max(tornDownAt, stoppedAt);
        assertTrue(!released.getAsBoolean(), "precondition: still draining when the client stops reading");
        // ... and now reads nothing.

        long deadline = lastByteAt + TimeUnit.SECONDS.toNanos(15);
        while (!released.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        long releasedAt = System.nanoTime();
        long releasedAfterLastMs = TimeUnit.NANOSECONDS.toMillis(releasedAt - lastByteAt);
        String detail = transport + ": the client stopped reading " + readAfterTeardownMs + " ms after the teardown"
                + " (reading " + readAfter + " bytes after it); the connection was released " + releasedAfterLastMs
                + " ms after the later of the two (" + TimeUnit.NANOSECONDS.toMillis(releasedAt - tornDownAt)
                + " ms after the teardown); RFC bound: " + FanOutServer.BYE_WRITE_TIMEOUT_MS + " ms with no byte taken";
        System.out.println("V13-2 " + detail);
        assertTrue(released.getAsBoolean(), "never released: " + detail);
        assertTrue(readAfter >= RATE * Math.max(0L, readAfterTeardownMs) / 1000 / 2,
                "precondition: the client kept the socket taking bytes until it stopped: " + detail);
        assertTrue(releasedAfterLastMs <= FanOutServer.BYE_WRITE_TIMEOUT_MS + 900L,
                "a connection whose socket takes no byte for 2 s is reset then (RFC 06 F10-3): " + detail);
    }

    private static void readUntil(PacedInputStream in, byte[] buf, long untilNanos) throws IOException {
        while (System.nanoTime() < untilNanos) {
            if (in.read(buf, 0, buf.length) < 0) {
                throw new IOException("EOF while reading the backlog");
            }
        }
    }

    private static FanOutSessionMetrics quiet() {
        return new FanOutSessionMetrics() {
            @Override public void onNotifyBatch(int n, int bytes) { }
            @Override public void onQueueDepth(int depth) { }
            @Override public void onSlowConsumerWarning() { }
            @Override public void onDemotion(String reason) { }
            @Override public void onSnapshotTransfer() { }
            @Override public void onHeartbeat() { }
            @Override public void onSessionClosed(String reason) { }
            @Override public void onQuarantine() { }
        };
    }

    /** {@code values} of 512 KiB: two per 1 MiB snapshot chunk. */
    private static ConfigSnapshot largeStore(int values) {
        byte[] v = new byte[512 * 1024];
        java.util.Arrays.fill(v, (byte) 'x');
        HamtMap<String, VersionedValue> data = HamtMap.empty();
        for (int i = 0; i < values; i++) {
            data = data.put("big/" + i, new VersionedValue(v, 1L, T0));
        }
        return new ConfigSnapshot(data, 1L, T0);
    }
}
