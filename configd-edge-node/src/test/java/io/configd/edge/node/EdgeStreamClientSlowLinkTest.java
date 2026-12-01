package io.configd.edge.node;

import io.configd.common.Clock;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.EdgeSnapshotCodec;
import io.configd.edge.EdgeClientCore;
import io.configd.edge.StrongReadKeyClass;
import io.configd.observability.MetricsRegistry;
import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import io.configd.store.VersionedValue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The edge node's read-idle deadline (RFC 06 F6-8: {@code edge.heartbeat.silenceFactor} heartbeat intervals, 2 s by
 * default) on a slow link. A frame still arriving proves the server alive as much as a whole one: a 1 MiB snapshot
 * chunk takes longer than 2 s below about 512 KB/s, and an edge node that counted only whole frames abandoned the
 * chunk mid-transfer, reconnected at cursor 0 and was sent the snapshot again, forever. A server that sends nothing for
 * the deadline, mid-frame or between frames, is still left.
 *
 * <p>The server is a scripted socket speaking the legacy SUBSCRIBE plane, so the link's pace is exact.
 */
@Timeout(60)
class EdgeStreamClientSlowLinkTest {

    private static final long SNAPSHOT_SEQ = 5L;

    /** 200 KB/s: the ~900 KiB chunk takes about 4.6 s, more than twice the 2 s deadline. */
    private static final long LINK_BYTES_PER_SECOND = 200_000L;

    private ServerSocket listener;
    private final LinkedBlockingQueue<Socket> accepted = new LinkedBlockingQueue<>();
    private EdgeStreamClient client;

    @AfterEach
    void tearDown() throws IOException {
        if (client != null) {
            client.close();
        }
        if (listener != null) {
            listener.close();
        }
        for (Socket s : accepted) {
            s.close();
        }
    }

    @Test
    void aSnapshotChunkSlowerThanTheDeadlineStillArrives() throws Exception {
        EdgeClientCore core = startClient();
        Socket s = nextConnection();
        DataInputStream in = new DataInputStream(s.getInputStream());
        readFrame(in); // SUBSCRIBE
        OutputStream out = s.getOutputStream();
        byte[] body = EdgeSnapshotCodec.serialize(store(900 * 1024));
        List<EdgeFrame.SnapshotChunk> chunks = EdgeSnapshotCodec.chunk(body, EdgeFrameCodec.MAX_SNAPSHOT_CHUNK_BYTES);
        assertEquals(1, chunks.size(), "precondition: one chunk");
        out.write(EdgeFrameCodec.encode(new EdgeFrame.SubscribeOk(SNAPSHOT_SEQ, EdgeFrame.Mode.SNAPSHOT_FIRST, false)));
        out.write(EdgeFrameCodec.encode(new EdgeFrame.SnapshotBegin(SNAPSHOT_SEQ, 1, body.length)));
        out.flush();

        long started = System.nanoTime();
        try {
            writePaced(out, EdgeFrameCodec.encode(chunks.get(0)), LINK_BYTES_PER_SECOND);
        } catch (IOException e) {
            fail("the edge closed the connection " + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                    + " ms into a chunk that was still arriving: " + e);
        }
        long chunkMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertTrue(chunkMs > 2 * EdgeClientCore.DEFAULT_SILENCE_FACTOR * EdgeClientCore.DEFAULT_HEARTBEAT_MS,
                "precondition: the chunk took " + chunkMs + " ms, more than twice the deadline");
        out.write(EdgeFrameCodec.encode(new EdgeFrame.SnapshotEnd(SNAPSHOT_SEQ)));
        out.flush();

        await("the edge applied the snapshot", () -> core.currentVersion() == SNAPSHOT_SEQ);
        assertNull(accepted.poll(), "the edge reconnected while the chunk was still arriving");
    }

    /** A server that stops partway through a frame has sent nothing for the deadline: the edge leaves. */
    @Test
    void aServerThatStopsMidFrameIsLeftAfterTheDeadline() throws Exception {
        startClient();
        Socket s = nextConnection();
        DataInputStream in = new DataInputStream(s.getInputStream());
        readFrame(in);
        OutputStream out = s.getOutputStream();
        byte[] body = EdgeSnapshotCodec.serialize(store(900 * 1024));
        byte[] chunk = EdgeFrameCodec.encode(EdgeSnapshotCodec.chunk(body, EdgeFrameCodec.MAX_SNAPSHOT_CHUNK_BYTES).get(0));
        out.write(EdgeFrameCodec.encode(new EdgeFrame.SubscribeOk(SNAPSHOT_SEQ, EdgeFrame.Mode.SNAPSHOT_FIRST, false)));
        out.write(EdgeFrameCodec.encode(new EdgeFrame.SnapshotBegin(SNAPSHOT_SEQ, 1, body.length)));
        out.write(chunk, 0, chunk.length / 2);
        out.flush();
        long stoppedAt = System.nanoTime();

        Socket again = accepted.poll(10, TimeUnit.SECONDS);
        long afterMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stoppedAt);
        assertNotNull(again, "the edge stayed on a server that sent nothing for 10 s");
        long deadlineMs = EdgeClientCore.DEFAULT_SILENCE_FACTOR * EdgeClientCore.DEFAULT_HEARTBEAT_MS;
        assertTrue(afterMs >= deadlineMs, "the edge left after " + afterMs + " ms, before the " + deadlineMs
                + " ms deadline");
        accepted.add(again); // closed in tearDown
    }

    /** A server that sends nothing at all after SUBSCRIBE_OK is left after the deadline, as before. */
    @Test
    void aServerThatSendsNothingIsLeftAfterTheDeadline() throws Exception {
        startClient();
        Socket s = nextConnection();
        readFrame(new DataInputStream(s.getInputStream()));
        s.getOutputStream().write(EdgeFrameCodec.encode(
                new EdgeFrame.SubscribeOk(0L, EdgeFrame.Mode.TAIL, false)));
        s.getOutputStream().flush();
        Socket again = accepted.poll(10, TimeUnit.SECONDS);
        assertNotNull(again, "the edge stayed on a server that sent nothing for 10 s");
        accepted.add(again);
    }

    private EdgeClientCore startClient() throws IOException {
        listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        AtomicBoolean open = new AtomicBoolean(true);
        Thread acceptor = new Thread(() -> {
            while (open.get()) {
                try {
                    accepted.add(listener.accept());
                } catch (IOException e) {
                    open.set(false);
                }
            }
        }, "slow-link-accept");
        acceptor.setDaemon(true);
        acceptor.start();
        EdgeNodeMetrics metrics = new EdgeNodeMetrics(new MetricsRegistry());
        client = new EdgeStreamClient(
                List.of(InetSocketAddress.createUnresolved("127.0.0.1", listener.getLocalPort())),
                "edge-slow-link", List.of(), null, 50L, EdgeNodeConfig.DEFAULT_HEARTBEAT_SILENCE_FACTOR,
                Clock.system(), metrics, null, () -> { });
        EdgeClientCore core = new EdgeClientCore(Clock.system(), null, metrics.implausibleCounter(),
                StrongReadKeyClass.DEFAULT, client.sink(), EdgeClientCore.DEFAULT_HEARTBEAT_MS,
                EdgeClientCore.DEFAULT_SILENCE_FACTOR);
        metrics.bind(core);
        client.start(core);
        return core;
    }

    private Socket nextConnection() throws InterruptedException {
        Socket s = accepted.poll(10, TimeUnit.SECONDS);
        if (s == null) {
            fail("the edge did not connect");
        }
        return s;
    }

    private static ConfigSnapshot store(int valueBytes) {
        byte[] v = new byte[valueBytes];
        java.util.Arrays.fill(v, (byte) 'x');
        return new ConfigSnapshot(HamtMap.<String, VersionedValue>empty()
                .put("big/0", new VersionedValue(v, SNAPSHOT_SEQ, 0L)), SNAPSHOT_SEQ, 0L);
    }

    private static void readFrame(DataInputStream in) throws IOException {
        int length = in.readInt();
        byte[] header4 = {(byte) (length >>> 24), (byte) (length >>> 16), (byte) (length >>> 8), (byte) length};
        in.readFully(new byte[EdgeFrameCodec.peekLength(header4) - 4]);
    }

    private static void writePaced(OutputStream out, byte[] bytes, long bytesPerSecond) throws Exception {
        long start = System.nanoTime();
        for (int off = 0; off < bytes.length; off += 4096) {
            int n = Math.min(4096, bytes.length - off);
            out.write(bytes, off, n);
            out.flush();
            long due = start + (off + (long) n) * 1_000_000_000L / bytesPerSecond;
            long wait = due - System.nanoTime();
            if (wait > 0) {
                TimeUnit.NANOSECONDS.sleep(wait);
            }
        }
    }

    private static void await(String what, BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            java.util.concurrent.locks.LockSupport.parkNanos(10_000_000L);
        }
        fail("not reached within 15 s: " + what);
    }
}
