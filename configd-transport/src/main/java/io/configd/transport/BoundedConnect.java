package io.configd.transport;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * A connect to a host name whose name lookup is inside the connect timeout.
 * <p>
 * {@code socket.connect(new InetSocketAddress(host, port), timeoutMs)} bounds the TCP connect only: the
 * {@link InetSocketAddress} constructor resolves {@code host} first, on the calling thread, for as long as the resolver
 * takes (a resolver that does not answer takes 5 s per attempt and server under glibc's defaults). Here the lookup runs
 * on a virtual thread and the caller waits for it no longer than the timeout; the connect then gets what is left of
 * it. A lookup given up on is left to finish on its own thread, which holds no socket. The address is resolved by
 * {@link InetAddress#getByName}, as the {@link InetSocketAddress} constructor does, so a TLS socket connected to it
 * keeps the host name for SNI and endpoint identification.
 */
public final class BoundedConnect {

    private BoundedConnect() {
    }

    /**
     * Resolves {@code host} and connects {@code socket} to it, the two together within {@code timeoutMs}.
     *
     * @throws SocketTimeoutException if the lookup and the connect have not completed within {@code timeoutMs}
     * @throws java.net.UnknownHostException if {@code host} does not resolve
     */
    public static void connect(Socket socket, String host, int port, int timeoutMs) throws IOException {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        InetSocketAddress resolved = resolve(host, port, timeoutMs);
        long leftMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
        if (leftMs <= 0) {
            throw new SocketTimeoutException("connect to " + host + ":" + port + " did not complete within "
                    + timeoutMs + " ms");
        }
        socket.connect(resolved, (int) leftMs);
    }

    /**
     * Resolves {@code host} within {@code timeoutMs}, on a virtual thread.
     *
     * @throws SocketTimeoutException if the lookup has not completed within {@code timeoutMs}
     * @throws java.net.UnknownHostException if {@code host} does not resolve
     */
    public static InetSocketAddress resolve(String host, int port, int timeoutMs) throws IOException {
        InetSocketAddress literal = literal(host, port);
        if (literal != null) {
            return literal;
        }
        FutureTask<InetAddress> lookup = new FutureTask<>(() -> InetAddress.getByName(host));
        Thread.ofVirtual().name("name-lookup").start(lookup);
        try {
            return new InetSocketAddress(lookup.get(timeoutMs, TimeUnit.MILLISECONDS), port);
        } catch (TimeoutException e) {
            throw lookupTimedOut(host, timeoutMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while resolving " + host);
        } catch (ExecutionException e) {
            throw asIOException(e.getCause());
        }
    }

    /**
     * Resolves {@code host} on a virtual thread, for a caller that must not block (an event loop). The future fails
     * with a {@link SocketTimeoutException} if the lookup has not completed within {@code timeoutMs}, and with the
     * lookup's {@link java.net.UnknownHostException} if {@code host} does not resolve.
     */
    public static CompletableFuture<InetSocketAddress> resolveAsync(String host, int port, int timeoutMs) {
        InetSocketAddress literal = literal(host, port);
        if (literal != null) {
            return CompletableFuture.completedFuture(literal);
        }
        CompletableFuture<InetSocketAddress> lookup = new CompletableFuture<>();
        Thread.ofVirtual().name("name-lookup").start(() -> {
            try {
                lookup.complete(new InetSocketAddress(InetAddress.getByName(host), port));
            } catch (IOException | RuntimeException e) {
                lookup.completeExceptionally(e);
            }
        });
        return lookup.completeOnTimeout(null, timeoutMs, TimeUnit.MILLISECONDS).thenCompose(resolved ->
                resolved != null ? CompletableFuture.completedFuture(resolved)
                        : CompletableFuture.failedFuture(lookupTimedOut(host, timeoutMs)));
    }

    /** {@code host} as an address if it is an IP literal, which needs no lookup; otherwise null. */
    public static InetSocketAddress literal(String host, int port) {
        try {
            return new InetSocketAddress(InetAddress.ofLiteral(host), port);
        } catch (IllegalArgumentException notALiteral) {
            return null;
        }
    }

    private static SocketTimeoutException lookupTimedOut(String host, int timeoutMs) {
        return new SocketTimeoutException("name lookup for " + host + " did not complete within " + timeoutMs + " ms");
    }

    private static IOException asIOException(Throwable cause) {
        if (cause instanceof IOException io) {
            return io;
        }
        if (cause instanceof RuntimeException re) {
            throw re;
        }
        if (cause instanceof Error err) {
            throw err;
        }
        return new IOException(cause);
    }
}
