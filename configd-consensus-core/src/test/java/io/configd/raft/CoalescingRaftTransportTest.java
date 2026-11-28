package io.configd.raft;

import io.configd.common.NodeId;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Routing rules of {@link CoalescingRaftTransport}: only an empty AppendEntries (a heartbeat) sent while
 * the current owner's {@link HeartbeatCoalescer} is collecting is buffered; every other message, and a
 * heartbeat with no bound, no resolved, or no collecting coalescer, goes straight to the delegate so it
 * is never delayed or lost.
 */
class CoalescingRaftTransportTest {

    private static final int GROUP = 4;
    private static final NodeId LEADER = NodeId.of(1);
    private static final NodeId PEER = NodeId.of(2);

    private record Sent(NodeId target, RaftMessage message) {}

    private final List<Sent> delivered = new ArrayList<>();
    private final RaftTransport delegate = (target, message) -> delivered.add(new Sent(target, message));

    private static AppendEntriesRequest heartbeat(long commit) {
        return new AppendEntriesRequest(3, LEADER, 0, 0, List.of(), commit);
    }

    private static AppendEntriesRequest withEntry() {
        return new AppendEntriesRequest(3, LEADER, 0, 0, List.of(new LogEntry(1, 3, new byte[] {1})), 0);
    }

    @Test
    void exposesItsDelegate() {
        assertSame(delegate, new CoalescingRaftTransport(delegate, GROUP).delegate());
    }

    @Test
    void heartbeatWithNoBoundCoalescerPassesThrough() {
        CoalescingRaftTransport t = new CoalescingRaftTransport(delegate, GROUP);
        AppendEntriesRequest hb = heartbeat(5);
        t.send(PEER, hb);
        assertEquals(List.of(new Sent(PEER, hb)), delivered);
    }

    @Test
    void heartbeatDuringATickWindowIsBufferedNotSent() {
        HeartbeatCoalescer hc = new HeartbeatCoalescer();
        CoalescingRaftTransport t = new CoalescingRaftTransport(delegate, GROUP);
        t.bindCoalescer(() -> hc);
        hc.beginTick();

        AppendEntriesRequest hb = heartbeat(5);
        t.send(PEER, hb);
        assertTrue(delivered.isEmpty(), "a buffered heartbeat must not also be sent");
        assertEquals(Map.of(PEER, Map.of(GROUP, hb)), hc.drainAndEndTick());
    }

    @Test
    void heartbeatOutsideATickWindowIsSentImmediately() {
        HeartbeatCoalescer hc = new HeartbeatCoalescer();
        CoalescingRaftTransport t = new CoalescingRaftTransport(delegate, GROUP);
        t.bindCoalescer(() -> hc);

        AppendEntriesRequest hb = heartbeat(6);
        t.send(PEER, hb);
        assertEquals(List.of(new Sent(PEER, hb)), delivered);
        assertTrue(hc.pendingPeers().isEmpty());
    }

    @Test
    void heartbeatIsSentWhenTheResolverYieldsNoCoalescer() {
        CoalescingRaftTransport t = new CoalescingRaftTransport(delegate, GROUP);
        t.bindCoalescer(() -> null);
        AppendEntriesRequest hb = heartbeat(7);
        t.send(PEER, hb);
        assertEquals(List.of(new Sent(PEER, hb)), delivered);
    }

    @Test
    void entryCarryingAppendEntriesAndOtherMessagesAlwaysPassThrough() {
        HeartbeatCoalescer hc = new HeartbeatCoalescer();
        CoalescingRaftTransport t = new CoalescingRaftTransport(delegate, GROUP);
        t.bindCoalescer(() -> hc);
        hc.beginTick();

        AppendEntriesRequest ae = withEntry();
        RequestVoteRequest vote = new RequestVoteRequest(3, LEADER, 0, 0, false);
        t.send(PEER, ae);
        t.send(PEER, vote);
        assertEquals(List.of(new Sent(PEER, ae), new Sent(PEER, vote)), delivered);
        assertTrue(hc.pendingPeers().isEmpty(), "only heartbeats are coalesced");
    }

    /** The resolver is consulted per send, so a rehomed group buffers into its new owner's coalescer. */
    @Test
    void resolverIsReadAtSendTimeSoRehomingFollowsTheNewOwner() {
        HeartbeatCoalescer oldOwner = new HeartbeatCoalescer();
        HeartbeatCoalescer newOwner = new HeartbeatCoalescer();
        HeartbeatCoalescer[] current = {oldOwner};
        CoalescingRaftTransport t = new CoalescingRaftTransport(delegate, GROUP);
        t.bindCoalescer(() -> current[0]);
        oldOwner.beginTick();
        newOwner.beginTick();

        current[0] = newOwner;
        t.send(PEER, heartbeat(8));
        assertTrue(oldOwner.pendingPeers().isEmpty());
        assertEquals(java.util.Set.of(PEER), newOwner.pendingPeers());
    }

    @Test
    void nullArgumentsAreRejected() {
        assertThrows(NullPointerException.class, () -> new CoalescingRaftTransport(null, GROUP));
        assertThrows(NullPointerException.class, () -> new CoalescingRaftTransport(delegate, GROUP).bindCoalescer(null));
    }
}
