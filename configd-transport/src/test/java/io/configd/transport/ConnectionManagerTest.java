package io.configd.transport;

import io.configd.common.NodeId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class ConnectionManagerTest {

    private final AtomicLong fakeTimeMs = new AtomicLong(0);
    private final AtomicLong fakeTimeNanos = new AtomicLong(0);
    private ConnectionManager manager;

    @BeforeEach
    void setUp() {
        io.configd.common.Clock fakeClock = new io.configd.common.Clock() {
            @Override public long currentTimeMillis() { return fakeTimeMs.get(); }
            @Override public long nanoTime() { return fakeTimeNanos.get(); }
        };
        manager = new ConnectionManager(fakeClock);
    }

    @Test
    void newPeerStartsDisconnected() {
        NodeId peer = NodeId.of(1);
        manager.addPeer(peer);
        assertEquals(ConnectionManager.ConnectionState.DISCONNECTED, manager.state(peer));
        assertTrue(manager.canSend(peer));
    }

    @Test
    void markConnectedTransitionsState() {
        NodeId peer = NodeId.of(1);
        manager.addPeer(peer);
        manager.markConnected(peer);
        assertEquals(ConnectionManager.ConnectionState.CONNECTED, manager.state(peer));
        assertTrue(manager.canSend(peer));
    }

    @Test
    void markDisconnectedEntersBackoff() {
        NodeId peer = NodeId.of(1);
        manager.addPeer(peer);
        manager.markConnected(peer);
        manager.markDisconnected(peer);

        assertEquals(ConnectionManager.ConnectionState.BACKING_OFF, manager.state(peer));
        assertFalse(manager.canSend(peer));
    }

    @Test
    void backoffExpiresAfterTimeout() {
        NodeId peer = NodeId.of(1);
        manager.addPeer(peer);
        manager.markConnected(peer);
        manager.markDisconnected(peer);

        advanceMonotonicMs(250);
        assertEquals(ConnectionManager.ConnectionState.DISCONNECTED, manager.state(peer));
        assertTrue(manager.canSend(peer));
    }

    @Test
    void wallClockStepBackDoesNotStretchReconnectDelay() {
        NodeId peer = NodeId.of(1);
        manager.addPeer(peer);
        fakeTimeMs.set(10_000_000L);
        manager.markDisconnected(peer); // backoff 200ms

        fakeTimeMs.addAndGet(-3_600_000L); // NTP steps the wall clock back an hour
        assertEquals(200, manager.backoffRemainingMs(peer),
                "the reconnect delay must stay the 200ms backoff, not grow by the wall-clock step");

        advanceMonotonicMs(200);
        assertEquals(0, manager.backoffRemainingMs(peer));
        assertEquals(ConnectionManager.ConnectionState.DISCONNECTED, manager.state(peer));
    }

    @Test
    void wallClockStepForwardDoesNotCutBackoffShort() {
        NodeId peer = NodeId.of(1);
        manager.addPeer(peer);
        manager.markDisconnected(peer); // backoff 200ms

        fakeTimeMs.addAndGet(3_600_000L);
        assertEquals(200, manager.backoffRemainingMs(peer));
        assertEquals(ConnectionManager.ConnectionState.BACKING_OFF, manager.state(peer));
    }

    private void advanceMonotonicMs(long ms) {
        fakeTimeNanos.addAndGet(java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(ms));
    }

    @Test
    void consecutiveFailuresIncrement() {
        NodeId peer = NodeId.of(1);
        manager.addPeer(peer);
        manager.markDisconnected(peer);
        assertEquals(1, manager.consecutiveFailures(peer));

        advanceMonotonicMs(500);
        manager.markDisconnected(peer);
        assertEquals(2, manager.consecutiveFailures(peer));
    }

    @Test
    void markConnectedResetsFailures() {
        NodeId peer = NodeId.of(1);
        manager.addPeer(peer);
        manager.markDisconnected(peer);
        manager.markDisconnected(peer);
        manager.markConnected(peer);
        assertEquals(0, manager.consecutiveFailures(peer));
    }

    @Test
    void removePeer() {
        NodeId peer = NodeId.of(1);
        manager.addPeer(peer);
        manager.removePeer(peer);
        assertFalse(manager.peers().contains(peer));
    }

    /** Drives {@code peer} into the 6400 ms backoff step: six doublings of the 100 ms base. */
    private void backOffDeeply(NodeId peer) {
        for (int i = 0; i < 6; i++) {
            manager.markDisconnected(peer);
        }
        assertEquals(6400, manager.backoffRemainingMs(peer));
    }

    @Test
    void resetBackoffClearsTheDelayAndRestartsTheLadderFromTheBase() {
        NodeId peer = NodeId.of(1);
        manager.addPeer(peer);
        backOffDeeply(peer);

        assertTrue(manager.resetBackoff(peer));
        assertEquals(0, manager.backoffRemainingMs(peer), "a reset peer may be dialled at once");
        assertEquals(ConnectionManager.ConnectionState.DISCONNECTED, manager.state(peer));
        assertTrue(manager.canSend(peer));

        manager.markDisconnected(peer);
        assertEquals(200, manager.backoffRemainingMs(peer),
                "a dial that fails right after a reset backs off from the base again, not from 6400ms");
    }

    @Test
    void resetBackoffIsRateLimitedToOncePerBaseInterval() {
        NodeId peer = NodeId.of(1);
        manager.addPeer(peer);
        backOffDeeply(peer);
        assertTrue(manager.resetBackoff(peer));

        manager.markDisconnected(peer); // 200ms
        advanceMonotonicMs(99);
        assertFalse(manager.resetBackoff(peer), "a second reset inside the 100ms base interval is refused");
        assertEquals(101, manager.backoffRemainingMs(peer), "a refused reset leaves the backoff untouched");

        advanceMonotonicMs(1);
        assertTrue(manager.resetBackoff(peer), "exactly one base interval later a reset is granted again");
        assertEquals(0, manager.backoffRemainingMs(peer));
    }

    @Test
    void firstResetIsGrantedWhateverTheMonotonicOrigin() {
        // nanoTime may be any value, including 0 or negative: the first reset must not be mistaken
        // for one granted "just now" at time 0.
        NodeId peer = NodeId.of(1);
        manager.addPeer(peer);
        fakeTimeNanos.set(0);
        manager.markDisconnected(peer);
        assertTrue(manager.resetBackoff(peer));

        NodeId other = NodeId.of(2);
        manager.addPeer(other);
        fakeTimeNanos.set(-5_000_000_000L);
        manager.markDisconnected(other);
        assertTrue(manager.resetBackoff(other));
    }

    @Test
    void resetBackoffIsPerPeer() {
        NodeId a = NodeId.of(1);
        NodeId b = NodeId.of(2);
        manager.addPeer(a);
        manager.addPeer(b);
        backOffDeeply(a);
        backOffDeeply(b);

        assertTrue(manager.resetBackoff(a));
        assertTrue(manager.resetBackoff(b), "a reset of one peer must not consume another peer's allowance");
        assertEquals(0, manager.backoffRemainingMs(b));
    }

    @Test
    void resetBackoffIsANoOpForAConnectedOrUnknownPeer() {
        NodeId peer = NodeId.of(1);
        manager.addPeer(peer);
        manager.markConnected(peer);
        assertFalse(manager.resetBackoff(peer), "nothing to reset on a live connection");
        assertEquals(ConnectionManager.ConnectionState.CONNECTED, manager.state(peer));

        assertFalse(manager.resetBackoff(NodeId.of(99)), "an unconfigured id has no backoff to reset");
        assertFalse(manager.peers().contains(NodeId.of(99)), "and must not be added as a side effect");
    }

    @Test
    void resetBackoffKeepsTheFailureCount() {
        NodeId peer = NodeId.of(1);
        manager.addPeer(peer);
        backOffDeeply(peer);
        manager.resetBackoff(peer);
        assertEquals(6, manager.consecutiveFailures(peer),
                "only a successful connect clears the failure history");
    }

    @Test
    void unknownPeerReturnsDisconnected() {
        assertEquals(ConnectionManager.ConnectionState.DISCONNECTED,
                manager.state(NodeId.of(99)));
    }
}
