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
        FutureTask<Resource> fetch = new FutureTask<>(() -> delegate.retrieveResource(url));
        Thread fetcher = Thread.ofVirtual().name("configd-oidc-fetch").start(fetch);
        try {
            return fetch.get(deadlineMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            fetcher.interrupt();
            throw new IOException(url + " did not answer in full within " + deadlineMs + " ms");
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
}
