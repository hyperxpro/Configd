package io.configd.server.fanout;

import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelOption;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * The close of a Netty edge connection behind its farewell {@code ERROR_CLOSE} (RFC 06 F10-3). The farewell queues
 * behind every frame written before it, so a client that has stopped reading never takes it, and one that is reading
 * takes it once it has read the frames ahead of it. The channel closes once the farewell is out, and is reset before
 * that when either bound runs out:
 * <ul>
 *   <li>{@link FanOutServer#BYE_WRITE_TIMEOUT_MS} passes with the socket taking no byte (the
 *       {@link WriteProgressCounter} at the pipeline head does not move), so a client that reads nothing is released
 *       within that bound, while one that keeps reading gets the frames queued for it and then the farewell;</li>
 *   <li>the ceiling passes since the farewell was written, so a client that reads a byte now and then cannot hold a
 *       torn-down connection, its queued frames and its session slot. It is {@link FanOutServer#farewellCeilingMs}
 *       behind a session's frames, and {@link FanOutServer#BYE_WRITE_TIMEOUT_MS} before authentication, where
 *       nothing is queued ahead of the farewell.</li>
 * </ul>
 * The reset (SO_LINGER 0, closed from the pipeline head) fails and releases every queued write, and channelInactive
 * frees the slot. {@link #closeAfter} runs on the channel's event loop; {@link #reset} may be called from any thread.
 */
final class BoundedFarewell {

    private BoundedFarewell() {
    }

    /** Closes the channel of {@code farewell} once that write is out, within the two bounds above. */
    static void closeAfter(ChannelFuture farewell, long ceilingMs) {
        Channel ch = farewell.channel();
        if (farewell.isDone()) {
            ch.close();
            return;
        }
        Watchdog watchdog = new Watchdog(ch, ceilingMs);
        farewell.addListener(f -> {
            watchdog.cancel();
            ch.close();
        });
    }

    /**
     * Resets {@code ch}: SO_LINGER 0 makes the close a reset, so the kernel drops the bytes the peer never read rather
     * than keeping them after the close, and the close starts at the pipeline head, below any SslHandler, whose
     * close_notify would otherwise wait behind those same bytes for its own flush timeout (3 s) before the channel
     * closed. Called off the event loop, it runs as a task there, after whatever the loop already has queued for the
     * channel, such as a graceful close, which it then cuts short if that is still waiting.
     */
    static void reset(Channel ch) {
        if (!ch.eventLoop().inEventLoop()) {
            try {
                ch.eventLoop().execute(() -> reset(ch));
            } catch (RejectedExecutionException loopShutDown) {
                // nothing runs on that loop any more, a close included
            }
            return;
        }
        if (!ch.isOpen()) {
            return;
        }
        ch.config().setOption(ChannelOption.SO_LINGER, 0);
        ch.pipeline().firstContext().close();
    }

    /**
     * Every {@link FanOutServer#BYE_WRITE_TIMEOUT_MS}, resets the channel unless the socket has taken bytes since the
     * last check; at the ceiling, resets it whatever it has taken.
     */
    private static final class Watchdog implements Runnable {

        private static final long STALL_NANOS = TimeUnit.MILLISECONDS.toNanos(FanOutServer.BYE_WRITE_TIMEOUT_MS);

        private final Channel ch;
        private final WriteProgressCounter progress;
        private final long ceilingAtNanos;
        private long written;
        private ScheduledFuture<?> next;

        Watchdog(Channel ch, long ceilingMs) {
            this.ch = ch;
            this.progress = ch.pipeline().get(WriteProgressCounter.class);
            this.ceilingAtNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ceilingMs);
            this.written = written();
            schedule();
        }

        @Override
        public void run() {
            long now = written();
            if (now == written || ceilingAtNanos - System.nanoTime() <= 0) {
                reset(ch);
                return;
            }
            written = now;
            schedule();
        }

        void cancel() {
            next.cancel(false);
        }

        private void schedule() {
            long untilCeiling = Math.max(0L, ceilingAtNanos - System.nanoTime());
            next = ch.eventLoop().schedule(this, Math.min(STALL_NANOS, untilCeiling), TimeUnit.NANOSECONDS);
        }

        private long written() {
            return progress != null ? progress.bytesWritten() : 0L;
        }
    }
}
