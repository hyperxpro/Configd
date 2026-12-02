package io.configd.authn.oidc;

import com.nimbusds.jose.util.DefaultResourceRetriever;
import com.nimbusds.jose.util.Resource;
import com.nimbusds.jose.util.ResourceRetriever;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URL;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Fetches a resource over HTTP(S) within one deadline for the whole fetch, the connect timeout plus the read timeout.
 * <p>
 * The connect and read timeouts of {@link DefaultResourceRetriever} bound each connect and each read, so a server that
 * sends its response a byte at a time keeps the fetch going for as long as it likes, and the JWKS cache holds its
 * refresh lock for as long as the fetch runs. Each fetch here runs on a virtual thread of its own; when the deadline
 * passes the thread is interrupted, which closes the socket it is blocked on (see {@link java.net.Socket}), and the
 * fetch fails with an {@link IOException}. A name lookup cannot be interrupted: the fetch still fails at the deadline,
 * and its thread ends with the lookup.
 * <p>
 * A fetch that fails fast (refused, reset, an HTTP error) is tried once more within the same deadline, if more than
 * half of it is left. The retry sits here, inside the one deadline, rather than in the JWKS source: Nimbus's retry
 * layer would fetch again with a fresh deadline under the cache's refresh lock, and without any retry a single blip
 * spends one of the rate limiter's two fetches per window and can refuse a rotated key for the rest of that window.
 */
final class DeadlineResourceRetriever implements ResourceRetriever {

    private final DefaultResourceRetriever delegate;
    private final long deadlineMs;

    DeadlineResourceRetriever(int connectTimeoutMs, int readTimeoutMs, int sizeLimitBytes) {
        this.delegate = new DefaultResourceRetriever(connectTimeoutMs, readTimeoutMs, sizeLimitBytes);
        this.delegate.setDisconnectsAfterUse(true);
        this.deadlineMs = (long) connectTimeoutMs + readTimeoutMs;
    }

    /** The bound on one whole fetch, in milliseconds. */
    long deadlineMs() {
        return deadlineMs;
    }

    @Override
    public Resource retrieveResource(URL url) throws IOException {
        long deadlineAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deadlineMs);
        try {
            return attempt(url, deadlineAt);
        } catch (DeadlineExceeded | InterruptedIOException e) {
            throw e;
        } catch (IOException first) {
            if (deadlineAt - System.nanoTime() <= TimeUnit.MILLISECONDS.toNanos(deadlineMs) / 2) {
                throw first;
            }
            try {
                return attempt(url, deadlineAt);
            } catch (IOException second) {
                second.addSuppressed(first);
                throw second;
            }
        }
    }

    /** One fetch, given up at {@code deadlineAt} ({@link System#nanoTime()}). */
    private Resource attempt(URL url, long deadlineAt) throws IOException {
        // An interrupted caller gets no fetch started on its behalf: the fetch thread would connect and send its
        // request before any read noticed the interrupt.
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("interrupted before fetching " + url);
        }
        FutureTask<Resource> fetch = new FutureTask<>(() -> delegate.retrieveResource(url));
        Thread fetcher = Thread.ofVirtual().name("configd-oidc-fetch").start(fetch);
        try {
            return fetch.get(Math.max(0L, deadlineAt - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            fetcher.interrupt();
            throw new DeadlineExceeded(url + " did not answer in full within " + deadlineMs + " ms");
        } catch (InterruptedException e) {
            fetcher.interrupt();
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while fetching " + url);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) {
                throw io;
            }
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new IOException(cause);
        }
    }

    /** The whole fetch ran out its deadline; no time is left to try again. */
    private static final class DeadlineExceeded extends IOException {
        DeadlineExceeded(String message) {
            super(message);
        }
    }
}
