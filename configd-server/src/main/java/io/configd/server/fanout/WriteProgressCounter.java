package io.configd.server.fanout;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufHolder;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelProgressiveFuture;
import io.netty.channel.ChannelProgressiveFutureListener;
import io.netty.channel.ChannelProgressivePromise;
import io.netty.channel.ChannelPromise;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Counts the bytes a channel has written to its socket as the socket takes them, partial writes included: the
 * connection's {@code TransportSink.bytesWritten}. It must be the first handler of the pipeline, below any
 * {@code SslHandler}, so that it sees what the socket is given (TLS records on an mTLS connection) and the count moves
 * whenever the kernel takes part of one. A write completion alone would move it only once a whole frame was out, which
 * for a 1 MiB snapshot chunk on a slow link is longer than the stall window. Each write's promise is replaced by a
 * progressive one, completed into the original. Once {@link #timeProgress} has been called it also records when it
 * last counted a byte, so that a bound on the time without progress runs from the last byte rather than from wherever
 * a periodic check happens to fall; until then a write costs no clock read. Written on the event loop; read from any
 * thread.
 */
final class WriteProgressCounter extends ChannelOutboundHandlerAdapter {

    private final AtomicLong written = new AtomicLong();
    private volatile long lastProgressNanos;
    private volatile boolean timed;

    long bytesWritten() {
        return written.get();
    }

    /** Starts recording when the count moves, from now: {@link #lastProgressNanos} is now until it next moves. */
    void timeProgress() {
        lastProgressNanos = System.nanoTime();
        timed = true;
    }

    /** {@link System#nanoTime()} when the count last moved since {@link #timeProgress}, or when that was called. */
    long lastProgressNanos() {
        return lastProgressNanos;
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
        long size = msg instanceof ByteBuf b ? b.readableBytes()
                : msg instanceof ByteBufHolder h ? h.content().readableBytes() : 0L;
        ChannelProgressivePromise progressive = ctx.newProgressivePromise();
        progressive.addListener(new ChannelProgressiveFutureListener() {
            private long counted;

            @Override
            public void operationProgressed(ChannelProgressiveFuture future, long progress, long total) {
                if (progress > counted) {
                    if (timed) {
                        lastProgressNanos = System.nanoTime();
                    }
                    written.addAndGet(progress - counted);
                    counted = progress;
                }
            }

            @Override
            public void operationComplete(ChannelProgressiveFuture future) {
                if (future.isSuccess()) {
                    // Bytes a transport completed without reporting them as progress count on completion.
                    if (size > counted) {
                        if (timed) {
                            lastProgressNanos = System.nanoTime();
                        }
                        written.addAndGet(size - counted);
                    }
                    promise.trySuccess();
                } else if (future.isCancelled()) {
                    promise.cancel(false);
                } else {
                    promise.tryFailure(future.cause());
                }
            }
        });
        ctx.write(msg, progressive);
    }
}
