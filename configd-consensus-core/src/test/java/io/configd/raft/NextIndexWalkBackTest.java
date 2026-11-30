package io.configd.raft;

import io.configd.common.NodeId;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests leader {@code nextIndex} walk-back in {@code RaftNode.handleAppendEntriesResponse} on a rejected
 * AppendEntries (Raft section 5.3). With {@code ni - 1} mutated to {@code ni} the leader is STUCK: it resends the
 * same too-high {@code prevLogIndex} forever and a behind follower NEVER converges; with the floor removed the
 * probe index goes negative.
 * <p>
 * The follower is genuinely behind: both logs are seeded before the nodes start, the leader with six entries and
 * the follower with two, so the newly elected leader starts {@code nextIndex} past the follower's log. Messages are
 * relayed one round at a time with no heartbeat ticks after the election, so exactly one probe is in flight and
 * every rejection is real. The probes the follower rejects must step back by exactly one index each until it
 * accepts, and the follower must then converge to the leader's log.
 */
class NextIndexWalkBackTest {

    private static final NodeId LEADER = NodeId.of(1);
    private static final NodeId FOLLOWER = NodeId.of(2);

    private static final class Recorder implements RaftTransport {
        final List<RaftMessage> sent = new ArrayList<>();
        @Override public void send(NodeId target, RaftMessage message) { sent.add(message); }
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

    @Test
    void rejectionWalksNextIndexBackOneStepAtATimeUntilTheFollowerConverges() {
        Recorder leaderTx = new Recorder();
        Recorder followerTx = new Recorder();
        RaftLog leaderLog = seeded(6);
        RaftLog followerLog = seeded(2);
        RaftNode leader = new RaftNode(RaftConfig.of(LEADER, Set.of(FOLLOWER)),
                leaderLog, leaderTx, new NoopStateMachine(), new java.util.Random(1));
        RaftNode follower = new RaftNode(RaftConfig.of(FOLLOWER, Set.of(LEADER)),
                followerLog, followerTx, new NoopStateMachine(), new java.util.Random(2));

        List<Long> rejectedProbes = new ArrayList<>();
        List<Long> acceptedProbes = new ArrayList<>();
        for (int i = 0; i < 400 && leader.role() != RaftRole.LEADER; i++) {
            leader.tick();
            relay(leaderTx, follower, followerTx, leader, rejectedProbes, acceptedProbes);
        }
        assertEquals(RaftRole.LEADER, leader.role(), "leader must self-elect with the follower's vote");
        for (int r = 0; r < 30; r++) {
            relay(leaderTx, follower, followerTx, leader, rejectedProbes, acceptedProbes);
        }

        assertEquals(List.of(6L, 5L, 4L, 3L), rejectedProbes,
                "RR-085: each rejection must step the retried prevLogIndex back by exactly one, from the "
                        + "leader's last index before its no-op down to just above the follower's log");
        assertEquals(2L, acceptedProbes.getFirst(), "the follower accepts at its own last index");
        assertEquals(leaderLog.lastIndex(), followerLog.lastIndex(),
                "the follower must converge to the leader's log via the walk-back");
        assertEquals(leaderLog.lastTerm(), followerLog.lastTerm(),
                "the converged follower must match the leader's last term");
        assertTrue(followerLog.lastIndex() > 6, "the leader's no-op reached the follower too");
    }

    /**
     * Delivers the leader's AppendEntries to the follower one by one, recording each probe's prevLogIndex by the
     * follower's answer to it, then delivers everything else.
     */
    private static void relay(Recorder leaderTx, RaftNode follower, Recorder followerTx, RaftNode leader,
                              List<Long> rejected, List<Long> accepted) {
        List<RaftMessage> toFollower = new ArrayList<>(leaderTx.sent);
        leaderTx.sent.clear();
        for (RaftMessage m : toFollower) {
            int before = followerTx.sent.size();
            follower.handleMessage(m);
            if (m instanceof AppendEntriesRequest ae) {
                for (RaftMessage reply : followerTx.sent.subList(before, followerTx.sent.size())) {
                    if (reply instanceof AppendEntriesResponse resp) {
                        (resp.success() ? accepted : rejected).add(ae.prevLogIndex());
                    }
                }
            }
        }
        List<RaftMessage> toLeader = new ArrayList<>(followerTx.sent);
        followerTx.sent.clear();
        for (RaftMessage m : toLeader) {
            leader.handleMessage(m);
        }
    }
}
