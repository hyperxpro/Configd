package io.configd.client.edge.session;

import io.configd.client.AuthFailedException;
import io.configd.client.ConfigdClientConfig;
import io.configd.client.ConfigdException;
import io.configd.client.CredentialExpiredException;
import io.configd.client.GapUnrecoverableException;
import io.configd.client.ProtocolViolationException;
import io.configd.client.QuarantinedException;
import io.configd.client.ServerAddress;
import io.configd.client.StaleTopologyException;
import io.configd.client.UnavailableException;
import io.configd.client.edge.AuthMode;
import io.configd.client.edge.InboundFrameHandler;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.ErrorCode;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Connection lifecycle: connect + auth + bounded reconnect. Each independent watch gets its own session
 * (single-shared-drain rule). Budget resets ONLY on confirmed-healthy positive frame, never on optimistic
 * connect+auth, so hostile server can't loop forever. There are two exceptions, each retried on a backoff that grows
 * per consecutive refusal and spends no budget: a {@code QUARANTINED} refusal, until the identity's cooldown ends (RFC
 * 07 E3-1), and a connection the handler failed because its serving node is behind what the client already holds
 * ({@link EdgeConnection#failLagging}), until a node has caught up (RFC 02 W3-4a).
 */
public final class EdgeSession implements AutoCloseable {

    private final ConfigdClientConfig config;
    private final ScheduledExecutorService scheduler;
    private final AuthMode mode;
    private final String name;

    private final AtomicBoolean closed = new AtomicBoolean(false);
    /** Completes when the close that won {@link #closed} has finished, so a later close() can wait for it. */
    private final CompletableFuture<Void> closeDone = new CompletableFuture<>();
    private volatile Thread closingThread;
    private final AtomicInteger readerSeq = new AtomicInteger();
    private final AtomicInteger reconnectAttempt = new AtomicInteger();
    private final AtomicInteger reconnects = new AtomicInteger();
    private final AtomicInteger endpointCursor = new AtomicInteger();
    // Rapid-failure counter: measures hostile server DoS (cheap frame then drop).
    // markHealthy resets reconnectAttempt but NOT rapidFailures (only stable connections do).
    // A connection lost before MIN_STABLE_MILLIS counts as rapid failure; after maxAttempts the client gives up.
    private static final long MIN_STABLE_MILLIS = 1000;
    private volatile long connectedAtNanos;
    private final AtomicInteger rapidFailures = new AtomicInteger();
    // Consecutive QUARANTINED refusals: they grow the backoff, but never spend the budgets above (see handleTerminal).
    private final AtomicInteger quarantineRefusals = new AtomicInteger();
    // Consecutive connections refused for a serving node behind what the client holds; reset by a stable connection
    // that was not refused. Like QUARANTINED refusals they grow the backoff and never spend the budgets above.
    private final AtomicInteger laggingRefusals = new AtomicInteger();
    private final CompletableFuture<Void> terminal = new CompletableFuture<>();

    private volatile InboundFrameHandler activeHandler;
    private volatile Consumer<EdgeConnection> onAuthenticated = c -> {
    };
    private volatile Consumer<ConfigdException> onGaveUp = e -> {
    };

    private volatile EdgeConnection connection;
    private volatile AuthLifecycle lifecycle;

    public EdgeSession(ConfigdClientConfig config, ScheduledExecutorService scheduler, AuthMode mode,
                       String name, InboundFrameHandler handler) {
        this.config = config;
        this.scheduler = scheduler;
        this.mode = mode;
        this.name = name;
        this.activeHandler = handler == null ? new InboundFrameHandler() {
        } : handler;
        // On permanent give-up, notify the driver (a Subscription/Watch) so its stream errors out.
        terminal.whenComplete((v, ex) -> {
            if (ex != null) {
                onGaveUp.accept(toConfigdException(ex));
            }
        });
    }

    public void setHandler(InboundFrameHandler handler) {
        this.activeHandler = handler;
    }

    public void setOnAuthenticated(Consumer<EdgeConnection> onAuthenticated) {
        this.onAuthenticated = onAuthenticated;
    }

    /** Sets the give-up callback — invoked with the final terminal error when the session stops reconnecting. */
    public void setOnGaveUp(Consumer<ConfigdException> onGaveUp) {
        this.onGaveUp = onGaveUp;
    }

    public CompletableFuture<Void> connect() {
        return CompletableFuture.runAsync(this::doConnect, scheduler);
    }

    public CompletableFuture<Void> authenticate() {
        return CompletableFuture.runAsync(this::doAuthenticate, scheduler);
    }

    public CompletableFuture<Void> connectAndAuthenticate() {
        return connect().thenCompose(v -> authenticate());
    }

    public CompletableFuture<Void> refreshAuthNow() {
        return CompletableFuture.runAsync(() -> {
            AuthLifecycle lc = lifecycle;
            if (lc == null) {
                throw new IllegalStateException("not authenticated");
            }
            try {
                lc.refreshNow();
            } catch (IOException io) {
                throw new UnavailableException("REFRESH_AUTH failed: " + io.getMessage(), io);
            }
        }, scheduler);
    }

    public EdgeConnectionState state() {
        EdgeConnection c = connection;
        return c == null ? EdgeConnectionState.CLOSED : c.state();
    }

    /** The currently-live connection, or {@code null} before the first connect (used to bind a late multiplex). */
    public EdgeConnection currentConnection() {
        return connection;
    }

    public CompletableFuture<Void> terminalFuture() {
        return terminal;
    }

    public int reconnectCount() {
        return reconnects.get();
    }

    public boolean isClosed() {
        return closed.get();
    }

    /**
     * Closes the connection and stops reconnecting. Returns once the reader has stopped and the handler has settled
     * its in-flight work, persistence included (each bounded), so no thread of this session touches the handler's
     * stores afterwards. A close that finds another close already running (a watch's own terminal closes its session
     * on another thread) waits for that one rather than returning while it is still in progress.
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            awaitOtherClose();
            return;
        }
        closingThread = Thread.currentThread();
        try {
            AuthLifecycle lc = lifecycle;
            if (lc != null) {
                lc.cancel();
            }
            EdgeConnection c = connection;
            if (c != null) {
                c.close();
            }
            terminal.complete(null); // no-op if a terminal already completed it exceptionally
            if (activeHandler instanceof SessionAwareHandler aware) {
                aware.onSessionClosed();
            }
        } finally {
            closingThread = null;
            closeDone.complete(null);
        }
    }

    private void awaitOtherClose() {
        if (closingThread == Thread.currentThread()) {
            return; // re-entered from the close running on this thread
        }
        // The running close is bounded by its own steps: the reader join, the handler's settle and its persistence
        // seal, each at most a handshake timeout, and the full_chain_verify settle takes three of them.
        long bound = 6L * config.limits().handshakeTimeoutMs();
        try {
            closeDone.get(bound, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException ignored) {
            // bounded: the caller proceeds
        }
    }

    private void doConnect() {
        if (closed.get()) {
            throw new IllegalStateException("session is closed");
        }
        // Start the stability clock before the reader can deliver any frame, so markHealthy always sees a real
        // connect time (an unset 0 would read as "long-stable" and wrongly reset the budget).
        connectedAtNanos = System.nanoTime();
        ServerAddress addr = nextEndpoint();
        AuthLifecycle lc = new AuthLifecycle(mode, config.credentialSource().orElse(null),
                config.tls().orElse(null), scheduler, this::proactiveReconnect);
        TerminalInterceptingHandler interceptor = new TerminalInterceptingHandler();
        EdgeConnection conn = new EdgeConnection(addr, config.tls().orElse(null), config.limits(),
                interceptor, name + "-reader-" + readerSeq.incrementAndGet());
        interceptor.source = conn;
        if (activeHandler instanceof SessionAwareHandler aware) {
            aware.onReaderStarting(conn);
        }
        conn.connect(); // throws AuthFailedException / UnavailableException
        this.connection = conn;
        this.lifecycle = lc;
        if (closed.get()) {
            // close() ran while this connect was in flight and saw the previous connection (or none), so this one
            // is ours to close. Publishing it before re-reading the flag means close() or this check sees it.
            lc.cancel();
            conn.close();
            throw new IllegalStateException("session is closed");
        }
    }

    private void doAuthenticate() {
        EdgeConnection conn = connection;
        AuthLifecycle lc = lifecycle;
        if (conn == null || lc == null) {
            throw new IllegalStateException("not connected");
        }
        try {
            lc.authenticate(conn);
        } catch (IOException io) {
            throw new UnavailableException("failed to present credential: " + io.getMessage(), io);
        }
        onAuthenticated.accept(conn); // a Subscription/WatchSession (re)sends its create here
    }

    private ServerAddress nextEndpoint() {
        var endpoints = config.endpoints();
        int idx = Math.floorMod(endpointCursor.getAndIncrement(), endpoints.size());
        return endpoints.get(idx);
    }

    /** Reader-thread callback: decide reconnect vs. terminal for a connection-fatal error. */
    private void handleTerminal(ConfigdException error) {
        handleTerminal(error, false);
    }

    /** As above; {@code lagging}: the connection was refused for a serving node behind what the client holds. */
    private void handleTerminal(ConfigdException error, boolean lagging) {
        if (closed.get() || terminal.isDone()) {
            return;
        }
        AuthLifecycle lc = lifecycle;
        if (lc != null) {
            lc.cancel();
        }
        boolean stable = System.nanoTime() - connectedAtNanos >= TimeUnit.MILLISECONDS.toNanos(MIN_STABLE_MILLIS);
        if (lagging) {
            // The node is honest and catching up, and the client must not take its older state (RFC 02 W3-4a, W8-4b,
            // RFC 06 F10-1f), so it retries until one has caught up, each time at the next endpoint. A refused
            // connection lives milliseconds, so the rapid-failure bound would give up after a few seconds of lag. The
            // delay is the policy's ordinary exponential backoff, jittered, up to its maximum: each attempt costs the
            // lagging node a snapshot transfer, so a fleet of clients must not retry it any faster than that. A
            // full_chain_verify watch that gets no base in time is ended by its staleness bound instead.
            // The refused connection's own lifetime proves nothing (a large base takes seconds to arrive), so only
            // a stable connection that was not refused resets the count. A refusal does show an endpoint alive and
            // honest, so it clears the rapid failures: a down endpoint beside a lagging one must not end the watch,
            // while an endpoint set that never answers still gives up.
            // The count stops at 62, where the delay has long been the policy's maximum, so it never overflows.
            rapidFailures.set(0);
            int refusal = laggingRefusals.updateAndGet(n -> Math.min(n + 1, 62));
            scheduleAttempt(config.retryPolicy().backoff(refusal).toMillis());
            return;
        }
        if (error instanceof QuarantinedException) {
            // A quarantine ends when the identity's cooldown does (60 s by default, an hour once UNHEALTHY), and the
            // refusal carries no machine-readable remaining time (RFC 06 F10-4). Spending the reconnect budget on it
            // would give up for good before a cooldown longer than the budget's total backoff ends (RFC 07 E3-1:
            // recoverable after cooldown), so it backs off on its own count, at most the policy's maximum delay.
            int refusal = quarantineRefusals.incrementAndGet();
            scheduleAttempt(config.retryPolicy().backoff(Math.min(refusal, config.retryPolicy().maxAttempts()))
                    .toMillis());
            return;
        }
        if (shouldReconnect(error)) {
            // A connection torn down before it reached stability counts toward a bound markHealthy cannot reset
            // (see rapidFailures): a healthy connection stays up >= MIN_STABLE_MILLIS and clears the counter,
            // whereas a hostile server emitting one cheap frame per connection then dropping accrues rapid
            // failures until the client gives up — closing the unbounded-reconnect hot-loop.
            if (stable) {
                rapidFailures.set(0);
                laggingRefusals.set(0);
            } else if (rapidFailures.incrementAndGet() > config.retryPolicy().maxAttempts()) {
                terminal.completeExceptionally(new UnavailableException(
                        "edge reconnect gave up: too many connections dropped before reaching stability ("
                                + config.retryPolicy().maxAttempts() + ")", error));
                return;
            }
            scheduleReconnect(error);
        } else {
            terminal.completeExceptionally(error);
        }
    }

    /** A recoverable terminal reconnects (bounded backoff); a terminal one fails closed (never hot-loop). */
    private static boolean shouldReconnect(ConfigdException error) {
        // AUTH_FAIL is recovered via bounded reconnect-with-backoff: on the edge it is not provably permanent.
        // GapUnrecoverable / StaleTopology re-bootstrap (the driver re-creates from scratch). A
        // bare ProtocolViolation without FRAME_CORRUPT, ForbiddenException, and ChainVerificationException are
        // terminal (fail-closed).
        if (error instanceof AuthFailedException
                || error instanceof CredentialExpiredException
                || error instanceof UnavailableException
                || error instanceof QuarantinedException
                || error instanceof GapUnrecoverableException
                || error instanceof StaleTopologyException) {
            return true;
        }
        return error instanceof ProtocolViolationException pve
                && pve.edgeCode().orElse(null) == ErrorCode.FRAME_CORRUPT;
    }

    private void scheduleReconnect(ConfigdException cause) {
        int attempt = reconnectAttempt.incrementAndGet();
        if (attempt > config.retryPolicy().maxAttempts()) {
            terminal.completeExceptionally(new UnavailableException(
                    "edge reconnect attempts exhausted (" + config.retryPolicy().maxAttempts() + ")", cause));
            return;
        }
        scheduleAttempt(config.retryPolicy().backoff(attempt).toMillis());
    }

    private void scheduleAttempt(long delayMs) {
        if (activeHandler instanceof SessionAwareHandler aware) {
            aware.onBackoffStarted(); // before scheduling, so it can never trail the expiry it announces
        }
        try {
            scheduler.schedule(this::attemptReconnect, delayMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException shuttingDown) {
            // The session is closing; stop trying.
        }
    }

    private void attemptReconnect() {
        if (closed.get()) {
            return;
        }
        if (activeHandler instanceof SessionAwareHandler aware) {
            aware.onBackoffExpired();
        }
        EdgeConnection fresh = null;
        try {
            doConnect();
            fresh = connection;
            doAuthenticate();
            // Do NOT reset the attempt budget on optimistic connect+auth success (the wire carries no AUTH-OK):
            // the budget resets only when a POSITIVE server frame (markHealthy) confirms the connection is up.
        } catch (ConfigdException reconnectFailure) {
            if (fresh != null) {
                fresh.close(); // connected but never authenticated: nothing will use or close it otherwise
            }
            handleTerminal(reconnectFailure);
        } catch (IllegalStateException closedMeanwhile) {
            // close() won the race; doConnect already released what it opened
        }
    }

    /** A positive server frame proves the connection is genuinely up: reset the reconnect budget (count it). */
    private void markHealthy() {
        quarantineRefusals.set(0);
        if (reconnectAttempt.getAndSet(0) > 0) {
            reconnects.incrementAndGet();
        }
    }

    /** The mTLS cert lead-time (or any proactive) reconnect: gracefully replace the connection. */
    private void proactiveReconnect() {
        if (closed.get()) {
            return;
        }
        EdgeConnection c = connection;
        if (c != null) {
            c.close();
        }
        reconnectAttempt.set(0);
        attemptReconnect();
    }

    private static ConfigdException toConfigdException(Throwable ex) {
        Throwable cause = ex instanceof java.util.concurrent.CompletionException && ex.getCause() != null
                ? ex.getCause() : ex;
        return cause instanceof ConfigdException ce
                ? ce : new UnavailableException("edge session failed: " + cause.getMessage(), cause);
    }

    /**
     * Wraps the active inbound handler for one connection, intercepting the terminal callback for the reconnect
     * decision and tagging each callback with its connection for a {@link SessionAwareHandler}.
     */
    private final class TerminalInterceptingHandler implements InboundFrameHandler {
        volatile EdgeConnection source;

        @Override
        public void onHeartbeat(EdgeFrame.Heartbeat heartbeat) {
            markHealthy();
            activeHandler.onHeartbeat(heartbeat);
        }

        @Override
        public void onFrame(EdgeFrame frame) {
            markHealthy();
            InboundFrameHandler h = activeHandler;
            if (h instanceof SessionAwareHandler aware) {
                aware.onFrame(source, frame);
            } else {
                h.onFrame(frame);
            }
        }

        @Override
        public void onCatchUp() {
            activeHandler.onCatchUp();
        }

        @Override
        public void onPerWatch(ConfigdException watchError) {
            InboundFrameHandler h = activeHandler;
            if (h instanceof SessionAwareHandler aware) {
                aware.onPerWatch(source, watchError);
            } else {
                h.onPerWatch(watchError);
            }
        }

        @Override
        public void onPerWatch(long watchId, ConfigdException watchError) {
            InboundFrameHandler h = activeHandler;
            if (h instanceof SessionAwareHandler aware) {
                aware.onPerWatch(source, watchError);
            } else {
                h.onPerWatch(watchId, watchError); // forward the watch_id so a multiplex can demux
            }
        }

        @Override
        public void onCancelAck() {
            InboundFrameHandler h = activeHandler;
            if (h instanceof SessionAwareHandler aware) {
                aware.onCancelAck(source);
            } else {
                h.onCancelAck();
            }
        }

        @Override
        public void onCancelAck(long watchId) {
            InboundFrameHandler h = activeHandler;
            if (h instanceof SessionAwareHandler aware) {
                aware.onCancelAck(source);
            } else {
                h.onCancelAck(watchId);
            }
        }

        @Override
        public void onTerminal(ConfigdException terminalError) {
            InboundFrameHandler h = activeHandler;
            if (h instanceof SessionAwareHandler aware) {
                aware.onTerminal(source, terminalError);
            } else {
                h.onTerminal(terminalError);
            }
            EdgeConnection c = source;
            handleTerminal(terminalError, c != null && c.endedLagging());
        }

        @Override
        public boolean wantsMoreFrames() {
            return activeHandler.wantsMoreFrames();
        }
    }
}
