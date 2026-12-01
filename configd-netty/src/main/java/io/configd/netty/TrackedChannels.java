package io.configd.netty;

import io.netty.channel.Channel;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.GlobalEventExecutor;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * The channels a Netty server owns, closed explicitly on shutdown rather than left to event-loop teardown.
 *
 * <p>Teardown does not reliably close them: on Netty 4.2 before 4.2.21, {@code shutdownGracefully(0, ...)}
 * requested while a loop is running tasks terminates the loop without closing its registered channels
 * (netty/netty#17897). The leaked fd keeps the connection ESTABLISHED, so the remote end never gets a FIN;
 * a remote end that only sends never notices, because the kernel keeps ACKing into a buffer nobody reads.
 *
 * <p>Thread-safe. A tracked channel drops out of the set when it closes.
 */
public final class TrackedChannels {

    private final ChannelGroup channels = new DefaultChannelGroup("configd-tracked", GlobalEventExecutor.INSTANCE);

    /** Tracks {@code channel} until it closes. Call from its {@code ChannelInitializer}. */
    public void add(Channel channel) {
        channels.add(channel);
    }

    /** The number of tracked channels still open. */
    public int size() {
        return channels.size();
    }

    /** Applies {@code action} to each tracked channel still open. */
    public void forEach(Consumer<? super Channel> action) {
        channels.forEach(action);
    }

    /**
     * Closes {@code serverChannel} (stop accepting), then every tracked channel, waiting at most
     * {@code timeout} for each step. Call BEFORE shutting the event-loop groups down, and never from one of
     * their loops (it blocks on them).
     *
     * @param serverChannel the listen channel, or {@code null} if there is none
     * @param childGroup    the group the tracked channels are registered on, or {@code null}
     */
    public void closeAll(Channel serverChannel, EventLoopGroup childGroup, long timeout, TimeUnit unit) {
        if (serverChannel != null) {
            serverChannel.close().awaitUninterruptibly(timeout, unit);
        }
        if (childGroup != null) {
            // A child accepted just before the listener closed joins the set only when its queued
            // registration runs on its loop; a no-op through each (FIFO) loop orders this close after it.
            for (EventExecutor loop : childGroup) {
                try {
                    loop.submit(() -> { }).awaitUninterruptibly(timeout, unit);
                } catch (RejectedExecutionException alreadyShuttingDown) {
                    // nothing more can register on a loop that rejects tasks
                }
            }
        }
        channels.close().awaitUninterruptibly(timeout, unit);
    }
}
