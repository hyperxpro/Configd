package io.configd.server.fanout;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioSocketChannel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The reference transports' write progress ({@code TransportSink.bytesWritten}), which the driver's stall rule reads as
 * the client reading (RFC 02 W8-6): it must move while a frame is still being written, not only once it is out, or a
 * slow client reading a 1 MiB snapshot chunk looks stalled for as long as the chunk takes.
 */
@Timeout(60)
class WriteProgressCounterTest {

    /** Far more than a loopback socket's send buffer plus a 64 KiB receive buffer can hold. */
    private static final int WRITE_BYTES = 16 * 1024 * 1024;

    private static final int PEER_RECEIVE_BUFFER = 64 * 1024;

    @Test
    void nettyCountsBytesAsTheSocketTakesThemBeforeTheWriteCompletes() throws Exception {
        MultiThreadIoEventLoopGroup group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        try (ServerSocket listener = listener()) {
            WriteProgressCounter counter = new WriteProgressCounter();
            Channel ch = new Bootstrap().group(group).channel(NioSocketChannel.class).handler(counter)
                    .connect(listener.getLocalSocketAddress()).sync().channel();
            try (Socket peer = listener.accept()) {
                ChannelFuture write = ch.writeAndFlush(Unpooled.wrappedBuffer(new byte[WRITE_BYTES]));
                long taken = awaitCountAbove(counter, 0L);
                assertFalse(write.isDone(), "precondition: the socket buffers cannot hold the whole write");

                InputStream in = peer.getInputStream();
                counter.timeProgress();
                long beforeRead = System.nanoTime();
                readFully(in, 4 * 1024 * 1024);
                long more = awaitCountAbove(counter, taken);
                assertFalse(write.isDone(), "precondition: the write is still in progress");
                assertTrue(more < WRITE_BYTES, "counted " + more + " of a write still in progress");
                assertTrue(counter.lastProgressNanos() - beforeRead > 0,
                        "the time of the last progress moves while the write is in progress");

                readFully(in, WRITE_BYTES - 4 * 1024 * 1024);
                assertTrue(write.await(20, TimeUnit.SECONDS), "the write completed");
                assertTrue(write.isSuccess(), "the write's own promise is completed: " + write.cause());
                assertEquals(WRITE_BYTES, counter.bytesWritten(), "every byte counted once");
            } finally {
                ch.close().sync();
            }
        } finally {
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
        }
    }

    @Test
    void nettyFailsTheWritesOwnPromiseWhenThePeerResets() throws Exception {
        MultiThreadIoEventLoopGroup group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        try (ServerSocket listener = listener()) {
            WriteProgressCounter counter = new WriteProgressCounter();
            Channel ch = new Bootstrap().group(group).channel(NioSocketChannel.class).handler(counter)
                    .connect(listener.getLocalSocketAddress()).sync().channel();
            Socket peer = listener.accept();
            ChannelFuture write = ch.writeAndFlush(Unpooled.wrappedBuffer(new byte[WRITE_BYTES]));
            awaitCountAbove(counter, 0L);
            peer.setSoLinger(true, 0);
            peer.close(); // RST
            assertTrue(write.await(20, TimeUnit.SECONDS), "the write ended");
            assertFalse(write.isSuccess(), "a write the peer reset was reported as written");
            ch.close().sync();
        } finally {
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
        }
    }

    @Test
    void jdkWritesAFrameInSlicesAndCountsEachAsTheSocketTakesIt() throws IOException {
        FanOutServer.WriteProgress written = new FanOutServer.WriteProgress();
        List<long[]> writes = new ArrayList<>(); // {offset, length, count when the write was made}
        int[] flushes = {0};
        OutputStream socket = new OutputStream() {
            @Override
            public void write(int b) {
                fail("frames are written as slices of the array");
            }

            @Override
            public void write(byte[] b, int off, int len) {
                writes.add(new long[]{off, len, written.bytes()});
            }

            @Override
            public void flush() {
                flushes[0]++;
            }
        };
        int slice = FanOutServer.WRITE_SLICE_BYTES;
        byte[] frame = new byte[2 * slice + 100];
        written.timeWrites();
        long before = System.nanoTime();
        FanOutServer.writeCounted(socket, frame, written);
        assertEquals(3, writes.size());
        assertArrayEquals(new long[]{0, slice, 0}, writes.get(0));
        assertArrayEquals(new long[]{slice, slice, slice}, writes.get(1));
        assertArrayEquals(new long[]{2L * slice, 100, 2L * slice}, writes.get(2));
        assertEquals(frame.length, written.bytes());
        assertTrue(written.lastWriteNanos() - before >= 0, "the time of the last slice is recorded");
        assertEquals(1, flushes[0], "one flush per frame");
    }

    private static ServerSocket listener() throws IOException {
        ServerSocket listener = new ServerSocket();
        listener.setReceiveBufferSize(PEER_RECEIVE_BUFFER); // fixed: no receive-buffer autotuning on accepted sockets
        listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        return listener;
    }

    private static long awaitCountAbove(WriteProgressCounter counter, long floor) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            long n = counter.bytesWritten();
            if (n > floor) {
                return n;
            }
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
        }
        fail("the count did not move past " + floor);
        return -1;
    }

    private static void readFully(InputStream in, int n) throws IOException {
        byte[] buf = new byte[64 * 1024];
        int left = n;
        while (left > 0) {
            int r = in.read(buf, 0, Math.min(buf.length, left));
            if (r < 0) {
                fail("the stream ended " + left + " bytes short");
            }
            left -= r;
        }
    }
}
