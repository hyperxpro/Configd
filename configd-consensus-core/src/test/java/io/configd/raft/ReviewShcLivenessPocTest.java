package io.configd.raft;

import io.configd.common.NodeId;
import io.configd.raft.InstallSnapshotTest.TestCluster;
import io.configd.raft.InstallSnapshotTest.TestTransport;
import io.configd.raft.InstallSnapshotTest.TestTransport.SentMessage;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Review PoCs for PR #104 (fix/state-hash-convergence), commit 7df214b. Every test drives RaftNode directly with
 * an in-order transport; the only fault injected is message loss, which the Netty transport produces on a
 * reconnect, on a peer restart and on outbound-queue overflow (drop-oldest). Each test asserts the behaviour a
 * correct leader must have; each passes on 985dd04 and fails on c1ca082.
 */
class ReviewShcLivenessPocTest {

    private static final NodeId N1 = NodeId.of(1);
    private static final NodeId N2 = NodeId.of(2);
    private static final NodeId N3 = NodeId.of(3);

    private static final byte[] CMD = "x".getBytes(StandardCharsets.UTF_8);

    /**
     * F1. The {@code nextIndex >= matchIndex + 1} floor assumes the follower still holds the entry at matchIndex.
     * It does not once it has compacted past it. Here n2's replies to the leader are lost for a while (its outbound
     * link is down; the leader's link to n2 works), so n2 appends, learns the commit index and applies, while the
     * leader's matchIndex for n2 stays put. n2 then compacts at its applied index, as maybeCompact does at the
     * threshold. From then on n2 rejects every probe at prevLogIndex = match (termAt is -1 below its snapshot),
     * the leader may not step below match + 1, and n2 is never replicated to again in this term. On 985dd04 the
     * leader walks below match and n2 recovers.
     */
    @Test
    void aFollowerThatCompactedPastTheLeadersMatchIsReplicatedToAgain() {
        TestCluster c = new TestCluster(3);
        RaftNode n1 = c.nodes.get(N1);
        RaftNode n2 = c.nodes.get(N2);
        RaftLog log1 = c.logs.get(N1);
        RaftLog log2 = c.logs.get(N2);

        c.electLeader(N1);
        assertEquals(RaftRole.LEADER, n1.role());
        for (int i = 0; i < 3; i++) {
            commit(c, n1, r -> Fate.DELIVER);
        }
        long match = n1.matchIndexForTest(N2);
        assertEquals(log1.lastIndex(), match, "precondition: n2 acknowledged the whole log");

        // n2 -> n1 is lost; n1 -> n2 and everything with n3 works.
        Router lossy = r -> r.from().equals(N2) && r.to().equals(N1) ? Fate.DROP : Fate.DELIVER;
        for (int i = 0; i < 3; i++) {
            commit(c, n1, lossy);
        }
        assertEquals(match, n1.matchIndexForTest(N2), "precondition: the leader never heard n2's acks");
        assertTrue(log2.lastApplied() > match, "precondition: n2 applied past the leader's match for it");

        // n2 compacts at its applied index (what maybeCompact does once past the threshold).
        assertTrue(n2.triggerSnapshot());
        assertTrue(log2.snapshotIndex() > match, "precondition: n2 compacted past the leader's match");

        // The link heals and stays healthy. A correct leader re-finds n2 within a few heartbeats.
        for (int beat = 0; beat < 20; beat++) {
            heartbeat(c, n1, r -> Fate.DELIVER);
        }
        commit(c, n1, r -> Fate.DELIVER);

        assertEquals(log1.lastIndex(), log2.lastIndex(),
                "n2 must receive the leader's new entries after the link heals; leader matchIndex for n2 = "
                        + n1.matchIndexForTest(N2) + ", n2 snapshotIndex = " + log2.snapshotIndex());
        assertTrue(n1.matchIndexForTest(N2) >= log2.snapshotIndex(),
                "the leader's matchIndex for n2 must catch up: " + n1.matchIndexForTest(N2));
    }

    /**
     * F1, consequence. Same set-up in a 3-node group whose third voter is down: the stuck follower is the only
     * other voter, so after the link heals the leader can commit nothing for the rest of the term, although
     * both nodes are up and connected and CheckQuorum keeps the leader in place (n2 answers every probe).
     */
    @Test
    void aCompactedFollowerDoesNotStallCommitWhenItIsNeededForQuorum() {
        TestCluster c = new TestCluster(3);
        RaftNode n1 = c.nodes.get(N1);
        RaftNode n2 = c.nodes.get(N2);
        RaftLog log1 = c.logs.get(N1);
        RaftLog log2 = c.logs.get(N2);

        c.electLeader(N1);
        for (int i = 0; i < 3; i++) {
            commit(c, n1, r -> Fate.DELIVER);
        }
        long match = n1.matchIndexForTest(N2);
        Router lossy = r -> r.from().equals(N2) && r.to().equals(N1) ? Fate.DROP : Fate.DELIVER;
        for (int i = 0; i < 3; i++) {
            commit(c, n1, lossy);
        }
        assertTrue(n2.triggerSnapshot());
        assertTrue(log2.snapshotIndex() > match);

        // n3 goes down; n2's link heals.
        Router n3Down = r -> r.to().equals(N3) || r.from().equals(N3) ? Fate.DROP : Fate.DELIVER;
        assertEquals(ProposalResult.ACCEPTED, n1.propose(CMD).result());
        long target = log1.lastIndex();
        for (int beat = 0; beat < 40 && log1.commitIndex() < target; beat++) {
            heartbeat(c, n1, n3Down);
        }
        assertEquals(RaftRole.LEADER, n1.role(), "CheckQuorum keeps n1: n2 answers every probe");
        assertTrue(log1.commitIndex() >= target,
                "with n1 and n2 up and connected, the write at " + target + " must commit; commitIndex = "
                        + log1.commitIndex() + ", leader matchIndex for n2 = " + n1.matchIndexForTest(N2));
    }

    /**
     * F2. One lost AppendEntries leaves a phantom in {@code inflightCount} for the rest of the term (the window
     * decay fires only for a peer that is both at the cap and silent, and a probed follower is never silent).
     * Every step-back copies that phantom into {@code staleRejections}, so the real answer to every new probe is
     * swallowed and nothing is resent until the next heartbeat: the walk-back advances one index per heartbeat
     * instead of one per round trip. In a two-voter group that is also how long the new leader's no-op, and
     * every write behind it, waits to commit. Here the follower is 38 entries behind and one frame is lost.
     */
    @Test
    void oneLostAppendEntriesDoesNotTurnTheWalkBackIntoOneStepPerHeartbeat() {
        int beats = heartbeatsUntilTheNewLeaderCommits(1, 100);
        assertTrue(beats <= 3,
                "after one lost frame the leader must still walk back at round-trip speed, not one index per "
                        + "heartbeat: the leader took " + beats + " heartbeats (" + beats * 50 + " ticks) to commit");
    }

    /**
     * F2 pinned to the MiniJepsenSweepTest seed-1 failure on c1ca082. There the leader n1 (term 8) held
     * inflightCount 6 toward n0 for the whole 3000-tick convergence window, and staleRejections cycled 5..1, so
     * each walk-back step for n0 cost six rejections and only one of them was answered without a heartbeat:
     * n0's nextIndex moved 484 to 474 in 3000 ticks with 27 steps to go, and n4 (one phantom) moved 494 to 435
     * with 189 to go. Here the six phantoms are the new leader's first probe and the AppendEntries its first five
     * proposals broadcast, all lost; then the link is perfect. The follower is 38 entries behind, and the budget
     * is the sweep's own 3000 ticks (60 heartbeats). 985dd04 commits on the first heartbeat.
     */
    @Test
    void sixLostAppendEntriesDoNotStallANewLeaderBeyondTheMiniJepsenConvergenceBudget() {
        int beats = heartbeatsUntilTheNewLeaderCommits(6, 300);
        assertTrue(beats <= 60,
                "with six frames lost and a perfect link afterwards, the 2-voter group must commit within the "
                        + "MiniJepsen budget of 3000 ticks; it took " + beats + " heartbeats (" + beats * 50
                        + " ticks)");
    }

    /**
     * Two voters, the leader 40 entries at term 1 and the follower 2. After the election the leader's first probe
     * and the AppendEntries of {@code lost - 1} proposals are lost; then every message is delivered in order.
     * Returns the heartbeats until the leader commits its whole log, which needs the follower.
     */
    private static int heartbeatsUntilTheNewLeaderCommits(int lost, int maxBeats) {
        Recorder leaderTx = new Recorder();
        Recorder followerTx = new Recorder();
        RaftLog leaderLog = seeded(40);
        RaftLog followerLog = seeded(2);
        RaftNode leader = new RaftNode(RaftConfig.of(N1, Set.of(N2)),
                leaderLog, leaderTx, new NoopStateMachine(), new java.util.Random(1));
        RaftNode follower = new RaftNode(RaftConfig.of(N2, Set.of(N1)),
                followerLog, followerTx, new NoopStateMachine(), new java.util.Random(2));

        // Elect the leader, stopping the moment it wins so its first probe is still unsent on the wire.
        for (int i = 0; i < 400 && leader.role() != RaftRole.LEADER; i++) {
            leader.tick();
            List<RaftMessage> toFollower = new ArrayList<>(leaderTx.sent);
            leaderTx.sent.clear();
            toFollower.forEach(follower::handleMessage);
            List<RaftMessage> toLeader = new ArrayList<>(followerTx.sent);
            followerTx.sent.clear();
            for (RaftMessage m : toLeader) {
                leader.handleMessage(m);
                if (leader.role() == RaftRole.LEADER) {
                    break;
                }
            }
        }
        assertEquals(RaftRole.LEADER, leader.role());
        assertEquals(41, leaderLog.lastIndex(), "precondition: the new leader's no-op follows the 40 seeded entries");
        for (int i = 1; i < lost; i++) {
            assertEquals(ProposalResult.ACCEPTED, leader.propose(CMD).result());
        }
        long target = leaderLog.lastIndex();

        // Those frames are lost (a reconnect, a restarting follower, or outbound-queue drop-oldest).
        int dropped = 0;
        while (leaderTx.dropFirstAppendEntries()) {
            dropped++;
        }
        assertEquals(lost, dropped, "precondition: exactly " + lost + " AppendEntries were lost");
        assertEquals(lost, leader.inflightCountForTest(N2), "precondition: each lost frame is a phantom in flight");

        int heartbeatTicks = leader.heartbeatTimeoutTicksForTest();
        assertEquals(50, heartbeatTicks);
        int beats = 0;
        while (leaderLog.commitIndex() < target && beats < maxBeats) {
            for (int t = 0; t < heartbeatTicks; t++) {
                leader.tick();
            }
            beats++;
            relayUntilQuiet(leaderTx, follower, followerTx, leader);
        }
        return beats;
    }

    // ---------------------------------------------------------------------------------------------------------

    private enum Fate { DELIVER, DROP }

    private record Route(NodeId from, NodeId to, RaftMessage message) {}

    private interface Router {
        Fate route(Route r);
    }

    /** Delivers every captured message, each sender's in the order sent, until the cluster is quiet. */
    private static void pump(TestCluster c, Router router) {
        for (int round = 0; round < 500; round++) {
            boolean moved = false;
            for (NodeId from : List.of(N1, N2, N3)) {
                TestTransport t = c.transports.get(from);
                List<SentMessage> batch = new ArrayList<>(t.messages());
                t.clear();
                for (SentMessage m : batch) {
                    moved = true;
                    if (router.route(new Route(from, m.target(), m.message())) == Fate.DELIVER) {
                        c.nodes.get(m.target()).handleMessage(m.message());
                    }
                }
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

    private static void commit(TestCluster c, RaftNode leader, Router router) {
        assertEquals(ProposalResult.ACCEPTED, leader.propose(CMD).result());
        pump(c, router);
        heartbeat(c, leader, router);
    }

    private static final class Recorder implements RaftTransport {
        final List<RaftMessage> sent = new ArrayList<>();

        @Override
        public void send(NodeId target, RaftMessage message) {
            sent.add(message);
        }

        boolean dropFirstAppendEntries() {
            for (int i = 0; i < sent.size(); i++) {
                if (sent.get(i) instanceof AppendEntriesRequest) {
                    sent.remove(i);
                    return true;
                }
            }
            return false;
        }
    }

    private static final class NoopStateMachine implements StateMachine {
        @Override public long apply(long index, long term, byte[] command) { return StateMachine.NON_MUTATING; }
        @Override public byte[] snapshot() { return new byte[0]; }
        @Override public void restoreSnapshot(byte[] s) { }
    }

    private static RaftLog seeded(int entries) {
        RaftLog log = new RaftLog();
        for (int i = 1; i <= entries; i++) {
            log.append(new LogEntry(i, 1, new byte[]{(byte) (100 + i)}));
        }
        return log;
    }

    private static void relayUntilQuiet(Recorder leaderTx, RaftNode follower, Recorder followerTx, RaftNode leader) {
        for (int round = 0; round < 1000 && (!leaderTx.sent.isEmpty() || !followerTx.sent.isEmpty()); round++) {
            List<RaftMessage> toFollower = new ArrayList<>(leaderTx.sent);
            leaderTx.sent.clear();
            for (RaftMessage m : toFollower) {
                follower.handleMessage(m);
            }
            List<RaftMessage> toLeader = new ArrayList<>(followerTx.sent);
            followerTx.sent.clear();
            for (RaftMessage m : toLeader) {
                leader.handleMessage(m);
            }
        }
    }
}
