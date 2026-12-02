package io.configd.transport;

import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A TLS handshake bounded in all, not only per read.
 * <p>
 * {@link SSLSocket#startHandshake()} under {@link Socket#setSoTimeout} bounds each socket read the handshake makes, so
 * a peer that sends its handshake a byte at a time, each within the timeout, keeps the handshake going for as long as
 * it likes. {@link #completeWithin} keeps that per-read timeout and adds a deadline: a handshake that has not completed
 * when it falls due has its socket reset ({@link BoundedClose#reset}), which fails the blocked handshake.
 * <p>
 * Exactly one of two things happens to each handshake: it completes before the deadline and the deadline is
 * cancelled, or the deadline resets the socket and the handshake fails with a {@link SocketTimeoutException}. A
 * handshake that {@link #completeWithin} reports as complete is never reset afterwards. Nothing is interrupted.
 */
public final class TlsHandshake {

    /**
     * One daemon thread for every pending deadline. A cancelled deadline leaves the queue at once, and the thread ends
     * once no deadline has been pending for a while.
     */
    private static final ScheduledThreadPoolExecutor DEADLINES = newDeadlineScheduler();

    private TlsHandshake() {
    }

    /**
     * Runs {@code socket}'s handshake, giving up {@code timeoutMs} after the call whatever the peer sends meanwhile.
     * Leaves the socket's read timeout at {@code timeoutMs}; the caller sets the one it reads with afterwards.
     *
     * @throws SocketTimeoutException if the handshake has not completed within {@code timeoutMs}; the socket is reset
     * @throws IOException            if the handshake failed otherwise, as {@link SSLSocket#startHandshake()} reports
     */
    public static void completeWithin(SSLSocket socket, int timeoutMs) throws IOException {
        if (timeoutMs <= 0) {
            throw new IllegalArgumentException("timeoutMs must be positive: " + timeoutMs);
        }
        socket.setSoTimeout(timeoutMs);
        Deadline deadline = new Deadline(socket);
        ScheduledFuture<?> timer = DEADLINES.schedule(deadline, timeoutMs, TimeUnit.MILLISECONDS);
        try {
            socket.startHandshake();
        } catch (IOException e) {
            throw deadline.settle(timer) ? e : timedOut(timeoutMs, e);
        } catch (RuntimeException | Error e) {
            deadline.settle(timer);
            throw e;
        }
        if (!deadline.settle(timer)) {
            // The handshake completed as the deadline fell due, and the deadline has reset the socket.
            throw timedOut(timeoutMs, null);
        }
    }

    /** Package-private for the tests: deadlines scheduled and neither due nor cancelled yet. */
    static int pendingDeadlines() {
        return DEADLINES.getQueue().size();
    }

    private static SocketTimeoutException timedOut(int timeoutMs, IOException cause) {
        SocketTimeoutException e =
                new SocketTimeoutException("TLS handshake did not complete within " + timeoutMs + " ms");
        if (cause != null) {
            e.initCause(cause);
        }
        return e;
    }

    private static ScheduledThreadPoolExecutor newDeadlineScheduler() {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "tls-handshake-deadline");
            t.setDaemon(true);
            return t;
        });
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.setKeepAliveTime(30, TimeUnit.SECONDS);
        scheduler.allowCoreThreadTimeOut(true);
        return scheduler;
    }

    /** One handshake's deadline, settled once: by the handshake ending, or by the deadline falling due. */
    private static final class Deadline implements Runnable {

        private final SSLSocket socket;
        private final AtomicBoolean settled = new AtomicBoolean();

        Deadline(SSLSocket socket) {
            this.socket = socket;
        }

        /** Called once the handshake has ended; true if it ended first, and the deadline will not fire. */
        boolean settle(ScheduledFuture<?> timer) {
            if (!settled.compareAndSet(false, true)) {
                return false;
            }
            timer.cancel(false);
            return true;
        }

        @Override
        public void run() {
            if (settled.compareAndSet(false, true)) {
                // Off the shared thread: a close can block on a send buffer the peer does not drain.
                Thread.ofVirtual().name("tls-handshake-reset").start(() -> BoundedClose.reset(socket));
            }
        }
    }
}
