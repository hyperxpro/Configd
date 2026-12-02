package io.configd.client.edge.session;

import io.configd.client.AuthFailedException;
import io.configd.client.Carrier;
import io.configd.client.ConfigdException;
import io.configd.client.ErrorClassifier;
import io.configd.client.HostileServerLimits;
import io.configd.client.ProtocolViolationException;
import io.configd.client.Reaction;
import io.configd.client.ServerAddress;
import io.configd.client.UnavailableException;
import io.configd.client.edge.InboundFrameHandler;
import io.configd.client.tls.ClientTls;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.transport.BoundedClose;
import io.configd.transport.BoundedConnect;

import javax.net.ssl.SSLException;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Physical edge connection: single reader thread (demux: read → bounds → decode → dispatch); serialized
 * writes under one lock (one reader, one writer, no frame interleaving). Hostile-server-hardened: bounds
 * before allocation, CRC before decode, deadlines on all blocking steps, clean exception on any failure. A write
 * that stays blocked past the read-idle deadline (a peer that stopped reading) fails the connection, so neither the
 * writer nor anything queued behind it waits forever.
 */
public final class EdgeConnection implements WatchLink {

    private final ServerAddress address;
    private final ClientTls tls;
    private final HostileServerLimits limits;
    private final InboundFrameHandler handler;
    private final String readerThreadName;

    private final Object writeLock = new Object();
    private final AtomicBoolean terminalDelivered = new AtomicBoolean(false);
    private volatile boolean endedLagging;
    private final CompletableFuture<Void> closed = new CompletableFuture<>();

    private volatile EdgeConnectionState state = EdgeConnectionState.CLOSED;
    private volatile Socket socket;
    private volatile OutputStream out;
    private volatile DataInputStream in;
    private volatile Thread reader;
    private volatile boolean closing;
    /** {@link System#nanoTime} when the write in progress started; 0 while none is. */
    private volatile long writeStartedNanos;

    private volatile Byte pinnedVersion;
    private volatile boolean idleDeadlineArmed;

    private final java.util.concurrent.locks.ReentrantLock readGate =
            new java.util.concurrent.locks.ReentrantLock();
    private final java.util.concurrent.locks.Condition readable = readGate.newCondition();

    public EdgeConnection(ServerAddress address, ClientTls tls, HostileServerLimits limits,
                          InboundFrameHandler handler, String readerThreadName) {
        this.address = address;
        this.tls = tls;
        this.limits = limits;
        this.handler = handler;
        this.readerThreadName = readerThreadName;
    }

    /** Blocking: TCP + TLS connect then starts reader thread. Reaches AUTHENTICATING state. */
    public void connect() {
        closing = false;
        state = EdgeConnectionState.CONNECTING;
        Socket s;
        try {
            if (tls != null) {
                state = EdgeConnectionState.TLS_HANDSHAKE;
                s = tls.connect(address.host(), address.port(),
                        limits.connectTimeoutMs(), limits.handshakeTimeoutMs());
            } else {
                s = new Socket();
                BoundedConnect.connect(s, address.host(), address.port(), limits.connectTimeoutMs());
            }
        } catch (SSLException tlsFailure) {
            // A handshake failure is an authentication failure (our cert rejected, or the server endpoint
            // unverifiable) — re-authenticate / fix the material; not a codec bug.
            throw new AuthFailedException("edge TLS handshake failed: " + tlsFailure.getMessage(), tlsFailure);
        } catch (IOException connectFailure) {
            // A pre-handshake connect refusal / timeout is a capacity condition (the silent session-cap
            // close), retryable — never a protocol error.
            throw new UnavailableException(
                    "edge connect to " + address + " failed: " + connectFailure.getMessage(), connectFailure);
        }
        this.socket = s;
        try {
            s.setSoTimeout(limits.readIdleDeadlineMs());
            this.out = s.getOutputStream();
            // The input stream is taken only AFTER the handshake completed, so no pre-handshake bytes are ever
            // read or interpreted as a frame (libpq CVE-2021-23214/23222 lesson).
            this.in = new DataInputStream(s.getInputStream());
        } catch (IOException io) {
            closeSocketQuietly();
            state = EdgeConnectionState.CLOSED;
            throw new UnavailableException("edge stream setup failed: " + io.getMessage(), io);
        }
        state = EdgeConnectionState.AUTHENTICATING;
        startReader();
    }

    /** Writes one frame under the single write lock. Used by the auth lifecycle (AUTH/REFRESH_AUTH, 0x04). */
    public void send(EdgeFrame frame, byte version) throws IOException {
        byte[] wire = EdgeFrameCodec.encode(frame, version);
        synchronized (writeLock) {
            OutputStream o = out;
            if (o == null || closing) {
                throw new IOException("connection is not writable (state=" + state + ")");
            }
            writeStartedNanos = System.nanoTime() | 1L;
            try {
                o.write(wire);
                o.flush();
            } finally {
                writeStartedNanos = 0L;
            }
        }
    }

    /** Marks the connection authenticated (mTLS handshake done, or the AUTH frame written). */
    public void markAuthenticated() {
        if (state == EdgeConnectionState.AUTHENTICATING) {
            state = EdgeConnectionState.AUTHENTICATED;
        }
    }

    /** Pins the inbound business version, once the client sends its first business frame. */
    public void pinVersion(byte version) {
        this.pinnedVersion = version;
    }

    /** Arms the HEARTBEAT-silence read-idle deadline as fatal, once streaming begins. */
    public void armIdleDeadline() {
        this.idleDeadlineArmed = true;
    }

    public EdgeConnectionState state() {
        return state;
    }

    /**
     * Completes when the connection closes: normally on a caller {@link #close()}, or exceptionally with the
     * classified terminal {@link ConfigdException} on a server close / decode failure / transport drop.
     */
    public CompletableFuture<Void> closedFuture() {
        return closed;
    }

    /** True while the reader thread is alive — for leak assertions after {@link #close()}. */
    public boolean readerAlive() {
        Thread r = reader;
        return r != null && r.isAlive();
    }

    /** Tears the connection down with a classified terminal error (the handler's fail-closed / re-bootstrap path). */
    public void fail(ConfigdException error) {
        deliverTerminal(error, false);
    }

    /**
     * As {@link #fail}, when the serving node is behind a position the client already holds (replication lag): its
     * state is refused, and the session retries until a node has caught up, never giving up on it.
     */
    @Override
    public void failLagging(ConfigdException error) {
        deliverTerminal(error, true);
    }

    /** True iff this connection's terminal came from {@link #failLagging}. */
    public boolean endedLagging() {
        return endedLagging;
    }

    /** Wakes a reader parked for backpressure (the handler regained demand, or the connection is closing). */
    public void wakeReader() {
        readGate.lock();
        try {
            readable.signalAll();
        } finally {
            readGate.unlock();
        }
    }

    /** Closes the socket and stops the reader thread (bounded join). Idempotent. */
    public void close() {
        closing = true;
        state = EdgeConnectionState.CLOSING;
        closeSocketQuietly(); // unblocks the reader's blocking read promptly
        wakeReader();         // unblock a reader parked for backpressure
        Thread r = reader;
        if (r != null && r != Thread.currentThread()) {
            try {
                r.join(limits.handshakeTimeoutMs());
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        state = EdgeConnectionState.CLOSED;
        closed.complete(null); // no-op if a terminal already completed it exceptionally
    }

    private void startReader() {
        Thread t = new Thread(this::runReader, readerThreadName);
        t.setDaemon(true);
        this.reader = t;
        t.start();
        Thread.ofVirtual().name(readerThreadName + "-write-deadline").start(this::runWriteDeadline);
    }

    /**
     * Fails the connection once one write has been blocked longer than the read-idle deadline. The socket is
     * reset (SO_LINGER 0) rather than closed gracefully: a TLS close would first queue its close_notify behind the
     * very write that is stuck.
     */
    private void runWriteDeadline() {
        long deadlineNanos = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(limits.readIdleDeadlineMs());
        long periodMs = Math.max(10L, limits.readIdleDeadlineMs() / 4L);
        while (!closing && !terminalDelivered.get()) {
            try {
                Thread.sleep(periodMs);
            } catch (InterruptedException ie) {
                return;
            }
            long started = writeStartedNanos;
            if (started != 0L && System.nanoTime() - started > deadlineNanos && !closing) {
                Socket s = socket;
                if (s != null) {
                    try {
                        s.setSoLinger(true, 0);
                    } catch (IOException ignored) {
                        // closed meanwhile
                    }
                }
                deliverTerminal(new UnavailableException("an edge write was blocked for more than "
                        + limits.readIdleDeadlineMs() + " ms: the server is not reading"));
                return;
            }
        }
    }

    private void runReader() {
        while (!closing) {
            // Reactive backpressure: if the handler has no demand for more frames, park until it regains some
            // (or the connection closes). This stops draining the socket, so the server sees the outbound
            // queue back up and demotes a genuinely slow consumer, without us buffering unbounded.
            if (!handler.wantsMoreFrames()) {
                readGate.lock();
                try {
                    if (!closing && !handler.wantsMoreFrames()) {
                        readable.await(200, java.util.concurrent.TimeUnit.MILLISECONDS);
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                } finally {
                    readGate.unlock();
                }
                continue;
            }
            EdgeFrame frame;
            try {
                frame = EdgeFrameReader.readFrame(in, pinnedVersion, limits.maxFrameBytes());
            } catch (EdgeFrameCodec.CodecException ce) {
                deliverTerminal(new ProtocolViolationException(
                        "malformed server frame: " + ce.getMessage(), ce.code(), null));
                return;
            } catch (SocketTimeoutException idle) {
                if (idleDeadlineArmed) {
                    deliverTerminal(new UnavailableException(
                            "read-idle deadline elapsed with no server HEARTBEAT"));
                    return;
                }
                continue; // a fan-out subscriber is idle by design until it streams; keep waiting
            } catch (IOException io) {
                if (!closing) {
                    deliverTerminal(new UnavailableException("edge transport error: " + io.getMessage(), io));
                }
                return;
            }
            if (frame == null) {
                if (!closing) {
                    deliverTerminal(new UnavailableException("edge connection closed by server"));
                }
                return;
            }
            if (!dispatch(frame)) {
                return;
            }
        }
    }

    /** Dispatches one decoded frame; returns {@code false} iff the connection is now fatally closed. */
    private boolean dispatch(EdgeFrame frame) {
        switch (frame) {
            case EdgeFrame.ErrorClose ec -> {
                return react(ErrorClassifier.classify(ec.code(), Carrier.ERROR_CLOSE, ec.message()));
            }
            case EdgeFrame.WatchCanceled wc -> {
                // Carry the watch_id so a multiplexed handler can terminate only this watch.
                long epoch = wc.hasOldest() ? wc.oldest().topologyEpoch() : 0L;
                return reactWatch(wc.watchId(),
                        ErrorClassifier.classify(wc.code(), Carrier.WATCH_CANCELED, wc.message(), epoch));
            }
            case EdgeFrame.Heartbeat hb -> handler.onHeartbeat(hb);
            case EdgeFrame.Auth ignored -> {
                deliverTerminal(new ProtocolViolationException(
                        "server sent a client-only AUTH frame"));
                return false;
            }
            case EdgeFrame.RefreshAuth ignored -> {
                deliverTerminal(new ProtocolViolationException(
                        "server sent a client-only REFRESH_AUTH frame"));
                return false;
            }
            // Business / watch frames (SUBSCRIBE_OK, NOTIFY, SNAPSHOT_*, WATCH_*) are handled by the
            // registered handler; the reader is a real demultiplexer, not a stub — it routes them to the
            // extension seam.
            default -> handler.onFrame(frame);
        }
        return true;
    }

    /** Applies a classified reaction; returns {@code false} iff it was connection-fatal. */
    private boolean react(Reaction reaction) {
        switch (reaction) {
            case Reaction.Fatal f -> {
                deliverTerminal(f.exception());
                return false;
            }
            case Reaction.PerWatch p -> handler.onPerWatch(p.exception());
            case Reaction.CatchUp c -> handler.onCatchUp();
            case Reaction.CancelAck c -> handler.onCancelAck();
        }
        return true;
    }

    /** As {@link #react} but for a {@code WATCH_CANCELED}: routes the per-watch reaction with its {@code watch_id}. */
    private boolean reactWatch(long watchId, Reaction reaction) {
        switch (reaction) {
            case Reaction.Fatal f -> {
                deliverTerminal(f.exception());
                return false;
            }
            case Reaction.PerWatch p -> handler.onPerWatch(watchId, p.exception());
            case Reaction.CatchUp c -> handler.onCatchUp();
            case Reaction.CancelAck c -> handler.onCancelAck(watchId);
        }
        return true;
    }

    /** Delivers a terminal error exactly once: notifies the handler, fails {@link #closed}, closes the socket. */
    private void deliverTerminal(ConfigdException error) {
        deliverTerminal(error, false);
    }

    private void deliverTerminal(ConfigdException error, boolean lagging) {
        if (!terminalDelivered.compareAndSet(false, true)) {
            return;
        }
        endedLagging = lagging; // the session reads it in the handler's onTerminal below
        state = EdgeConnectionState.CLOSING;
        try {
            handler.onTerminal(error);
        } finally {
            closed.completeExceptionally(error);
            closeSocketQuietly();
            state = EdgeConnectionState.CLOSED;
        }
    }

    /**
     * Bounded: over TLS a graceful close waits for a send blocked on a server that reads nothing, and the write
     * deadline that would reset the socket stands down once a close or a terminal has begun.
     */
    private void closeSocketQuietly() {
        BoundedClose.closeWithin(socket, limits.handshakeTimeoutMs());
    }
}
