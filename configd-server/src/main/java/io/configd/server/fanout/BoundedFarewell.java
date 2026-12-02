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
 *       {@link WriteProgressCounter} at the pipeline head does not move), counted from the later of the farewell's
 *       write and the last byte taken, so a client that stops reading is released that long after its last byte,
 *       while one that keeps reading gets the frames queued for it and then the farewell;</li>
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
     * Resets the channel once {@link FanOutServer#BYE_WRITE_TIMEOUT_MS} has passed since the later of the farewell's
     * write and the last byte the socket took, or once the ceiling has passed, whichever comes first. It wakes when
     * the earlier of the two could next be due, so the reset follows the last byte by the bound, not by up to twice it.
     */
    private static final class Watchdog implements Runnable {

        private static final long STALL_NANOS = TimeUnit.MILLISECONDS.toNanos(FanOutServer.BYE_WRITE_TIMEOUT_MS);

        private final Channel ch;
        private final WriteProgressCounter progress;
        private final long startNanos;
        private final long ceilingAtNanos;
        private ScheduledFuture<?> next;

        Watchdog(Channel ch, long ceilingMs) {
            this.ch = ch;
            this.progress = ch.pipeline().get(WriteProgressCounter.class);
            if (progress != null) {
                progress.timeProgress();
            }
            this.startNanos = System.nanoTime();
            this.ceilingAtNanos = startNanos + TimeUnit.MILLISECONDS.toNanos(ceilingMs);
            schedule(STALL_NANOS);
        }

        @Override
        public void run() {
            long now = System.nanoTime();
            long idleNanos = now - lastProgressNanos();
            if (idleNanos >= STALL_NANOS || ceilingAtNanos - now <= 0) {
                reset(ch);
                return;
            }
            schedule(STALL_NANOS - idleNanos);
        }

        void cancel() {
            next.cancel(false);
        }

        private void schedule(long inNanos) {
            long untilCeiling = Math.max(0L, ceilingAtNanos - System.nanoTime());
            next = ch.eventLoop().schedule(this, Math.min(inNanos, untilCeiling), TimeUnit.NANOSECONDS);
        }

        /** The later of the farewell's write and the socket's last byte. */
        private long lastProgressNanos() {
            if (progress == null) {
                return startNanos;
            }
            long last = progress.lastProgressNanos();
            return last - startNanos > 0 ? last : startNanos;
        }
    }
}
