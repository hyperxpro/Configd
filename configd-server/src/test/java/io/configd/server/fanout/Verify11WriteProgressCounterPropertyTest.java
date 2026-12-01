package io.configd.server.fanout;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioSocketChannel;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-11 properties of {@link WriteProgressCounter} (RFC 02 W8-6 write progress), beyond the round-10 tests: the
 * count on a transport that completes a write without reporting progress, and the promise contract callers rely on.
 */
@Timeout(120)
class Verify11WriteProgressCounterPropertyTest {

    /**
     * A transport that completes a write without reporting progress (an {@code EmbeddedChannel}, or any channel whose
     * {@code doWrite} removes the entry without {@code removeBytes}) still counts the write's bytes once, on
     * completion: the counter's top-up. The reference NIO/epoll/io_uring transports always report progress, so this is
     * the only way to reach the top-up branch.
     */
    @Test
    void aWriteCompletedWithoutProgressIsCountedOnCompletion() {
        WriteProgressCounter counter = new WriteProgressCounter();
        EmbeddedChannel ch = new EmbeddedChannel(counter);
        ChannelFuture f = ch.writeAndFlush(Unpooled.wrappedBuffer(new byte[12_345]));
        assertTrue(f.isSuccess(), "the caller's promise completed: " + f.cause());
        assertEquals(12_345L, counter.bytesWritten(), "a write completed without progress counted on completion");
        ch.writeAndFlush(Unpooled.wrappedBuffer(new byte[55]));
        assertEquals(12_400L, counter.bytesWritten(), "each write counted once");
        ByteBuf out;
        while ((out = ch.readOutbound()) != null) {
            out.release();
        }
        ch.finishAndReleaseAll();
    }

    /**
     * A write made with the channel's void promise that fails still fires {@code exceptionCaught}, as it does without
     * the counter (the counter fails the void promise, which fires the event). The peer resets mid-write.
     */
    @Test
    void aFailedVoidPromiseWriteStillReachesExceptionCaught() throws Exception {
        assertTrue(voidWriteFailureFiresExceptionCaught(false), "control: without the counter");
        assertTrue(voidWriteFailureFiresExceptionCaught(true), "with the counter installed first");
    }

    private static boolean voidWriteFailureFiresExceptionCaught(boolean withCounter) throws Exception {
        MultiThreadIoEventLoopGroup group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        CountDownLatch caught = new CountDownLatch(1);
        try (ServerSocket listener = new ServerSocket()) {
            listener.setReceiveBufferSize(64 * 1024);
            listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            Channel ch = new Bootstrap().group(group).channel(NioSocketChannel.class)
                    .handler(new ChannelInitializer<Channel>() {
                        @Override
                        protected void initChannel(Channel c) {
                            if (withCounter) {
                                c.pipeline().addLast(new WriteProgressCounter());
                            }
                            c.pipeline().addLast(new ChannelDuplexHandler() {
                                @Override
                                public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                                    caught.countDown();
                                }
                            });
                        }
                    })
                    .connect(listener.getLocalSocketAddress()).sync().channel();
            Socket peer = listener.accept();
            ch.writeAndFlush(Unpooled.wrappedBuffer(new byte[16 * 1024 * 1024]), ch.voidPromise());
            Thread.sleep(300);
            peer.setSoLinger(true, 0);
            peer.close();
            boolean fired = caught.await(20, TimeUnit.SECONDS);
            ch.close().sync();
            return fired;
        } finally {
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
        }
    }

    /**
     * Measurement, not a verdict: the counter's cost per write. (1) Single-thread {@code EmbeddedChannel}, a 64-byte
     * write plus the in-flight listener the fan-out transport adds, bytes allocated and ns per write, min of 5 rounds
     * of 200k after 400k warm-up. (2) A loopback NIO channel writing 2M 64-byte buffers (flush every 64) to a reader
     * that drains, writes per second, alternated A/B three times.
     */
    @Test
    @Tag("verify11-perf")
    void measureThePerWriteCost() throws Exception {
        for (int rep = 0; rep < 2; rep++) {
            long[] without = embedded(null);
            long[] with = embedded(new WriteProgressCounter());
            System.out.printf("V11-PERF embedded rep%d: without %d B/write %d ns/write; with %d B/write %d ns/write%n",
                    rep, without[0], without[1], with[0], with[1]);
        }
        for (int rep = 0; rep < 3; rep++) {
            long a = loopbackWritesPerSecond(false);
            long b = loopbackWritesPerSecond(true);
            System.out.printf("V11-PERF loopback rep%d: without %d writes/s; with %d writes/s (%.1f%%)%n",
                    rep, a, b, 100.0 * (b - a) / a);
        }
    }

    private static long[] embedded(ChannelHandler counter) {
        EmbeddedChannel ch = counter == null ? new EmbeddedChannel() : new EmbeddedChannel(counter);
        ByteBuf payload = Unpooled.directBuffer(64).writeZero(64);
        AtomicInteger inFlight = new AtomicInteger();
        com.sun.management.ThreadMXBean mx = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long bestBytes = Long.MAX_VALUE;
        long bestNs = Long.MAX_VALUE;
        for (int round = 0; round < 7; round++) {
            int n = round < 2 ? 200_000 : 200_000;
            long b0 = mx.getCurrentThreadAllocatedBytes();
            long t0 = System.nanoTime();
            for (int i = 0; i < n; i++) {
                inFlight.incrementAndGet();
                ch.writeAndFlush(payload.retainedDuplicate()).addListener(f -> inFlight.decrementAndGet());
                ByteBuf out = ch.readOutbound();
                out.release();
            }
            long ns = (System.nanoTime() - t0) / n;
            long bytes = (mx.getCurrentThreadAllocatedBytes() - b0) / n;
            if (round >= 2) {
                bestBytes = Math.min(bestBytes, bytes);
                bestNs = Math.min(bestNs, ns);
            }
        }
        payload.release();
        ch.finishAndReleaseAll();
        return new long[]{bestBytes, bestNs};
    }

    private static long loopbackWritesPerSecond(boolean withCounter) throws Exception {
        MultiThreadIoEventLoopGroup group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Channel ch = new Bootstrap().group(group).channel(NioSocketChannel.class)
                    .handler(new ChannelInitializer<Channel>() {
                        @Override
                        protected void initChannel(Channel c) {
                            if (withCounter) {
                                c.pipeline().addLast(new WriteProgressCounter());
                            }
                        }
                    })
                    .connect(listener.getLocalSocketAddress()).sync().channel();
            Socket peer = listener.accept();
            int total = 2_000_000;
            AtomicReference<Throwable> readerFailure = new AtomicReference<>();
            Thread reader = Thread.ofPlatform().start(() -> {
                try (InputStream in = peer.getInputStream()) {
                    byte[] buf = new byte[256 * 1024];
                    long left = (long) total * 64;
                    while (left > 0) {
                        int r = in.read(buf);
                        if (r < 0) {
                            break;
                        }
                        left -= r;
                    }
                } catch (Exception e) {
                    readerFailure.set(e);
                }
            });
            ByteBuf payload = Unpooled.directBuffer(64).writeZero(64);
            AtomicInteger inFlight = new AtomicInteger();
            long t0 = System.nanoTime();
            CountDownLatch done = new CountDownLatch(1);
            ch.eventLoop().execute(new Runnable() {
                int sent;

                @Override
                public void run() {
                    // Keep at most 4096 writes pending so the outbound buffer does not grow without bound.
                    while (sent < total && inFlight.get() < 4_096) {
                        inFlight.incrementAndGet();
                        ch.write(payload.retainedDuplicate()).addListener(f -> inFlight.decrementAndGet());
                        if (++sent % 64 == 0) {
                            ch.flush();
                        }
                    }
                    ch.flush();
                    if (sent < total) {
                        ch.eventLoop().execute(this);
                    } else {
                        done.countDown();
                    }
                }
            });
            assertTrue(done.await(60, TimeUnit.SECONDS), "writes queued");
            reader.join(60_000);
            long ns = System.nanoTime() - t0;
            payload.release();
            ch.close().sync();
            peer.close();
            assertEquals(null, readerFailure.get());
            return total * 1_000_000_000L / ns;
        } finally {
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
        }
    }
}
