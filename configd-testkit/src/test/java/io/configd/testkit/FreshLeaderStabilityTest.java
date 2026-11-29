package io.configd.testkit;

import io.configd.common.NodeId;
import io.configd.raft.RaftConfig;
import io.configd.raft.RaftRole;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A freshly elected leader on a healthy network is not deposed by a stale PreVote round.
 *
 * <p>The nightly failure (seed 602675466188, five nodes): a follower's timer fired and it sent
 * PreVote for term T+1; before the grants returned it voted in another candidate's real T+1
 * election. The round stayed open, the late grants made a quorum, and the follower started an
 * election at T+2 that nobody had approved, deposing the leader it had just voted for. That
 * happened twice in the seed, and a stable leader took 821 ticks instead of about 290.
 */
@Timeout(300) // CI hygiene on the 2-vCPU box: fail loudly rather than hang the nightly
class FreshLeaderStabilityTest {

    private static final long NIGHTLY_SEED = 602675466188L;
    private static final int STABLE_TICKS = 120; // ClusterHarness.awaitStableLeader's window
    private static final int MAX_LATENCY_TICKS = 10; // RaftSimulation's network: 1-10 ms at 1 tick per ms
    private static final RaftConfig DEFAULTS = RaftConfig.of(NodeId.of(0), Set.of(NodeId.of(1)));

    /**
     * One uncontested election: the first timer fires within the maximum timeout, then a PreVote and
     * a RequestVote round trip, then the stability window.
     */
    private static final int ONE_ELECTION_BUDGET =
            DEFAULTS.electionTimeoutMaxTicks() + 4 * MAX_LATENCY_TICKS + STABLE_TICKS;

    @Test
    void nightlySeedElectsItsFirstLeaderAndKeepsIt() {
        ConsistencyPropertyTests.ClusterHarness cluster =
                new ConsistencyPropertyTests.ClusterHarness(NIGHTLY_SEED, 5);
        int leader = cluster.electLeader(ONE_ELECTION_BUDGET);
        assertTrue(leader >= 0, "no stable leader within " + ONE_ELECTION_BUDGET + " ticks");
        assertEquals(1, cluster.node(leader).currentTerm(), "the term-1 leader must not have been deposed");
        for (int i = 0; i < cluster.nodeCount(); i++) {
            assertEquals(1, cluster.node(i).currentTerm(), "node " + i + " left term 1");
        }
    }

    /**
     * Once a leader exists on a fault-free network, no node's term ever moves past the leader's: every
     * follower hears the leader's first heartbeat within one network delay, far inside the minimum
     * election timeout, so no node can legitimately start another election.
     */
    @Test
    void noTermPassesTheFirstLeadersOnAHealthyNetwork() {
        int seeds = Integer.getInteger("configd.freshLeader.seeds", 300);
        for (int nodes : new int[] {3, 5}) {
            Random master = new Random(20261129L + nodes);
            int elected = 0;
            for (int s = 0; s < seeds; s++) {
                long seed = master.nextLong();
                ConsistencyPropertyTests.ClusterHarness cluster =
                        new ConsistencyPropertyTests.ClusterHarness(seed, nodes);
                long leaderTerm = -1;
                int leader = -1;
                for (int t = 1; t <= 1_500; t++) {
                    cluster.tick();
                    if (leaderTerm < 0) {
                        leader = cluster.findLeader();
                        if (leader >= 0) {
                            leaderTerm = cluster.node(leader).currentTerm();
                            elected++;
                        }
                        continue;
                    }
                    for (int i = 0; i < nodes; i++) {
                        assertTrue(cluster.node(i).currentTerm() <= leaderTerm,
                                "nodes=" + nodes + " seed=" + seed + " tick=" + t + ": node " + i
                                        + " reached term " + cluster.node(i).currentTerm()
                                        + " past leader " + leader + "'s term " + leaderTerm);
                    }
                    assertEquals(RaftRole.LEADER, cluster.node(leader).role(),
                            "nodes=" + nodes + " seed=" + seed + " tick=" + t + ": leader " + leader + " deposed");
                }
                assertTrue(leaderTerm > 0, "nodes=" + nodes + " seed=" + seed + ": no leader in 1500 ticks");
            }
            assertEquals(seeds, elected);
        }
    }
}
