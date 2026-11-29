package io.configd.raft;

import io.configd.common.NodeId;
import io.configd.raft.InstallSnapshotTest.TestCluster;
import io.configd.raft.InstallSnapshotTest.TestStateMachine;
import io.configd.raft.InstallSnapshotTest.TestTransport;
import io.configd.raft.InstallSnapshotTest.TestTransport.SentMessage;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An InstallSnapshot whose last included entry the follower already holds, or has already applied, must not
 * reset the follower's state machine (Raft paper section 7, rules 6 to 8). {@code lastApplied} only moves forward,
 * so a restore below it would leave the state machine at the snapshot while the node believes it applied
 * everything after, and those entries would never be applied again.
 * <p>
 * The state machine here records each applied index; its state is "snap-" plus the last index it applied, and a
 * restore replaces that state with the snapshot's bytes.
 */
class StaleInstallSnapshotTest {

    private static final NodeId N1 = NodeId.of(1);
    private static final NodeId N2 = NodeId.of(2);
    private static final NodeId N3 = NodeId.of(3);

    private static final byte[] CMD = "x".getBytes(StandardCharsets.UTF_8);

    private record Follower(RaftNode node, RaftLog log, TestStateMachine sm, TestTransport transport) {}

    private static Follower follower() {
        RaftLog log = new RaftLog();
        TestTransport transport = new TestTransport();
        TestStateMachine sm = new TestStateMachine();
        RaftNode node = new RaftNode(RaftConfig.of(N2, Set.of(N1)), log, transport, sm, new java.util.Random(42));
        return new Follower(node, log, sm, transport);
    }

    private static List<LogEntry> entries(long from, long to, long term) {
        List<LogEntry> out = new ArrayList<>();
        for (long i = from; i <= to; i++) {
            out.add(new LogEntry(i, term, CMD));
        }
        return out;
    }

    private static List<Long> appliedIndexes(TestStateMachine sm) {
        return sm.applied.stream().map(TestStateMachine.AppliedEntry::index).toList();
    }

    private static String state(TestStateMachine sm) {
        return new String(sm.snapshotData, StandardCharsets.UTF_8);
    }

    @Test
    void aSnapshotBelowTheAppliedIndexLeavesTheStateMachineAlone() {
        Follower f = follower();
        f.node().handleMessage(new AppendEntriesRequest(1, N1, 0, 0, entries(1, 5, 1), 5));
        assertEquals(5, f.log().lastApplied());
        f.transport().clear();

        f.node().handleMessage(new InstallSnapshotRequest(1, N1, 3, 1, 0, "snap-3".getBytes(StandardCharsets.UTF_8), true));

        assertNull(f.sm().restoredFrom, "a snapshot at 3 must not reset a state machine that applied 5");
        assertEquals("snap-5", state(f.sm()), "the state machine still reflects index 5");
        assertEquals(List.of(1L, 2L, 3L, 4L, 5L), appliedIndexes(f.sm()), "every entry applied exactly once");
        assertEquals(5, f.log().lastApplied());
        assertEquals(0, f.log().snapshotIndex(), "the log is not compacted by a snapshot it did not install");
        assertNotNull(f.log().entryAt(4), "entries after the snapshot point are kept");
        InstallSnapshotResponse resp = f.transport().messagesOfType(InstallSnapshotResponse.class).getFirst();
        assertTrue(resp.success());
        assertEquals(5, resp.lastIncludedIndex(), "the reply tells the leader how far this node already is");
    }

    @Test
    void aSnapshotAtTheAppliedIndexIsNotReinstalled() {
        Follower f = follower();
        f.node().handleMessage(new AppendEntriesRequest(1, N1, 0, 0, entries(1, 4, 1), 4));
        f.transport().clear();

        f.node().handleMessage(new InstallSnapshotRequest(1, N1, 4, 1, 0, "snap-4".getBytes(StandardCharsets.UTF_8), true));

        assertNull(f.sm().restoredFrom, "a duplicate of the applied state is not a reason to reset the state machine");
        assertEquals(List.of(1L, 2L, 3L, 4L), appliedIndexes(f.sm()));
    }

    @Test
    void aSnapshotWhoseLastEntryTheLogHoldsCommitsAndAppliesFromTheLog() {
        Follower f = follower();
        // Entries 1-5 arrive, but only 1-2 are known committed.
        f.node().handleMessage(new AppendEntriesRequest(1, N1, 0, 0, entries(1, 5, 1), 2));
        assertEquals(2, f.log().lastApplied());
        f.transport().clear();

        f.node().handleMessage(new InstallSnapshotRequest(1, N1, 4, 1, 0, "snap-4".getBytes(StandardCharsets.UTF_8), true));

        assertNull(f.sm().restoredFrom, "the log already holds entry 4 at term 1, so nothing is restored");
        assertEquals(List.of(1L, 2L, 3L, 4L), appliedIndexes(f.sm()), "3 and 4 are applied from the log");
        assertEquals(4, f.log().commitIndex());
        assertNotNull(f.log().entryAt(5), "the entry after the snapshot point is kept (rule 6)");
        InstallSnapshotResponse resp = f.transport().messagesOfType(InstallSnapshotResponse.class).getFirst();
        assertTrue(resp.success());
        assertEquals(4, resp.lastIncludedIndex());
    }

    @Test
    void aSnapshotConflictingWithAnUncommittedEntryDiscardsTheWholeLog() {
        Follower f = follower();
        // 1-2 committed at term 1; 3-5 appended at term 1 but never committed.
        f.node().handleMessage(new AppendEntriesRequest(1, N1, 0, 0, entries(1, 5, 1), 2));
        f.transport().clear();

        // A later leader committed a different entry at 4, in term 2, and snapshotted there.
        byte[] snap = "snap-4@t2".getBytes(StandardCharsets.UTF_8);
        f.node().handleMessage(new InstallSnapshotRequest(2, N1, 4, 2, 0, snap, true));

        assertArrayEquals(snap, f.sm().restoredFrom, "the conflicting snapshot is installed");
        assertEquals(4, f.log().snapshotIndex());
        assertEquals(2, f.log().snapshotTerm());
        assertEquals(4, f.log().lastIndex(), "nothing of the old term survives past the snapshot (rule 7)");
        assertNull(f.log().entryAt(5));
        assertEquals(4, f.log().lastApplied());
    }

    /**
     * The organic path to a snapshot below the follower's applied index, with an in-order transport and a correct
     * leader. A new leader whose log was compacted at S probes a follower that lags but has applied past S. Each
     * rejected probe lowers {@code nextIndex} by one, and a rejection does not say which probe it answers, so
     * several heartbeats sent before the first rejection returns push {@code nextIndex} below S. The leader then
     * ships its snapshot at S, which reaches the follower after the follower has caught up past it.
     */
    @Test
    void rejectedDuplicateProbesMakeANewLeaderShipASnapshotBelowTheFollowersAppliedIndex() {
        TestCluster c = new TestCluster(3);
        RaftNode n1 = c.nodes.get(N1);
        RaftNode n3 = c.nodes.get(N3);
        RaftLog log2 = c.logs.get(N2);
        RaftLog log3 = c.logs.get(N3);
        TestStateMachine sm2 = c.stateMachines.get(N2);

        c.electLeader(N1);
        assertEquals(RaftRole.LEADER, n1.role());
        for (int i = 0; i < 3; i++) {
            commitEverywhere(c, n1);
        }
        // n3 compacts at S while everyone is level; then one more entry reaches every node.
        assertTrue(n3.triggerSnapshot());
        long s = log3.snapshotIndex();
        commitEverywhere(c, n1);
        assertTrue(log2.lastApplied() > s, "precondition: n2 applied past S");

        // n2 stops hearing anything; two more entries commit on n1 and n3.
        for (int i = 0; i < 2; i++) {
            assertEquals(ProposalResult.ACCEPTED, n1.propose(CMD).result());
            pump(c, route -> route.to().equals(N2) ? Fate.DROP : Fate.DELIVER);
            heartbeat(c, n1, route -> route.to().equals(N2) ? Fate.DROP : Fate.DELIVER);
        }
        assertEquals(log3.commitIndex(), log3.lastApplied());
        long n2AppliedBefore = log2.lastApplied();
        assertTrue(log3.lastApplied() > n2AppliedBefore, "precondition: n2 lags n3");

        // Leadership moves to n3, which never sent n2 anything and holds the log only from S on.
        assertTrue(n1.transferLeadership(N3));
        pump(c, route -> route.to().equals(N2) || route.from().equals(N2) ? Fate.DROP : Fate.DELIVER);
        assertEquals(RaftRole.LEADER, n3.role(), "n3 must have taken over");

        // n3 heartbeats several times before n2's first reply comes back; its probes to n2 queue up.
        for (int beat = 0; beat < 6; beat++) {
            heartbeat(c, n3, route -> route.to().equals(N2) ? Fate.HOLD : Fate.DELIVER);
        }

        // Now the link to n2 works again, in order, and the cluster runs until it is quiet.
        List<long[]> snapshotsBelowApplied = new ArrayList<>();
        pump(c, route -> {
            if (route.to().equals(N2) && route.message() instanceof InstallSnapshotRequest req
                    && req.lastIncludedIndex() < log2.lastApplied()) {
                snapshotsBelowApplied.add(new long[]{req.lastIncludedIndex(), log2.lastApplied()});
            }
            return Fate.DELIVER;
        });
        heartbeat(c, n3, route -> Fate.DELIVER);

        assertFalse(snapshotsBelowApplied.isEmpty(),
                "reachability: the leader shipped n2 a snapshot below n2's applied index");
        assertEquals(s, snapshotsBelowApplied.getFirst()[0], "the snapshot is n3's compaction point S");

        // The fix: n2 never reset its state machine, applied every index once, and caught up.
        assertNull(sm2.restoredFrom, "n2's state machine must not be rewound to S");
        assertEquals(log3.lastApplied(), log2.lastApplied());
        assertEquals("snap-" + log2.lastApplied(), state(sm2), "n2's state reflects its applied index");
        List<Long> applied = appliedIndexes(sm2);
        for (int i = 0; i < applied.size(); i++) {
            assertEquals(i + 1L, applied.get(i), "n2 applies each index once, in order: " + applied);
        }
    }

    private enum Fate { DELIVER, DROP, HOLD }

    private record Route(NodeId from, NodeId to, RaftMessage message) {}

    private interface Router {
        Fate route(Route r);
    }

    /**
     * Routes captured messages until none is delivered or dropped in a round. Each sender's messages go out in the
     * order sent; a held message keeps its place for a later pump.
     */
    private static void pump(TestCluster c, Router router) {
        for (int round = 0; round < 200; round++) {
            boolean moved = false;
            for (NodeId from : List.of(N1, N2, N3)) {
                TestTransport t = c.transports.get(from);
                List<SentMessage> batch = new ArrayList<>(t.messages());
                t.clear();
                List<SentMessage> held = new ArrayList<>();
                for (SentMessage m : batch) {
                    Fate fate = router.route(new Route(from, m.target(), m.message()));
                    if (fate == Fate.HOLD) {
                        held.add(m);
                    } else {
                        moved = true;
                        if (fate == Fate.DELIVER) {
                            c.nodes.get(m.target()).handleMessage(m.message());
                        }
                    }
                }
                t.messages().addAll(0, held);
            }
            if (!moved) {
                return;
            }
        }
        throw new AssertionError("the cluster did not go quiet");
    }

    private static void heartbeat(TestCluster c, RaftNode leader, Router router) {
        for (int i = 0; i < 51; i++) {
            leader.tick();
        }
        pump(c, router);
    }

    private static void commitEverywhere(TestCluster c, RaftNode leader) {
        assertEquals(ProposalResult.ACCEPTED, leader.propose(CMD).result());
        pump(c, route -> Fate.DELIVER);
        heartbeat(c, leader, route -> Fate.DELIVER);
    }
}
