package io.configd.transport;

import io.configd.common.Clock;
import io.configd.common.NodeId;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * TCP-based Raft transport with optional TLS encryption.
 * <p>
 * Uses persistent TCP connections between nodes, with one virtual thread
 * per connection for reading inbound messages. Outbound connections are
 * established <em>asynchronously</em> on a dedicated connector thread and
 * cached for reuse.
 *
 * <h2>Non-blocking send contract</h2>
 * Per the {@link RaftTransport} contract, {@link #send} is <strong>non-blocking</strong>.
 * Connect/handshake run only on {@link #connectExecutor} (a single dedicated thread),
 * never on the caller. The peer's name lookup and the TCP connect are bounded together
 * ({@link BoundedConnect}, {@value #CONNECT_TIMEOUT_MS} ms); the TLS handshake is bounded in all by
 * {@link TlsHandshake#completeWithin} ({@value #HANDSHAKE_TIMEOUT_MS} ms; its read timeout is then
 * cleared so steady-state reads block normally). {@link #send} only enqueues:
 * each peer has a bounded outbound queue drained by a dedicated <em>writer</em> task;
 * the caller does a non-blocking {@code offer}. Frames are <b>dropped</b> only when
 * the per-peer queue is full or the connection is closing, incrementing
 * {@link #framesDropped()}. Raft tolerates message loss: the leader re-sends
 * AppendEntries on the next heartbeat, so a bounded queue with drop-on-overflow is
 * correct and far cheaper than unbounded buffering.
 *
 * <h2>Threading</h2>
 * The caller (tick) thread only ever touches transport-internal state:
 * {@link #outbound} (a {@link ConcurrentHashMap}), the per-peer bounded queue
 * (a {@link BlockingQueue}, thread-safe), the per-peer {@code connectInFlight}
 * flag (an {@link AtomicBoolean}), and {@link #connectionManager} (under its own
 * monitor). It never touches a {@link Socket}, a stream, or any RaftNode state.
 * Established sockets are handed to the writer/reader tasks; the only state shared
 * between the tick thread and those tasks is the queue (thread-safe by construction)
 * and the volatile {@code socket}/{@code out} fields, documented on {@link PeerConnection}.
 *
 * <h2>Wire format</h2>
 * <pre>
 *   [4 bytes: sender NodeId]
 *   [N bytes: FrameCodec-encoded frame (starts with 4-byte length)]
 * </pre>
 * <p>
 * If TLS is configured (via {@link TlsManager}), all connections use
 * TLSv1.3 via {@link SSLSocket}/{@link SSLServerSocket}. If the
 * TlsManager is null, plaintext sockets are used (testing only).
 */
public final class TcpRaftTransport implements RaftTransportEndpoint {

    private static final Logger LOG = Logger.getLogger(TcpRaftTransport.class.getName());

    static final int CONNECT_TIMEOUT_MS = RaftWireProtocol.CONNECT_TIMEOUT_MS;
    static final int HANDSHAKE_TIMEOUT_MS = RaftWireProtocol.HANDSHAKE_TIMEOUT_MS;
    static final int OUTBOUND_QUEUE_CAPACITY = RaftWireProtocol.OUTBOUND_QUEUE_CAPACITY;

    private final NodeId self;
    private final InetSocketAddress bindAddress;
    private final Map<NodeId, InetSocketAddress> peerAddresses;
    private final TlsManager tlsManager; // nullable for plaintext
    private final Consumer<InboundMessage> inboundHandler;
    private final ConnectionManager connectionManager;

    private final PeerIdentityPolicy peerIdentityPolicy;
    private final RaftTransportMetrics transportMetrics;
    private final AtomicBoolean unconfiguredWarningEmitted = new AtomicBoolean(false);

    /**
     * Min interval between throttled inbound decode/handler failure log lines (ns). A decode failure
     * drops the connection (one line per connection), but a handler throw keeps the read loop running
     * (one line per frame), so an authenticated-but-hostile peer could otherwise flood the log. The
     * connection is dropped or the frame skipped regardless; only the log line
     * is rate-limited. Mirrors {@code RaftTransportAdapter.LOG_THROTTLE_INTERVAL_NANOS}.
     */
    private static final long LOG_THROTTLE_INTERVAL_NANOS = 1_000_000_000L; // 1/sec
    /** Throttle state for the inbound decode/handler-failure warn (a path a hostile peer could flood). */
    private final AtomicLong inboundFailureLogLastNanos = new AtomicLong(0L);
    private final AtomicLong inboundFailureLogSuppressed = new AtomicLong(0L);

    private final ConcurrentHashMap<NodeId, PeerConnection> outbound = new ConcurrentHashMap<>();
    /** Inbound sockets accepted by {@link #acceptLoop}; closed on {@link #close}. */
    private final java.util.Set<Socket> acceptedSockets =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final AtomicBoolean running = new AtomicBoolean(false);

    /** Reader tasks + writer tasks (virtual threads). */
    private final ExecutorService executor;
    /**
     * The single thread that performs blocking connect/handshake. Isolating it
     * here guarantees a black-holed peer can only ever park THIS thread, never
     * the caller (tick) thread. Scheduled so reconnects can honour
     * {@link ConnectionManager} backoff via a delay instead of busy-waiting.
     * Daemon so it never blocks JVM shutdown.
     */
    private final ScheduledExecutorService connectExecutor;

    private final AtomicLong framesDropped = new AtomicLong();
    private final AtomicLong inboundConnectionsRefused = new AtomicLong();
    private final AtomicLong outboundBackoffResets = new AtomicLong();

    /**
     * Idle/slow-read deadline (ms) on accepted inbound sockets. A stalled/slow-drip peer then fails
     * its {@code readInt()}/{@code readFully()} with {@link java.net.SocketTimeoutException} instead
     * of parking a reader vthread and holding the FD forever. Default 15 s is well above the
     * steady-state heartbeat interval, so a healthy peer never trips it; tunable via
     * {@code -Dconfigd.raft.inboundReadTimeoutMs} (the slowloris test sets a short value).
     */
    private final int inboundReadTimeoutMs = RaftWireProtocol.inboundReadTimeoutMs();

    /**
     * Max concurrent accepted inbound connections before the accept loop refuses (closes and counts)
     * a new socket - bounds FD/vthread blast radius. Tunable via
     * {@code -Dconfigd.raft.maxInboundConnections} (default 1024).
     */
    private final int maxInboundConnections = RaftWireProtocol.maxInboundConnections();

    private volatile ServerSocket serverSocket;
    private volatile RaftTransport.MessageHandler messageHandler;

    public TcpRaftTransport(
            NodeId self,
            InetSocketAddress bindAddress,
            Map<NodeId, InetSocketAddress> peerAddresses,
            TlsManager tlsManager,
            Consumer<InboundMessage> inboundHandler
    ) {
        // Peer-identity binding unenforced, no metrics sink: the enforcement path stays dormant
        // until an allow-list policy is supplied via the fuller constructor.
        this(self, bindAddress, peerAddresses, tlsManager, inboundHandler,
                PeerIdentityPolicy.unenforced(), RaftTransportMetrics.NOOP);
    }

    /**
     * Creates a TCP Raft transport with an explicit peer-identity binding policy and metrics sink.
     * When {@code peerIdentityPolicy} is {@linkplain PeerIdentityPolicy#enforced()
     * enforced}, an accepted peer's TLS cert identity is verified against the allow-list and each
     * frame's {@code senderId} must match the connection's resolved {@link NodeId}; otherwise the
     * transport keeps its CA-chain-only behavior (with a one-time warning when TLS is on).
     *
     * @param peerIdentityPolicy cert-identity&harr;NodeId binding policy (never null)
     * @param transportMetrics   security-event sink (never null; pass {@link RaftTransportMetrics#NOOP})
     */
    public TcpRaftTransport(
            NodeId self,
            InetSocketAddress bindAddress,
            Map<NodeId, InetSocketAddress> peerAddresses,
            TlsManager tlsManager,
            Consumer<InboundMessage> inboundHandler,
            PeerIdentityPolicy peerIdentityPolicy,
            RaftTransportMetrics transportMetrics
    ) {
        this.self = Objects.requireNonNull(self, "self must not be null");
        this.bindAddress = Objects.requireNonNull(bindAddress, "bindAddress must not be null");
        this.peerAddresses = Map.copyOf(Objects.requireNonNull(peerAddresses, "peerAddresses must not be null"));
        this.tlsManager = tlsManager;
        this.inboundHandler = inboundHandler;
        this.peerIdentityPolicy = Objects.requireNonNull(peerIdentityPolicy, "peerIdentityPolicy must not be null");
        this.transportMetrics = Objects.requireNonNull(transportMetrics, "transportMetrics must not be null");
        this.connectionManager = new ConnectionManager(Clock.system());
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        this.connectExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "configd-transport-connector");
            t.setDaemon(true);
            return t;
        });

        for (NodeId peer : peerAddresses.keySet()) {
            connectionManager.addPeer(peer);
        }
    }

    @Override
    public void start() throws IOException {
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("Transport already started");
        }
        // Fail closed BEFORE binding: an enforced allow-list without mTLS cannot bind identity to a
        // certificate, so it would fail OPEN (every frame unauthenticated). Refuse to start rather than
        // silently downgrade. After this, enforced() implies mTLS on both transports (parity).
        requirePeerIdentityTransportSecurity();

        serverSocket = createServerSocket();
        serverSocket.bind(bindAddress);

        warnIfPeerIdentityUnconfigured();
        executor.submit(this::acceptLoop);
    }

    /**
     * Refuses to start when a peer-identity allow-list is {@linkplain PeerIdentityPolicy#enforced()
     * enforced} but the transport is plaintext (no {@link TlsManager}) - an enforced allow-list without
     * mTLS is a misconfiguration, never a silent downgrade. Resets {@code running} so the failed start
     * does not leave the transport half-open.
     */
    private void requirePeerIdentityTransportSecurity() {
        if (peerIdentityPolicy.enforced() && tlsManager == null) {
            running.set(false);
            throw new IllegalStateException(
                    "Raft peer-identity allow-list is configured but the transport is PLAINTEXT (no "
                            + "TlsManager); enforced identity binding requires mTLS. Refusing to start.");
        }
    }

    /**
     * Emits a loud one-time warning when the transport runs mTLS but no peer-identity allow-list is
     * configured (enforce-when-configured, warn-when-not). In this posture a cert-valid peer
     * can still forge another node's {@code senderId}; only the CA-chain is checked. No warning for
     * plaintext (test/single-node) or when a policy is enforced.
     */
    private void warnIfPeerIdentityUnconfigured() {
        if (tlsManager != null && !peerIdentityPolicy.enforced()
                && unconfiguredWarningEmitted.compareAndSet(false, true)) {
            System.err.println("WARNING: Raft peer-identity verification is UNCONFIGURED ("
                    + PeerIdentityPolicy.ALLOWED_NODES_PROP + " unset); a cert-valid peer can forge "
                    + "another node's senderId. Configure an allow-list to enforce identity binding.");
        }
    }

    /**
     * Emits an inbound decode/handler failure as a WARN at most once per
     * {@link #LOG_THROTTLE_INTERVAL_NANOS}, counting suppressed lines and reporting (and resetting)
     * the tally on the line that DOES emit. Shared by the decode-failure and handler-error paths - a
     * hostile-but-authenticated peer could otherwise flood the log one line per frame. Every drop-path
     * uses the same rate-limited {@link Logger}, uniform with the adapter's in-body/decode-drop throttling.
     */
    private void logInboundFailureThrottled(java.util.function.LongFunction<String> message) {
        long now = System.nanoTime();
        long last = inboundFailureLogLastNanos.get();
        if (now - last >= LOG_THROTTLE_INTERVAL_NANOS
                && inboundFailureLogLastNanos.compareAndSet(last, now)) {
            long n = inboundFailureLogSuppressed.getAndSet(0L);
            LOG.warning(() -> message.apply(n));
        } else {
            inboundFailureLogSuppressed.incrementAndGet();
        }
    }

    private static String suppressedSuffix(long n) {
        return n > 0 ? " (" + n + " similar suppressed since last log)" : "";
    }

    /**
     * Returns the {@link TlsManager} wiring, or {@code null} for plaintext
     * (test-only) mode.
     * <p>
     * Exposed so operational code and regression tests can assert that the
     * Raft transport actually holds a TLS manager when {@code --tls-*}
     * command-line flags are supplied.
     *
     * @return the TlsManager, or null if plaintext
     */
    @Override
    public TlsManager tlsManager() {
        return tlsManager;
    }

    /**
     * Returns the number of outbound frames dropped because no connection was
     * established (or the per-peer queue was full) at send time. Monotonic.
     *
     * @return total dropped frames since construction
     */
    @Override
    public long framesDropped() {
        return framesDropped.get();
    }

    /**
     * Returns the actual port the server socket is bound to.
     * Useful when binding to port 0 for tests.
     *
     * @return the local port number
     */
    @Override
    public int localPort() {
        ServerSocket ss = serverSocket;
        if (ss == null) {
            throw new IllegalStateException("Transport not started");
        }
        return ss.getLocalPort();
    }

    @Override
    public void send(NodeId target, Object message) {
        Objects.requireNonNull(target, "target must not be null");
        Objects.requireNonNull(message, "message must not be null");

        if (!running.get()) {
            return;
        }

        if (!(message instanceof FrameCodec.Frame frame)) {
            throw new IllegalArgumentException(
                    "TcpRaftTransport expects FrameCodec.Frame messages, got: " + message.getClass().getName());
        }

        // This method runs on the caller (tick) thread and MUST NOT block.
        // We encode here (cheap, CPU-bound) then hand off to the per-peer queue;
        // all socket I/O (connect, handshake, write) happens on other threads.
        byte[] wire = encodeWire(frame);
        PeerConnection conn = outbound.computeIfAbsent(target, this::createPeerConnection);
        conn.enqueueOrDrop(wire);
    }

    @Override
    public void registerHandler(MessageHandler handler) {
        this.messageHandler = handler;
    }

    @Override
    public void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }

        // Close server socket to unblock accept()
        closeQuietly(serverSocket);

        // Close accepted inbound sockets to unblock their readers (a blocking
        // readInt ignores thread interrupts) and signal EOF to the remote peer,
        // and all outbound connections (wakes blocked writers/readers). Every
        // connection closes at once, gracefully where it can, and those not closed
        // within the bound are reset: over TLS a graceful close waits for a writer
        // blocked on a peer that reads nothing, and only the reset fails that write.
        Map<Socket, Thread> closing = new java.util.HashMap<>();
        for (Socket s : acceptedSockets) {
            closing.put(s, BoundedClose.startClose(s));
        }
        acceptedSockets.clear();
        for (PeerConnection conn : outbound.values()) {
            Socket s = conn.close();
            if (s != null) {
                closing.put(s, BoundedClose.startClose(s));
            }
        }
        outbound.clear();
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(HANDSHAKE_TIMEOUT_MS);
        closing.forEach((s, closer) -> BoundedClose.awaitClosedOrReset(s, closer, deadlineNanos));

        connectExecutor.shutdownNow();
        executor.shutdownNow();
    }

    @Override
    public long inboundConnectionsRefused() {
        return inboundConnectionsRefused.get();
    }

    @Override
    public long outboundBackoffResets() {
        return outboundBackoffResets.get();
    }

    @Override
    public long outboundBackoffRemainingMs(NodeId peer) {
        synchronized (connectionManager) {
            return connectionManager.backoffRemainingMs(peer);
        }
    }

    @Override
    public boolean peerIdentityEnforced() {
        return peerIdentityPolicy.enforced();
    }

    /**
     * A peer that has connected in and cleared identity binding is demonstrably up again: dial it now
     * instead of waiting out the outbound backoff accrued while it was down. A survivor's backoff to a
     * restarted node would otherwise delay the re-dial by up to the 30 s backoff cap. Reached only from
     * a frame that passed every admission check dispatch applies (cert-pinned senderId when enforced),
     * so a connection that failed the handshake or never bound an identity cannot trigger it, and
     * {@link ConnectionManager#resetBackoff} rate-limits it per peer. The dial goes to the peer's
     * configured address, never to the inbound connection's source.
     */
    private void expediteReconnect(NodeId peer) {
        if (!running.get() || peer.equals(self)) {
            return;
        }
        PeerConnection conn = outbound.get(peer); // absent: never dialled, so there is no backoff to clear
        if (conn == null || conn.out != null) {
            return;
        }
        boolean reset;
        synchronized (connectionManager) {
            reset = connectionManager.resetBackoff(peer);
        }
        if (reset) {
            outboundBackoffResets.incrementAndGet();
            conn.connectNow();
        }
    }

    /** Best-effort close of a refused / failed inbound socket (it is being discarded). */
    private static void closeQuietly(Socket s) {
        // s is null for a PeerConnection whose handshake never completed (e.g. a
        // rejected-cert connect, or a concurrent connect that lost the race): close()
        // and the disconnect path call this with a null socket field. Mirror the
        // AutoCloseable overload's null-tolerance - "quietly" must include null.
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void acceptLoop() {
        while (running.get()) {
            try {
                Socket clientSocket = serverSocket.accept();
                // Cap concurrent inbound connections BEFORE submitting a reader vthread, so a flood
                // of half-open sockets cannot exhaust FDs/vthreads. The accept loop is single-threaded,
                // so size()+add are race-free here (removes, on reader vthreads, only shrink the set -
                // a stale-high size conservatively refuses, never over-admits).
                if (acceptedSockets.size() >= maxInboundConnections) {
                    inboundConnectionsRefused.incrementAndGet();
                    closeQuietly(clientSocket);
                    continue;
                }
                // Idle/slow-read deadline: a stalled peer's readInt/readFully then fails with
                // SocketTimeoutException instead of parking the reader and holding the FD forever.
                // Read-idle (resets per read) so long-lived healthy connections are fine.
                try {
                    clientSocket.setSoTimeout(inboundReadTimeoutMs);
                } catch (SocketException e) {
                    closeQuietly(clientSocket);
                    continue;
                }
                // Track accepted sockets so close() can unblock their reader and
                // close them. A blocking readInt() is NOT interrupted by the
                // executor's shutdownNow (classic socket I/O ignores interrupts);
                // without an explicit close, a peer reconnecting on the same port
                // would never observe EOF and could not re-establish promptly.
                acceptedSockets.add(clientSocket);
                executor.submit(() -> {
                    try {
                        // Server-accepted: resolve + pin the peer's cert identity (dialTarget null).
                        handleInboundConnection(clientSocket, true, null);
                    } finally {
                        acceptedSockets.remove(clientSocket);
                    }
                });
            } catch (IOException e) {
                if (running.get()) {
                    // Log and continue; transient errors shouldn't kill the accept loop
                    System.err.println("Accept error: " + e.getMessage());
                }
            }
        }
    }

    /**
     * Reads inbound frames on a connection. Identity binding pins the connection's authorized
     * {@link NodeId} (when an allow-list is enforced) and drops any frame whose {@code senderId} differs:
     * <ul>
     *   <li><b>server-accepted</b> ({@code dialTarget == null}): resolve + authorize the peer's TLS cert
     *       identity on this accepted socket (Layer 1), then pin it.</li>
     *   <li><b>outbound-reverse</b> ({@code dialTarget != null}): a peer may reply on a connection WE
     *       dialed; the far end was hostname-verified on connect, so pin the KNOWN {@code dialTarget}
     *       directly. This closes the reverse-path bypass - a Byzantine peer that accepted our connection
     *       cannot write forged-{@code senderId} frames back on it.</li>
     * </ul>
     * Unenforced or plaintext leaves {@code pinnedIdentity} null and the read loop unchanged (legacy).
     */
    private void handleInboundConnection(Socket socket, boolean serverAccepted, NodeId dialTarget) {
        try (socket) {
            NodeId pinnedIdentity = null;
            boolean peerBound = false;
            if (peerIdentityPolicy.enforced()) {
                if (serverAccepted && socket instanceof SSLSocket ssl) {
                    // Layer 1: resolve + authorize the accepted peer's cert identity BEFORE any frame.
                    try {
                        // Force the handshake so the peer cert is available now. It holds an inbound slot, so it
                        // is bounded in all, however the peer paces its bytes; the read-idle deadline is restored
                        // after it for the frame read loop.
                        TlsHandshake.completeWithin(ssl, HANDSHAKE_TIMEOUT_MS);
                        ssl.setSoTimeout(inboundReadTimeoutMs);
                    } catch (IOException handshakeFailed) {
                        // Not an authorized peer: dropped. Counted as an identity rejection only when the peer
                        // presented a certificate and it was refused; a handshake that never got that far (the
                        // deadline, an EOF, a reset, a TCP health check) offered no identity to reject.
                        if (certificateRefused(handshakeFailed)) {
                            transportMetrics.onPeerIdentityRejected();
                        }
                        if (running.get()) {
                            LOG.warning(() -> "Peer-identity handshake failed; dropping connection: "
                                    + handshakeFailed.getMessage());
                        }
                        return;
                    }
                    pinnedIdentity = resolvePinnedIdentity(ssl);
                    if (pinnedIdentity == null) {
                        transportMetrics.onPeerIdentityRejected();
                        if (running.get()) {
                            LOG.warning("Peer certificate identity is not an authorized node; "
                                    + "dropping connection");
                        }
                        return;
                    }
                } else if (!serverAccepted && dialTarget != null) {
                    // Outbound-reverse: the far end is the target we dialed (hostname-verified on connect).
                    pinnedIdentity = dialTarget;
                }
            } else if (serverAccepted && socket instanceof SSLSocket ssl) {
                // Forced here too: left to the first read, the handshake would be bounded per read only, by the
                // read-idle deadline.
                try {
                    TlsHandshake.completeWithin(ssl, HANDSHAKE_TIMEOUT_MS);
                    ssl.setSoTimeout(inboundReadTimeoutMs);
                } catch (IOException handshakeFailed) {
                    if (running.get()) {
                        System.err.println("Inbound TLS handshake failed; dropping connection: "
                                + handshakeFailed.getMessage());
                    }
                    return;
                }
            }
            DataInputStream in = new DataInputStream(socket.getInputStream());
            while (running.get()) {
                int senderId = in.readInt();
                NodeId from = NodeId.of(senderId);

                // Layer 2: the self-declared senderId prefix must equal the connection's
                // authenticated identity (cert-resolved on accept, or the dialed target on the reverse
                // path). A cert-valid peer forging another node's id is dropped (desync-equivalent) and
                // counted. When enforced, a MISSING pin is also a DENY (fail closed, mirroring the Netty
                // transport) - enforced() implies mTLS (start() refuses plaintext), so a null pin here is
                // an unexpected unauthenticated frame, never a legitimate one.
                if (peerIdentityPolicy.enforced()
                        && (pinnedIdentity == null || !pinnedIdentity.equals(from))) {
                    transportMetrics.onPeerIdentityRejected();
                    if (running.get()) {
                        NodeId expected = pinnedIdentity;
                        LOG.warning(() -> "Peer senderId " + from + " does not match connection identity "
                                + expected + "; dropping connection");
                    }
                    return;
                }

                int frameLength = in.readInt();
                // Shared bounds-before-allocation check: identical to the Netty decoder's predicate,
                // so a lying length prefix is rejected the same way by both transports.
                if (!RaftWireProtocol.isValidFrameLength(frameLength)) {
                    transportMetrics.onInboundConnectionDropped();
                    throw new IOException("Invalid frame length: " + frameLength);
                }

                // Read the complete frame (length was already consumed, reconstruct)
                byte[] frameBytes = new byte[frameLength];
                frameBytes[0] = (byte) (frameLength >>> 24);
                frameBytes[1] = (byte) (frameLength >>> 16);
                frameBytes[2] = (byte) (frameLength >>> 8);
                frameBytes[3] = (byte) frameLength;
                in.readFully(frameBytes, 4, frameLength - 4);

                // Decode FIRST. Decode-side throws (CRC, version, type)
                // mean the stream is desynced and the connection must
                // drop. Handler-side throws are dispatched outside this
                // try so they cannot be misclassified as decode errors.
                FrameCodec.Frame frame;
                try {
                    frame = FrameCodec.decode(frameBytes);
                } catch (FrameCodec.UnsupportedWireVersionException e) {
                    transportMetrics.onInboundConnectionDropped();
                    if (running.get()) {
                        int observed = e.observedVersion();
                        String msg = e.getMessage();
                        logInboundFailureThrottled(suppressed -> "Inbound wire-version mismatch (observed=0x"
                                + Integer.toHexString(observed)
                                + "); dropping connection: " + msg + suppressedSuffix(suppressed));
                    }
                    return;
                } catch (IllegalArgumentException e) {
                    transportMetrics.onInboundConnectionDropped();
                    if (running.get()) {
                        String cls = e.getClass().getSimpleName();
                        String msg = e.getMessage();
                        logInboundFailureThrottled(suppressed -> "Inbound frame decode failure ("
                                + cls + "); dropping connection: " + msg + suppressedSuffix(suppressed));
                    }
                    return;
                }

                // The first frame to clear every check above is the point the connection's peer identity
                // is bound; an outbound-reverse connection is our own dial and says nothing new.
                if (serverAccepted && !peerBound) {
                    peerBound = true;
                    expediteReconnect(from);
                }

                // Dispatch to handler. A handler throw is logged but
                // does NOT desync the stream - keep reading.
                try {
                    if (inboundHandler != null) {
                        inboundHandler.accept(new InboundMessage(from, frame));
                    }
                    MessageHandler handler = messageHandler;
                    if (handler != null) {
                        handler.onMessage(from, frame);
                    }
                } catch (RuntimeException e) {
                    if (running.get()) {
                        NodeId peer = from;
                        MessageType type = frame.messageType();
                        String detail = e.getClass().getName() + ": " + e.getMessage();
                        // Throttled: the loop keeps reading, so a handler that throws on every
                        // frame would otherwise emit one WARN + stack trace per frame. Log class+message
                        // (the stack trace is dropped to keep the line bounded, as the adapter does).
                        logInboundFailureThrottled(suppressed -> "Inbound handler error from peer " + peer
                                + " for frame " + type + ": " + detail + suppressedSuffix(suppressed));
                    }
                }
            }
        } catch (EOFException e) {
            // Peer closed connection - normal during shutdown
        } catch (java.net.SocketTimeoutException e) {
            // Inbound read idle-deadline tripped: a slow-drip/stalled peer. Drop the connection
            // (try-with-resources closes the socket, releasing the reader vthread and FD).
            // Not a desync: the peer simply failed to make read progress within inboundReadTimeoutMs.
            if (running.get()) {
                System.err.println("Inbound read idle-timeout (" + inboundReadTimeoutMs
                        + "ms slowloris guard); dropping connection");
            }
        } catch (SocketException e) {
            if (running.get()) {
                System.err.println("Inbound connection error: " + e.getMessage());
            }
        } catch (IOException e) {
            if (running.get()) {
                System.err.println("Inbound read error: " + e.getMessage());
            }
        }
    }

    /** Whether a handshake failed because this node's trust manager refused the certificate the peer presented. */
    static boolean certificateRefused(IOException handshakeFailure) {
        if (!(handshakeFailure instanceof SSLHandshakeException)) {
            return false;
        }
        for (Throwable cause = handshakeFailure.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof CertificateException) {
                return true;
            }
        }
        return false;
    }

    /**
     * Resolves the peer's authorized {@link NodeId} from its verified certificate, per the policy's
     * marker mode. RDN mode (default) reads the Subject-DN marker - the same call as before, so an RDN
     * deployment is byte-identical. SAN-URI mode reads the peer cert's SAN URI entries.
     */
    private NodeId resolvePinnedIdentity(SSLSocket ssl) {
        if (peerIdentityPolicy.usesSanUriMarker()) {
            return peerIdentityPolicy.resolveFromSanUris(resolvePeerCertificate(ssl));
        }
        return peerIdentityPolicy.resolve(resolveCertIdentity(ssl));
    }

    /**
     * The verified peer-certificate Subject DN on an established mTLS socket, or {@code null} if no
     * verifiable peer certificate is present (fail-closed). Mirrors the edge plane's
     * {@code resolveCertIdentity}.
     */
    private static String resolveCertIdentity(SSLSocket ssl) {
        try {
            return ssl.getSession().getPeerPrincipal().getName();
        } catch (Exception e) {
            return null; // no verifiable peer certificate
        }
    }

    /**
     * The verified peer end-entity {@link X509Certificate} on an established mTLS socket, or {@code null}
     * if none is present (fail-closed). Used only for SAN-URI marker resolution.
     */
    private static X509Certificate resolvePeerCertificate(SSLSocket ssl) {
        try {
            Certificate[] chain = ssl.getSession().getPeerCertificates();
            return (chain != null && chain.length > 0 && chain[0] instanceof X509Certificate x) ? x : null;
        } catch (Exception e) {
            return null; // no verifiable peer certificate
        }
    }

    private PeerConnection createPeerConnection(NodeId target) {
        InetSocketAddress addr = peerAddresses.get(target);
        if (addr == null) {
            throw new IllegalArgumentException("Unknown peer: " + target);
        }
        return new PeerConnection(target, addr);
    }

    /**
     * Pre-encodes a frame into its on-wire byte sequence (sender id + frame), delegating to the
     * shared {@link RaftWireProtocol#encodeWire} so both transports are byte-identical by
     * construction.
     */
    private byte[] encodeWire(FrameCodec.Frame frame) {
        return RaftWireProtocol.encodeWire(self.id(), frame);
    }

    /**
     * Establishes a client socket to {@code address} with bounded connect and
     * (for TLS) bounded handshake. Runs ONLY on {@link #connectExecutor} - never
     * on the caller (tick) thread.
     */
    private Socket createClientSocket(InetSocketAddress address) throws IOException {
        if (tlsManager != null) {
            // peerContext(): the Raft interior may use a SEPARATE peer trust anchor. Identical to
            // currentContext() unless configd.raft.peerIdentity.trustStore is set (byte-identical then).
            SSLContext ctx = tlsManager.peerContext();
            SSLSocketFactory factory = ctx.getSocketFactory();
            // Use the hostname (not InetAddress) so the JDK keeps the SNI name and performs
            // HTTPS endpoint identification against it (hostname verification).
            String host = address.getHostString();
            // Create UNCONNECTED, then connect with a bounded timeout.
            // factory.createSocket(host, port) would connect synchronously with no timeout.
            SSLSocket socket = (SSLSocket) factory.createSocket();
            boolean ok = false;
            try {
                // The name lookup is inside the connect timeout: this is the one connector thread.
                BoundedConnect.connect(socket, host, address.getPort(), CONNECT_TIMEOUT_MS);
                TlsConfig tlsConfig = tlsManager.config();
                if (tlsConfig != null) {
                    if (!tlsConfig.protocols().isEmpty()) {
                        socket.setEnabledProtocols(tlsConfig.protocols().toArray(String[]::new));
                    }
                    if (!tlsConfig.ciphers().isEmpty()) {
                        socket.setEnabledCipherSuites(tlsConfig.ciphers().toArray(String[]::new));
                    }
                }
                // Enforce HTTPS endpoint identification: validates the peer's certificate against
                // the hostname, not just the trust anchor.
                SSLParameters params = socket.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                socket.setSSLParameters(params);
                // Bounded in all: this is the one connector thread, so a peer that stalls or paces its
                // handshake would otherwise hold off the dial to every other peer. Cleared afterwards so
                // steady-state reads use normal (blocking) semantics.
                TlsHandshake.completeWithin(socket, HANDSHAKE_TIMEOUT_MS);
                socket.setSoTimeout(0);
                ok = true;
                return socket;
            } finally {
                if (!ok) {
                    closeQuietly(socket);
                }
            }
        } else {
            // Bounded plaintext connect via no-arg constructor then connect(addr, timeout).
            Socket socket = new Socket();
            boolean ok = false;
            try {
                if (address.isUnresolved()) {
                    BoundedConnect.connect(socket, address.getHostString(), address.getPort(), CONNECT_TIMEOUT_MS);
                } else {
                    socket.connect(new InetSocketAddress(address.getAddress(), address.getPort()),
                            CONNECT_TIMEOUT_MS);
                }
                ok = true;
                return socket;
            } finally {
                if (!ok) {
                    closeQuietly(socket);
                }
            }
        }
    }

    private ServerSocket createServerSocket() throws IOException {
        if (tlsManager != null) {
            // peerContext(): the Raft interior may use a SEPARATE peer trust anchor (see createClientSocket).
            SSLContext ctx = tlsManager.peerContext();
            SSLServerSocketFactory factory = ctx.getServerSocketFactory();
            SSLServerSocket serverSocket = (SSLServerSocket) factory.createServerSocket();
            TlsConfig tlsConfig = tlsManager.config();
            if (tlsConfig != null) {
                if (tlsConfig.requireClientAuth()) {
                    serverSocket.setNeedClientAuth(true);
                }
                if (!tlsConfig.protocols().isEmpty()) {
                    serverSocket.setEnabledProtocols(tlsConfig.protocols().toArray(String[]::new));
                }
                if (!tlsConfig.ciphers().isEmpty()) {
                    serverSocket.setEnabledCipherSuites(tlsConfig.ciphers().toArray(String[]::new));
                }
            }
            return serverSocket;
        } else {
            return new ServerSocket();
        }
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Exception e) {
            }
        }
    }

    /**
     * Manages a single outbound TCP connection to a peer.
     *
     * <h3>Threading</h3>
     * <ul>
     *   <li>The caller (tick) thread only calls {@link #enqueueOrDrop} - a
     *       non-blocking {@code offer} onto {@link #queue} plus, when no
     *       connection exists, scheduling an async connect. It never touches a
     *       socket or stream.</li>
     *   <li>{@link #connectExecutor} runs {@link #connectAndStartWriter}: the
     *       bounded connect/handshake, then publishes {@code socket}/{@code out}
     *       and starts the writer.</li>
     *   <li>A single <em>writer</em> task (on {@link #executor}) drains
     *       {@link #queue} and writes to {@code out}. It is the only writer of a
     *       given stream, so no send lock is needed.</li>
     * </ul>
     * {@code socket}/{@code out} are {@code volatile}: published by the connector,
     * read by the writer and by {@link #enqueueOrDrop} (to decide connected-ness).
     * {@code connectInFlight} (an {@link AtomicBoolean}) ensures at most one
     * in-flight connect attempt per peer at a time.
     */
    private final class PeerConnection {
        private final NodeId target;
        private final InetSocketAddress address;
        private final BlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(OUTBOUND_QUEUE_CAPACITY);
        private final AtomicBoolean connectInFlight = new AtomicBoolean(false);
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private volatile Socket socket;
        private volatile DataOutputStream out;
        /** The delayed connect {@link #scheduleConnect} armed; guarded by {@code this}. */
        private ScheduledFuture<?> pendingConnect;

        PeerConnection(NodeId target, InetSocketAddress address) {
            this.target = target;
            this.address = address;
        }

        /**
         * Non-blocking. Called on the caller (tick) thread. If a connection is
         * established, the wire bytes are queued for the writer; otherwise an
         * async connect is scheduled (subject to {@link ConnectionManager}
         * backoff) and the frame is dropped (counted). Never blocks on I/O.
         */
        void enqueueOrDrop(byte[] wire) {
            if (closed.get()) {
                framesDropped.incrementAndGet();
                return;
            }
            // offer() is non-blocking; if the writer is connected it will drain.
            if (!queue.offer(wire)) {
                // Queue full: drop the OLDEST frame to favour fresher Raft state,
                // then retry once. Still bounded and non-blocking.
                queue.poll();
                framesDropped.incrementAndGet();
                if (!queue.offer(wire)) {
                    framesDropped.incrementAndGet();
                }
            }
            if (out == null) {
                // No established connection yet: schedule an async connect. The
                // frame stays queued and the writer delivers it once connected;
                // it is only lost if the queue overflows or the peer stays down
                // long enough for a newer send to evict it (drop-on-overflow).
                scheduleConnect();
            }
        }

        /**
         * Schedules an asynchronous connect on {@link #connectExecutor} if one is
         * not already in flight, honouring {@link ConnectionManager} backoff by
         * delaying the attempt rather than dropping it. Returns immediately - the
         * (possibly long) connect runs only on the connector thread.
         */
        private void scheduleConnect() {
            if (closed.get() || !running.get()) {
                return;
            }
            if (!connectInFlight.compareAndSet(false, true)) {
                return; // a connect is already in flight or scheduled for this peer
            }
            // Read the delay and publish the future atomically with respect to connectNow, which could
            // otherwise reset the backoff between the two and miss the stale long-delayed future.
            synchronized (this) {
                long delayMs;
                synchronized (connectionManager) {
                    delayMs = connectionManager.backoffRemainingMs(target);
                }
                try {
                    pendingConnect = connectExecutor.schedule(
                            this::connectAndStartWriter, delayMs, TimeUnit.MILLISECONDS);
                } catch (RejectedExecutionException e) {
                    // Executor shutting down; relinquish the in-flight flag.
                    connectInFlight.set(false);
                }
            }
        }

        /**
         * Replaces a connect still waiting out its backoff delay with an immediate one. A connect that
         * is already running is left alone; cancel(false) only succeeds before the task starts, and only
         * then is the in-flight flag ours to release.
         */
        void connectNow() {
            if (closed.get() || !running.get() || out != null) {
                return;
            }
            synchronized (this) {
                ScheduledFuture<?> pending = pendingConnect;
                if (pending != null && pending.cancel(false)) {
                    pendingConnect = null;
                    connectInFlight.set(false);
                }
            }
            scheduleConnect();
        }

        /**
         * Runs ONLY on {@link #connectExecutor}. Performs the bounded
         * connect/handshake, publishes the socket, starts reader + writer, and
         * updates {@link ConnectionManager}. On failure it records backoff and, if
         * frames are still queued, reschedules a (now longer-delayed) reconnect so
         * queued frames are eventually delivered without needing a new send.
         */
        private void connectAndStartWriter() {
            boolean connected = false;
            try {
                if (closed.get() || !running.get()) {
                    return;
                }
                Socket s = createClientSocket(address);
                s.setTcpNoDelay(true);
                s.setKeepAlive(true);
                DataOutputStream o = new DataOutputStream(s.getOutputStream());

                // Publish before starting tasks so the writer/enqueue see them. A close() that ran during the
                // handshake found no socket to close and has shut the executors down, so the socket is ours to
                // close; one that runs after the publish takes it from close() instead, never both.
                if (!publish(s, o)) {
                    BoundedClose.closeWithin(s, HANDSHAKE_TIMEOUT_MS);
                    return;
                }

                // Reader for any messages the peer sends back on this socket. When
                // the peer closes (EOF/RST), the reader returns; we tear the
                // connection down so a reconnect re-establishes. This is how a
                // dropped peer is detected promptly even if no write has failed yet.
                executor.submit(() -> {
                    try {
                        // Outbound-reverse reader: a peer may reply on this connection WE dialed. Bind its
                        // frames to the KNOWN target (hostname-verified on connect) so a Byzantine peer
                        // cannot write forged-senderId frames back on it (reverse-path binding).
                        handleInboundConnection(s, false, target);
                    } finally {
                        teardown(s);
                    }
                });
                executor.submit(() -> writerLoop(s, o));

                synchronized (connectionManager) {
                    connectionManager.markConnected(target);
                }
                connected = true;
            } catch (RejectedExecutionException e) {
                // The executor shut down between the publish and the submit. Whoever takes the published socket
                // closes it: close() normally has already; if nothing has, it is ours.
                Socket s = unpublish();
                if (s != null) {
                    BoundedClose.closeWithin(s, HANDSHAKE_TIMEOUT_MS);
                }
            } catch (IOException e) {
                synchronized (connectionManager) {
                    connectionManager.markDisconnected(target);
                }
                if (running.get() && !closed.get()) {
                    System.err.println("Connect to peer " + target + " failed: " + e.getMessage());
                }
            } finally {
                connectInFlight.set(false);
                // If the connect failed and frames are still waiting, retry after
                // the (now larger) backoff. Released the in-flight flag above so
                // scheduleConnect's CAS succeeds.
                if (!connected && !closed.get() && running.get() && !queue.isEmpty()) {
                    scheduleConnect();
                }
            }
        }

        /**
         * The sole writer of {@code o}. Drains the queue and writes frames. On an
         * I/O error the frame currently in hand is returned to the queue (so a
         * dropped connection does not silently lose the in-flight frame) and the
         * connection is torn down; {@link #teardown} then schedules a reconnect if
         * frames remain, so delivery resumes without waiting for the next send.
         */
        private void writerLoop(Socket s, DataOutputStream o) {
            try {
                while (running.get() && !closed.get() && !s.isClosed()) {
                    byte[] wire = queue.poll(1, TimeUnit.SECONDS);
                    if (wire == null) {
                        continue; // idle; re-check liveness
                    }
                    try {
                        o.write(wire);
                        o.flush();
                    } catch (IOException e) {
                        // Return the unsent frame for re-delivery by the next
                        // connection (bounded; drop if the queue is full).
                        if (!queue.offer(wire)) {
                            framesDropped.incrementAndGet();
                        }
                        throw e;
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                if (running.get() && !closed.get()) {
                    System.err.println("Write to peer " + target + " failed: " + e.getMessage());
                }
            } finally {
                teardown(s);
            }
        }

        /**
         * Resets this connection so a subsequent send re-connects. Idempotent and
         * safe to call from both the reader and the writer task (whichever notices
         * the drop first). Only clears the published fields if {@code s} is still
         * the live socket, so it never clobbers a newer connection that a
         * concurrent connect may have published. If frames are still queued, a
         * reconnect is scheduled so delivery resumes without a new send arriving
         * (subject to {@link ConnectionManager} backoff).
         */
        private void teardown(Socket s) {
            boolean wasLive;
            synchronized (this) {
                wasLive = (this.socket == s);
                if (wasLive) {
                    this.out = null;
                    this.socket = null;
                }
            }
            closeQuietly(s);
            if (wasLive && !closed.get()) {
                synchronized (connectionManager) {
                    connectionManager.markDisconnected(target);
                }
                if (!queue.isEmpty() && running.get()) {
                    scheduleConnect();
                }
            }
        }

        /** Publishes a connected socket, unless this connection or the transport has closed meanwhile. */
        private synchronized boolean publish(Socket s, DataOutputStream o) {
            if (closed.get() || !running.get()) {
                return false;
            }
            this.socket = s;
            this.out = o;
            return true;
        }

        /** Takes the published socket, or null if close() or a teardown already has. */
        private synchronized Socket unpublish() {
            Socket s = socket;
            out = null;
            socket = null;
            return s;
        }

        /** Marks this connection closed and returns its socket, or null if none, for the caller to close. */
        synchronized Socket close() {
            closed.set(true);
            queue.clear();
            return unpublish();
        }
    }
}
