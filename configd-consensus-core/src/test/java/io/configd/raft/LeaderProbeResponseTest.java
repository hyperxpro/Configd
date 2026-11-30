package io.configd.raft;

import io.configd.common.NodeId;
import io.configd.raft.InstallSnapshotTest.TestCluster;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The leader's handling of AppendEntries responses that arrive after newer information. A rejection carries no
 * probe index on the frozen wire, so the leader must not let several rejections of requests it sent earlier each
 * lower {@code nextIndex}, and a success never lowers {@code matchIndex}. The end-to-end case, a new leader whose
 * duplicate heartbeats to a lagging follower used to end in a snapshot install, is
 * {@code StaleInstallSnapshotTest.rejectedDuplicateProbesNoLongerMakeANewLeaderShipASnapshot}.
 */
class LeaderProbeResponseTest {

    private static final NodeId N1 = NodeId.of(1);
    private static final NodeId N2 = NodeId.of(2);

    private static final byte[] CMD = "x".getBytes(StandardCharsets.UTF_8);

    private static TestCluster levelCluster() {
        TestCluster c = new TestCluster(3);
        c.electLeader(N1);
        for (int i = 0; i < 4; i++) {
            assertEquals(ProposalResult.ACCEPTED, c.nodes.get(N1).propose(CMD).result());
            c.deliverAllMessages(10);
            c.tickLeaderHeartbeatAndDeliver();
        }
        return c;
    }

    private static List<Long> probesToN2(TestCluster c) {
        return c.transports.get(N1).messagesTo(N2, AppendEntriesRequest.class).stream()
                .map(AppendEntriesRequest::prevLogIndex).toList();
    }

    @Test
    void rejectionsNeverMoveNextIndexBelowTheFollowersMatch() {
        TestCluster c = levelCluster();
        RaftNode leader = c.nodes.get(N1);
        long match = c.logs.get(N2).lastIndex();
        assertEquals(c.logs.get(N1).lastIndex(), match, "precondition: n2 holds the leader's whole log");
        c.transports.get(N1).clear();

        for (int i = 0; i < 5; i++) {
            leader.handleMessage(new AppendEntriesResponse(leader.currentTerm(), false, 0, N2));
        }

        List<Long> probes = probesToN2(c);
        assertTrue(probes.stream().allMatch(p -> p >= match),
                "n2 acknowledged " + match + ", so no probe may start below it: " + probes);
    }

    @Test
    void aSuccessForAnOlderProbeDoesNotLowerTheMatch() {
        TestCluster c = levelCluster();
        RaftNode leader = c.nodes.get(N1);
        long match = c.logs.get(N2).lastIndex();
        c.transports.get(N1).clear();

        leader.handleMessage(new AppendEntriesResponse(leader.currentTerm(), true, 1, N2));
        for (int i = 0; i < 51; i++) {
            leader.tick();
        }

        List<Long> probes = probesToN2(c);
        assertTrue(!probes.isEmpty() && probes.stream().allMatch(p -> p >= match),
                "a stale success at 1 must not pull the probes for n2 below " + match + ": " + probes);
    }
}
