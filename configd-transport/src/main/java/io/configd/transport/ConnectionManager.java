package io.configd.transport;

import io.configd.common.Clock;
import io.configd.common.NodeId;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Manages logical connection state only; actual socket/channel management is delegated to
 * the transport implementation (e.g., Netty).
 * <p>
 * Single-threaded access from the transport I/O thread. No synchronization is used.
 */
public final class ConnectionManager {

    public enum ConnectionState {
        CONNECTED,
        BACKING_OFF,
        DISCONNECTED
    }

    private static final long INITIAL_BACKOFF_MS = 100;
    private static final long MAX_BACKOFF_MS = 30_000;
    private static final double BACKOFF_MULTIPLIER = 2.0;

    private final Clock clock;
    private final Map<NodeId, PeerConnection> peers;

    public ConnectionManager(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.peers = new HashMap<>();
    }

    public void addPeer(NodeId peer) {
        Objects.requireNonNull(peer, "peer must not be null");
        peers.putIfAbsent(peer, new PeerConnection());
    }

    public void removePeer(NodeId peer) {
        peers.remove(peer);
    }

    public void markConnected(NodeId peer) {
        PeerConnection conn = peers.get(peer);
        if (conn != null) {
            conn.state = ConnectionState.CONNECTED;
            conn.currentBackoffMs = INITIAL_BACKOFF_MS;
            conn.lastAttemptNanos = clock.nanoTime();
            conn.consecutiveFailures = 0;
        }
    }

    public void markDisconnected(NodeId peer) {
        PeerConnection conn = peers.get(peer);
        if (conn != null) {
            conn.state = ConnectionState.BACKING_OFF;
            conn.lastAttemptNanos = clock.nanoTime();
            conn.consecutiveFailures++;
            conn.currentBackoffMs = Math.min(
                    (long) (conn.currentBackoffMs * BACKOFF_MULTIPLIER),
                    MAX_BACKOFF_MS);
        }
    }

    /**
     * Clears the reconnect backoff of a peer that has just proven itself reachable by connecting in, so
     * the outbound re-dial does not wait out a backoff accrued while the peer was down.
     *
     * <p>Granted at most once per {@value #INITIAL_BACKOFF_MS} ms per peer: a peer that reconnects in a
     * loop can re-arm the dial at the base backoff rate, never spin it. The caller must only invoke this
     * once the inbound connection's identity is bound, because the reset is what an attacker would need
     * to defeat the backoff.
     *
     * @return {@code true} if the backoff was cleared and the caller should dial now; {@code false} if
     *         the peer is unknown, already connected, or the per-peer rate limit refused it
     */
    public boolean resetBackoff(NodeId peer) {
        PeerConnection conn = peers.get(peer);
        if (conn == null || conn.state == ConnectionState.CONNECTED) {
            return false;
        }
        long now = clock.nanoTime();
        if (conn.everReset
                && now - conn.lastResetNanos < TimeUnit.MILLISECONDS.toNanos(INITIAL_BACKOFF_MS)) {
            return false;
        }
        conn.everReset = true;
        conn.lastResetNanos = now;
        conn.state = ConnectionState.DISCONNECTED;
        conn.currentBackoffMs = INITIAL_BACKOFF_MS;
        return true;
    }

    public ConnectionState state(NodeId peer) {
        PeerConnection conn = peers.get(peer);
        if (conn == null) {
            return ConnectionState.DISCONNECTED;
        }
        if (conn.state == ConnectionState.BACKING_OFF) {
            long elapsed = elapsedMs(conn);
            if (elapsed >= conn.currentBackoffMs) {
                conn.state = ConnectionState.DISCONNECTED;
            }
        }
        return conn.state;
    }

    public boolean canSend(NodeId peer) {
        ConnectionState s = state(peer);
        return s == ConnectionState.CONNECTED || s == ConnectionState.DISCONNECTED;
    }

    public int consecutiveFailures(NodeId peer) {
        PeerConnection conn = peers.get(peer);
        return (conn != null) ? conn.consecutiveFailures : 0;
    }

    /** Lets a connector schedule a reconnect that respects the backoff without polling. */
    public long backoffRemainingMs(NodeId peer) {
        PeerConnection conn = peers.get(peer);
        if (conn == null || conn.state != ConnectionState.BACKING_OFF) {
            return 0;
        }
        long remaining = conn.currentBackoffMs - elapsedMs(conn);
        return Math.max(0, remaining);
    }

    // Monotonic: a wall-clock step back would otherwise stretch the reconnect delay by the size of the step.
    private long elapsedMs(PeerConnection conn) {
        return TimeUnit.NANOSECONDS.toMillis(clock.nanoTime() - conn.lastAttemptNanos);
    }

    public Set<NodeId> peers() {
        return Set.copyOf(peers.keySet());
    }

    public void resetAll() {
        for (PeerConnection conn : peers.values()) {
            conn.state = ConnectionState.DISCONNECTED;
            conn.currentBackoffMs = INITIAL_BACKOFF_MS;
            conn.consecutiveFailures = 0;
        }
    }

    private static final class PeerConnection {
        ConnectionState state = ConnectionState.DISCONNECTED;
        long lastAttemptNanos;
        long currentBackoffMs = INITIAL_BACKOFF_MS;
        int consecutiveFailures;
        // nanoTime has no reserved "never" value, so the first reset is tracked separately.
        boolean everReset;
        long lastResetNanos;
    }
}
