package io.configd.transport;

import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.net.Socket;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * Socket close that returns within a bound when another thread is blocked writing to a peer that reads nothing.
 * <p>
 * A graceful {@link SSLSocket#close()} takes the TLS record lock to send close_notify and, with SO_LINGER unset,
 * waits for that lock however long it takes. A writer blocked in a write to a peer that reads nothing holds it for as
 * long as the peer reads nothing, so the close waits with it. With SO_LINGER set, the close waits for the lock no
 * longer than the linger time, then shuts the socket down under the writer and closes it, which fails the stuck write.
 * A plain socket's close never waits: it fails a blocked write at once.
 * <p>
 * Closing is graceful first, so a peer that is reading still gets the close_notify after everything written before
 * it; only a close that has not finished within its bound becomes a reset, which discards what the peer has not read.
 */
public final class BoundedClose {

    private BoundedClose() {
    }

    /**
     * Closes {@code socket} gracefully, with a TLS close_notify first, unless that has not finished within
     * {@code graceMs}; then resets it. Null-tolerant.
     */
    public static void closeWithin(Socket socket, long graceMs) {
        awaitClosedOrReset(socket, startClose(socket), System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(graceMs));
    }

    /**
     * Starts a graceful close and returns the thread running it, or null once a plain (or null) socket is closed.
     * Pair each non-null result with {@link #awaitClosedOrReset}; starting every close first and then awaiting them
     * against one deadline bounds the shutdown of many connections by one bound rather than one each.
     */
    public static Thread startClose(Socket socket) {
        if (!(socket instanceof SSLSocket)) {
            closeQuietly(socket);
            return null;
        }
        return Thread.ofVirtual().name("socket-close").start(() -> closeQuietly(socket));
    }

    /** Waits until {@code deadlineNanos} for {@code closer} to finish, and resets {@code socket} if it has not. */
    public static void awaitClosedOrReset(Socket socket, Thread closer, long deadlineNanos) {
        if (closer == null) {
            return;
        }
        try {
            long leftNanos = deadlineNanos - System.nanoTime();
            if (leftNanos > 0) {
                closer.join(Duration.ofNanos(leftNanos));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (closer.isAlive()) {
            reset(socket);
        }
    }

    /**
     * Closes {@code socket} with SO_LINGER 0: a TCP reset that drops what the peer has not read. It returns while
     * another thread is blocked writing to the socket, and while a graceful close is still waiting for that writer.
     */
    public static void reset(Socket socket) {
        if (socket == null) {
            return;
        }
        try {
            socket.setSoLinger(true, 0);
        } catch (IOException ignored) {
            // already closed
        }
        closeQuietly(socket);
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // best effort
            }
        }
    }
}
