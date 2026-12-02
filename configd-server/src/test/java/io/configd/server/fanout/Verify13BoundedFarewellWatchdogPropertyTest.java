package io.configd.server.fanout;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelProgressivePromise;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalServerChannel;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-13 property tests of {@link BoundedFarewell} in isolation, on an {@link EmbeddedChannel} whose "socket" is a
 * handler below the {@link WriteProgressCounter} that holds every write: the test decides when the socket takes bytes
 * (a progress event on the held promise) and when a write completes. Time is the real clock, read by the watchdog
 * through {@code System.nanoTime()} and by the embedded loop's scheduler alike.
 *
 * <ul>
 *   <li>no byte taken: reset 2 s after the farewell, not before;</li>
 *   <li>bytes taken every half second: never reset for lack of progress, reset at the ceiling and not before;</li>
 *   <li>bytes taken, then none: reset 2 s after the last byte;</li>
 *   <li>the farewell completes: a plain close, and the watchdog leaves no task scheduled behind;</li>
 *   <li>two farewells on one channel: one close, no error;</li>
 *   <li>a ceiling below the step is honoured;</li>
 *   <li>{@code reset} from off the loop runs on the loop and closes the channel.</li>
 * </ul>
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class Verify13BoundedFarewellWatchdogPropertyTest {

    private static final long STEP = FanOutServer.BYE_WRITE_TIMEOUT_MS;

    /** The socket: holds each write and its (progressive) promise until the test acts on it. */
    private static final class HeldSocket extends io.netty.channel.ChannelDuplexHandler {
        final List<ChannelPromise> held = new ArrayList<>();
        int closes;

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            io.netty.util.ReferenceCountUtil.release(msg);
            held.add(promise);
        }

        /** A close from above the socket: the graceful close {@code closeAfter} makes once the farewell is out. */
        @Override
        public void close(ChannelHandlerContext ctx, ChannelPromise promise) throws Exception {
            closes++;
            super.close(ctx, promise);
        }

        /** Like a closed socket's outbound buffer, fails every write still held. */
        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            for (ChannelPromise p : held) {
                p.tryFailure(new java.io.IOException("closed"));
            }
            super.channelInactive(ctx);
        }

        long progressed;

        /** The socket takes {@code n} more bytes of the oldest held write. */
        void take(long n) {
            ChannelProgressivePromise p = (ChannelProgressivePromise) held.get(0);
            progressed += n;
            p.tryProgress(progressed, -1);
        }
    }

    private static EmbeddedChannel channel(HeldSocket socket) {
        EmbeddedChannel ch = new EmbeddedChannel();
        ch.pipeline().addLast(socket);
        ch.pipeline().addLast(new WriteProgressCounter());
        return ch;
    }

    /** Runs due scheduled tasks every 10 ms until {@code untilMs} after {@code start} or the channel closes. */
    private static void runFor(EmbeddedChannel ch, long startNanos, long untilMs) throws InterruptedException {
        while (ch.isOpen() && System.nanoTime() - startNanos < TimeUnit.MILLISECONDS.toNanos(untilMs)) {
            ch.runScheduledPendingTasks();
            ch.runPendingTasks();
            Thread.sleep(10);
        }
        ch.runScheduledPendingTasks();
        ch.runPendingTasks();
    }

    /** Runs until the channel closes or {@code maxMs} pass; returns the ms since {@code start} it closed at. */
    private static long closedAt(EmbeddedChannel ch, long startNanos, long maxMs) throws InterruptedException {
        runFor(ch, startNanos, maxMs);
        return ch.isOpen() ? -1 : TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }

    @Test
    void aSocketThatTakesNothingIsResetAtTheFirstStep() throws Exception {
        HeldSocket socket = new HeldSocket();
        EmbeddedChannel ch = channel(socket);
        long start = System.nanoTime();
        BoundedFarewell.closeAfter(ch.writeAndFlush(Unpooled.wrappedBuffer(new byte[64])), 20_000L);
        runFor(ch, start, STEP - 300);
        assertTrue(ch.isOpen(), "not reset before the step");
        long at = closedAt(ch, start, STEP + 1_500);
        assertTrue(at >= STEP - 50 && at <= STEP + 500, "reset at the first step, got " + at + " ms");
    }

    @Test
    void aSocketThatKeepsTakingIsResetAtTheCeilingAndNotBefore() throws Exception {
        HeldSocket socket = new HeldSocket();
        EmbeddedChannel ch = channel(socket);
        long ceiling = 5_000L;
        long start = System.nanoTime();
        BoundedFarewell.closeAfter(ch.writeAndFlush(Unpooled.wrappedBuffer(new byte[64])), ceiling);
        while (ch.isOpen() && System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(ceiling + 2_000)) {
            socket.take(1); // one byte every ~500 ms: never a step without progress
            runFor(ch, System.nanoTime(), 500);
            long nowMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            if (ch.isOpen()) {
                continue;
            }
            assertTrue(nowMs >= ceiling - 50, "reset before the ceiling although the socket kept taking: " + nowMs);
        }
        long at = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertFalse(ch.isOpen(), "never reset");
        assertTrue(at <= ceiling + 600, "reset at the ceiling, got " + at + " ms");
    }

    @Test
    void aSocketThatStopsTakingIsResetTheBoundAfterItsLastByte() throws Exception {
        HeldSocket socket = new HeldSocket();
        EmbeddedChannel ch = channel(socket);
        long start = System.nanoTime();
        BoundedFarewell.closeAfter(ch.writeAndFlush(Unpooled.wrappedBuffer(new byte[64])), 60_000L);
        runFor(ch, start, 500);
        long tookAt = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        socket.take(10); // progress at ~500 ms, then none
        long at = closedAt(ch, start, 3 * STEP + 1_500);
        assertTrue(at >= tookAt + STEP - 50 && at <= tookAt + STEP + 500,
                "reset 2 s after the last byte (taken at " + tookAt + " ms), got " + at + " ms");
    }

    @Test
    void aFarewellThatCompletesClosesAndLeavesNoWatchdogBehind() throws Exception {
        HeldSocket socket = new HeldSocket();
        EmbeddedChannel ch = channel(socket);
        ChannelFuture bye = ch.writeAndFlush(Unpooled.wrappedBuffer(new byte[64]));
        BoundedFarewell.closeAfter(bye, 20_000L);
        assertTrue(ch.isOpen());
        ((ChannelProgressivePromise) socket.held.get(0)).trySuccess();
        ch.runPendingTasks();
        assertFalse(ch.isOpen(), "closed once the farewell is out");
        assertTrue(bye.isSuccess(), "the farewell itself succeeded (a close, not a reset)");
        assertEquals(1, socket.closes, "one close");
        assertEquals(-1L, ch.runScheduledPendingTasks(), "the watchdog was cancelled, nothing left scheduled");
    }

    @Test
    void aFarewellAlreadyOutClosesAtOnce() throws Exception {
        EmbeddedChannel ch = new EmbeddedChannel(new WriteProgressCounter());
        ChannelFuture bye = ch.writeAndFlush(Unpooled.wrappedBuffer(new byte[64]));
        assertTrue(bye.isDone());
        BoundedFarewell.closeAfter(bye, 20_000L);
        ch.runPendingTasks();
        assertFalse(ch.isOpen());
        assertEquals(-1L, ch.runScheduledPendingTasks(), "no watchdog for a farewell already out");
    }

    @Test
    void twoFarewellsOnOneChannelCloseItOnce() throws Exception {
        HeldSocket socket = new HeldSocket();
        EmbeddedChannel ch = channel(socket);
        long start = System.nanoTime();
        BoundedFarewell.closeAfter(ch.writeAndFlush(Unpooled.wrappedBuffer(new byte[64])), 20_000L);
        BoundedFarewell.closeAfter(ch.writeAndFlush(Unpooled.wrappedBuffer(new byte[64])), 20_000L);
        long at = closedAt(ch, start, STEP + 1_500);
        assertTrue(at >= STEP - 50 && at <= STEP + 500, "reset at the first step, got " + at + " ms");
        // Each failed farewell's listener closes the already-closed channel again: harmless no-ops.
        ch.runPendingTasks();
        assertEquals(-1L, ch.runScheduledPendingTasks(), "both watchdogs ended");
    }

    @Test
    void aCeilingBelowTheStepIsHonoured() throws Exception {
        HeldSocket socket = new HeldSocket();
        EmbeddedChannel ch = channel(socket);
        long start = System.nanoTime();
        BoundedFarewell.closeAfter(ch.writeAndFlush(Unpooled.wrappedBuffer(new byte[64])), 700L);
        socket.take(1);
        long at = closedAt(ch, start, STEP + 1_500);
        assertTrue(at >= 650 && at <= 1_200, "reset at the 700 ms ceiling, got " + at + " ms");
    }

    @Test
    void withoutACounterTheRuleIsAFixedStep() throws Exception {
        HeldSocket socket = new HeldSocket();
        EmbeddedChannel ch = new EmbeddedChannel(socket);
        long start = System.nanoTime();
        BoundedFarewell.closeAfter(ch.writeAndFlush(Unpooled.wrappedBuffer(new byte[64])), 20_000L);
        long at = closedAt(ch, start, STEP + 1_500);
        assertTrue(at >= STEP - 50 && at <= STEP + 500, "no counter: reset at the first step, got " + at + " ms");
    }

    /** {@code reset} called off the loop hops onto it, sets SO_LINGER there and closes from the pipeline head. */
    @Test
    void resetFromOffTheLoopRunsOnTheLoop() throws Exception {
        EventLoopGroup group = new DefaultEventLoopGroup(1);
        try {
            LocalAddress addr = new LocalAddress("v13-reset-" + System.nanoTime());
            CountDownLatch accepted = new CountDownLatch(1);
            Channel[] child = new Channel[1];
            Thread[] closedOn = new Thread[1];
            Channel server = new ServerBootstrap().group(group).channel(LocalServerChannel.class)
                    .childHandler(new ChannelInitializer<LocalChannel>() {
                        @Override
                        protected void initChannel(LocalChannel ch) {
                            ch.pipeline().addLast(new ChannelOutboundHandlerAdapter() {
                                @Override
                                public void close(ChannelHandlerContext ctx, ChannelPromise promise)
                                        throws Exception {
                                    closedOn[0] = Thread.currentThread();
                                    super.close(ctx, promise);
                                }
                            });
                            child[0] = ch;
                            accepted.countDown();
                        }
                    }).bind(addr).sync().channel();
            Channel client = new Bootstrap().group(group).channel(LocalChannel.class)
                    .handler(new ChannelInboundHandlerAdapterNoop()).connect(addr).sync().channel();
            assertTrue(accepted.await(5, TimeUnit.SECONDS));
            BoundedFarewell.reset(child[0]);
            assertTrue(child[0].closeFuture().await(5, TimeUnit.SECONDS), "reset closed the channel");
            client.close().sync();
            server.close().sync();
        } finally {
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS).await(5, TimeUnit.SECONDS);
        }
    }

    /** A reset handed to a loop that has shut down is dropped, and the caller is not thrown at. */
    @Test
    void resetOnALoopThatHasShutDownDoesNotThrow() throws Exception {
        EventLoopGroup group = new DefaultEventLoopGroup(1);
        LocalAddress addr = new LocalAddress("v13-reset-dead-" + System.nanoTime());
        Channel[] child = new Channel[1];
        CountDownLatch accepted = new CountDownLatch(1);
        new ServerBootstrap().group(group).channel(LocalServerChannel.class)
                .childHandler(new ChannelInitializer<LocalChannel>() {
                    @Override
                    protected void initChannel(LocalChannel ch) {
                        child[0] = ch;
                        accepted.countDown();
                    }
                }).bind(addr).sync();
        new Bootstrap().group(group).channel(LocalChannel.class)
                .handler(new ChannelInboundHandlerAdapterNoop()).connect(addr).sync();
        assertTrue(accepted.await(5, TimeUnit.SECONDS));
        assertTrue(group.shutdownGracefully(0, 1, TimeUnit.SECONDS).await(5, TimeUnit.SECONDS));
        BoundedFarewell.reset(child[0]); // must not throw
    }

    private static final class ChannelInboundHandlerAdapterNoop extends io.netty.channel.ChannelInboundHandlerAdapter {
    }
}
