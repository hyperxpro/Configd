package io.configd.testkit;

import io.configd.common.NodeId;
import io.configd.common.Storage;
import io.configd.raft.AppendEntriesRequest;
import io.configd.raft.ProposeOutcome;
import io.configd.raft.RaftConfig;
import io.configd.raft.RaftLog;
import io.configd.raft.RaftMessage;
import io.configd.raft.RaftNode;
import io.configd.raft.RaftRole;
import io.configd.raft.RaftTransport;
import io.configd.raft.RequestVoteRequest;
import io.configd.store.CommandCodec;
import io.configd.store.ConfigStateMachine;
import io.configd.store.VersionedConfigStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.random.RandomGeneratorFactory;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Leader stickiness under a follower&harr;leader link fault (the Cloudflare 2020 Raft-partition
 * shape), executed deterministically over {@link AdversarialNetwork}.
 *
 * <p>A follower X whose link to the healthy leader L is faulty (see {@link Cut}) stops hearing L, so
 * its election timer fires and it starts PreVote. Every other follower still hears L and denies. If
 * L itself grants and the grant reaches X, X has a PreVote majority whenever L's vote is the pivotal
 * one (N=3 with one cut follower, N=5 with two), runs a real election at term+1, and deposes a
 * leader that still has a working quorum. These scenarios assert that it never does:
 * <ul>
 *   <li>the leader in place when the fault starts is still LEADER, in the same term, throughout;</li>
 *   <li>no node's term advances (a node that cannot win PreVote never bumps its term);</li>
 *   <li>every write offered to the leader is accepted and commits, with no long commit stall;</li>
 *   <li>the cross-node safety oracles ({@link SimInvariants} plus the throwing in-node checker)
 *       hold, and after the heal every node converges on the leader's commit index.</li>
 * </ul>
 * The QUIET_THEN_STEADY load matters: while writes flow, X's frozen log is behind L's and L denies
 * on the up-to-date check alone, which hides the bug. A config store is idle most of the time, so
 * the fault is first held through a write-free stretch of several election timeouts.
 */
class PreVoteLeaderStickinessTest {

    private static final int SEEDS = Integer.getInteger("configd.prevote.seeds", 6);
    private static final int ELECT_BOUND = 2_000;
    private static final int SETTLE_BOUND = 2_000;
    /** Longer than a max election timeout, so a leader that survives it is past the startup race. */
    private static final int STABLE_MS = 500;
    /** Fault duration: at least 33 maximum (300 ms) election timeouts. */
    private static final int FAULT_MS = 10_000;
    /** Write-free head of the fault window for QUIET_THEN_STEADY: at least 6 election timeouts. */
    private static final int QUIET_MS = 2_000;
    private static final int WRITE_EVERY_MS = 20;
    /** A healthy leader with a live quorum commits within a few RTTs; one max election timeout is slack. */
    private static final int MAX_COMMIT_STALL_MS = 300;
    private static final int DRAIN_MS = 500;
    private static final int CONVERGE_BOUND = 1_500;
    private static final int FULL_INVARIANTS_EVERY = 20;

    /**
     * What goes wrong on the X&harr;L link. Every other link stays intact.
     *
     * <p>The three hard cuts can never depose L through its own PreVote grant: under LEADER_TO_X the
     * grant travels the cut direction, under BOTH L never receives the PreVote, and under X_TO_LEADER
     * X keeps hearing L. They stay as regression shapes. The deposition needs a link that starves X
     * of heartbeats yet still carries L's PreVote reply: heartbeat-only loss (a coalescer per-peer
     * drop) or a lossy gray link.
     */
    enum Cut {
        /** X never hears L; L still hears X. */
        LEADER_TO_X,
        /** L never hears X; X still hears L. */
        X_TO_LEADER,
        /** Both directions: X reaches the other followers but not L - non-transitive (Cloudflare 2020). */
        BOTH,
        /** Empty AppendEntries L-&gt;X are lost; votes and entry-carrying appends still flow. */
        HEARTBEATS_LEADER_TO_X,
        /** Empty AppendEntries are lost in both directions of the X&harr;L link, whoever leads. */
        HEARTBEATS_BOTH,
        /** Both directions of the X&harr;L link drop {@link #LOSSY_DROP_RATE} of all messages. */
        LOSSY_BOTH
    }

    private static final double LOSSY_DROP_RATE = 0.8;

    enum Load { STEADY, QUIET_THEN_STEADY }

    record Scenario(int n, int cutFollowers, Cut cut, Load load) {
        @Override
        public String toString() {
            return "n=" + n + " cutFollowers=" + cutFollowers + " cut=" + cut + " load=" + load;
        }
    }

    static Stream<Scenario> scenarios() {
        List<Scenario> out = new ArrayList<>();
        // N=3 with one cut follower and N=5 with two are the shapes where L's PreVote is pivotal;
        // N=5 with one cut follower is not (X + L is 2 of 5) and is kept as a regression shape.
        int[][] shapes = {{3, 1}, {5, 1}, {5, 2}};
        for (int[] shape : shapes) {
            for (Cut cut : Cut.values()) {
                for (Load load : Load.values()) {
                    out.add(new Scenario(shape[0], shape[1], cut, load));
                }
            }
        }
        return out.stream();
    }

    static final class Cluster implements ClusterView {
        final int n;
        final long seed;
        final List<RaftNode> nodes = new ArrayList<>();
        final List<RaftLog> logs = new ArrayList<>();
        final List<VersionedConfigStore> stores = new ArrayList<>();
        final AdversarialNetwork net;
        final SimInvariants invariants;
        /** Directed (from, to) links whose heartbeats - empty AppendEntries - are dropped. */
        final Set<List<Integer>> heartbeatCuts = new HashSet<>();
        /** PreVote requests sent per node (one per peer per campaign). */
        final int[] preVotesSent;
        long nowMs = 1_700_000_000_000L;
        int ticks;

        Cluster(int n, long seed) {
            this.n = n;
            this.seed = seed;
            this.preVotesSent = new int[n];
            this.net = new AdversarialNetwork(seed, 1, 10);
            this.invariants = new SimInvariants(this, seed);
            RaftNode.InvariantChecker inNode = invariants.throwingNodeChecker();
            for (int i = 0; i < n; i++) {
                NodeId id = NodeId.of(i);
                Set<NodeId> peers = new HashSet<>();
                for (int j = 0; j < n; j++) {
                    if (j != i) {
                        peers.add(NodeId.of(j));
                    }
                }
                RaftLog log = new RaftLog();
                VersionedConfigStore store = new VersionedConfigStore();
                ConfigStateMachine sm = new ConfigStateMachine(store, new SkewedClock(() -> nowMs, 0));
                RaftTransport transport = (target, message) -> {
                    if (message instanceof RequestVoteRequest rv && rv.preVote()) {
                        preVotesSent[id.id()]++;
                    }
                    if (message instanceof AppendEntriesRequest ae && ae.entries().isEmpty()
                            && heartbeatCuts.contains(List.of(id.id(), target.id()))) {
                        return;
                    }
                    net.send(id, target, message, nowMs);
                };
                nodes.add(new RaftNode(RaftConfig.of(id, peers), log, transport, sm,
                        RandomGeneratorFactory.of("L64X128MixRandom").create(AdversarialSchedule.mixSeed(seed, i)),
                        Storage.inMemory(), inNode));
                logs.add(log);
                stores.add(store);
            }
            for (RaftNode node : nodes) {
                node.bindOwnerThread();
            }
            net.setDeliveryHandler((target, message) -> nodes.get(target.id()).handleMessage((RaftMessage) message));
        }

        @Override public int nodeCount() { return n; }
        @Override public RaftNode node(int i) { return nodes.get(i); }
        @Override public RaftLog log(int i) { return logs.get(i); }
        @Override public VersionedConfigStore store(int i) { return stores.get(i); }

        void step() {
            nowMs++;
            ticks++;
            net.deliverDue(nowMs);
            for (RaftNode node : nodes) {
                node.tick();
            }
            assertSingleLeaderPerTerm();
            if (ticks % FULL_INVARIANTS_EVERY == 0) {
                invariants.checkAll();
            }
        }

        /** Cheap per-tick split-brain check; the full O(log) oracle runs every few ticks. */
        private void assertSingleLeaderPerTerm() {
            Map<Long, Integer> leaderByTerm = new HashMap<>();
            for (int i = 0; i < n; i++) {
                RaftNode node = nodes.get(i);
                if (node.role() == RaftRole.LEADER) {
                    Integer prior = leaderByTerm.put(node.currentTerm(), i);
                    assertNull(prior, "seed " + seed + ": two leaders in term " + node.currentTerm()
                            + " (nodes " + prior + " and " + i + ")");
                }
            }
        }

        int findLeader() {
            int found = -1;
            long bestTerm = -1;
            for (int i = 0; i < n; i++) {
                RaftNode node = nodes.get(i);
                if (node.role() == RaftRole.LEADER && node.currentTerm() > bestTerm) {
                    found = i;
                    bestTerm = node.currentTerm();
                }
            }
            return found;
        }

        long maxTerm() {
            long max = 0;
            for (RaftNode node : nodes) {
                max = Math.max(max, node.currentTerm());
            }
            return max;
        }

        boolean allMatch(long lastIndex, long commitIndex) {
            for (RaftLog log : logs) {
                if (log.lastIndex() != lastIndex || log.commitIndex() < commitIndex) {
                    return false;
                }
            }
            return true;
        }

        boolean allCommittedAtLeast(long commitIndex) {
            for (RaftLog log : logs) {
                if (log.commitIndex() < commitIndex) {
                    return false;
                }
            }
            return true;
        }

        /**
         * Elects a leader and waits until it has held the same term for {@link #STABLE_MS} and every
         * node holds exactly its committed log. The first election can race (a term-1 leader replaced
         * at term 2 by a peer whose PreVote was already in flight), so the first leader seen is not
         * necessarily the one the fault is applied against.
         */
        int bootstrap() {
            int leader = -1;
            long term = -1;
            int stableFor = 0;
            for (int t = 0; t < ELECT_BOUND + SETTLE_BOUND; t++) {
                step();
                int now = findLeader();
                long nowTerm = now >= 0 ? nodes.get(now).currentTerm() : -1;
                if (now >= 0 && now == leader && nowTerm == term) {
                    stableFor++;
                } else {
                    leader = now;
                    term = nowTerm;
                    stableFor = 0;
                }
                if (leader >= 0 && stableFor >= STABLE_MS) {
                    RaftLog l = logs.get(leader);
                    if (l.commitIndex() >= 1 && l.commitIndex() == l.lastIndex()
                            && allMatch(l.lastIndex(), l.commitIndex())) {
                        return leader;
                    }
                }
            }
            throw new AssertionError("seed " + seed + ": no stable, fully replicated leader within "
                    + (ELECT_BOUND + SETTLE_BOUND) + " ticks");
        }

        void cut(int leader, int x, Cut cut) {
            NodeId l = NodeId.of(leader);
            NodeId f = NodeId.of(x);
            switch (cut) {
                case LEADER_TO_X -> net.addPartition(l, f);
                case X_TO_LEADER -> net.addPartition(f, l);
                case BOTH -> net.isolate(l, f);
                case HEARTBEATS_LEADER_TO_X -> heartbeatCuts.add(List.of(leader, x));
                case HEARTBEATS_BOTH -> {
                    heartbeatCuts.add(List.of(leader, x));
                    heartbeatCuts.add(List.of(x, leader));
                }
                case LOSSY_BOTH -> {
                    net.setLinkDropRate(l, f, LOSSY_DROP_RATE);
                    net.setLinkDropRate(f, l, LOSSY_DROP_RATE);
                }
            }
        }

        void healAll() {
            net.healAll();
            heartbeatCuts.clear();
        }
    }

    /** Followers to cut, chosen deterministically per seed from the non-leaders. */
    private static List<Integer> cutFollowers(int n, int leader, int count, long seed) {
        List<Integer> followers = new ArrayList<>();
        for (int i = 1; i < n; i++) {
            followers.add((leader + i) % n);
        }
        int rotate = (int) (seed % followers.size());
        List<Integer> out = new ArrayList<>();
        for (int k = 0; k < count; k++) {
            out.add(followers.get((rotate + k) % followers.size()));
        }
        return out;
    }

    /** One seed's outcome: what broke (empty when every assertion held) plus the measurements. */
    record RunResult(List<String> broken, String stats, int maxCommitStallMs, long termInflation,
                     int cutFollowerPreVotes) {}

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void healthyLeaderIsNeverDeposedByACutFollower(Scenario s) {
        List<String> failures = new ArrayList<>();
        int worstStall = 0;
        long worstTermInflation = 0;
        int preVotes = 0;
        for (long seed = 0; seed < SEEDS; seed++) {
            RunResult r = runOnce(s, seed);
            if (!r.broken().isEmpty()) {
                failures.add(r.broken() + " " + r.stats());
            }
            worstStall = Math.max(worstStall, r.maxCommitStallMs());
            worstTermInflation = Math.max(worstTermInflation, r.termInflation());
            preVotes += r.cutFollowerPreVotes();
        }
        System.out.println("PREVOTE-STICKINESS: " + s + " seeds=" + SEEDS + " failedSeeds=" + failures.size()
                + " worstTermInflation=" + worstTermInflation + " worstCommitStallMs=" + worstStall
                + " cutFollowerPreVotes=" + preVotes);
        assertTrue(failures.isEmpty(), s + ": " + failures.size() + "/" + SEEDS + " seeds failed:\n  "
                + String.join("\n  ", failures));
        if (s.cut() != Cut.X_TO_LEADER && s.load() == Load.QUIET_THEN_STEADY) {
            assertTrue(preVotes > 0, s + ": vacuous - the fault never starved a cut follower into PreVote");
        }
    }

    /** Runs one seed and reports every assertion that failed rather than stopping at the first. */
    private static RunResult runOnce(Scenario s, long seed) {
        Cluster c = new Cluster(s.n(), seed);
        int leader = c.bootstrap();
        RaftNode l = c.nodes.get(leader);
        long term0 = l.currentTerm();
        List<Integer> xs = cutFollowers(s.n(), leader, s.cutFollowers(), seed);
        int preVotesBefore = 0;
        for (int x : xs) {
            c.cut(leader, x, s.cut());
            preVotesBefore += c.preVotesSent[x];
        }

        int ticksNotLeader = 0;
        int firstDeposedAt = -1;
        int leaderChanges = 0;
        int prevLeader = leader;
        Set<Integer> leadersSeen = new TreeSet<>();
        int offered = 0;
        int accepted = 0;
        long lastAcceptedIndex = 0;
        long lastCommit = c.logs.get(leader).commitIndex();
        int lastCommitAdvanceAt = -1;
        int maxCommitStall = 0;

        for (int t = 0; t < FAULT_MS; t++) {
            boolean writing = s.load() == Load.STEADY || t >= QUIET_MS;
            if (writing && t % WRITE_EVERY_MS == 0) {
                offered++;
                int current = c.findLeader();
                if (current >= 0) {
                    ProposeOutcome po = c.nodes.get(current)
                            .propose(CommandCodec.encodePut("k/" + (t % 7), ("v" + t).getBytes()));
                    if (po.accepted() && current == leader) {
                        accepted++;
                        lastAcceptedIndex = po.index();
                    }
                }
                if (lastCommitAdvanceAt < 0) {
                    lastCommitAdvanceAt = t;
                }
            }
            c.step();

            if (l.role() != RaftRole.LEADER || l.currentTerm() != term0) {
                ticksNotLeader++;
                if (firstDeposedAt < 0) {
                    firstDeposedAt = t;
                }
            }
            int now = c.findLeader();
            if (now >= 0) {
                leadersSeen.add(now);
                if (now != prevLeader) {
                    leaderChanges++;
                    prevLeader = now;
                }
            }
            long commit = c.logs.get(leader).commitIndex();
            if (commit > lastCommit) {
                lastCommit = commit;
                lastCommitAdvanceAt = t;
            } else if (lastCommitAdvanceAt >= 0 && lastAcceptedIndex > commit) {
                maxCommitStall = Math.max(maxCommitStall, t - lastCommitAdvanceAt);
            }
        }
        long termInflation = c.maxTerm() - term0;
        int cutFollowerPreVotes = -preVotesBefore;
        for (int x : xs) {
            cutFollowerPreVotes += c.preVotesSent[x];
        }

        for (int t = 0; t < DRAIN_MS && c.logs.get(leader).commitIndex() < lastAcceptedIndex; t++) {
            c.step();
        }
        long leaderCommit = c.logs.get(leader).commitIndex();

        c.healAll();
        int converged = -1;
        long target = c.logs.get(c.findLeader() >= 0 ? c.findLeader() : leader).commitIndex();
        for (int t = 1; t <= CONVERGE_BOUND; t++) {
            c.step();
            if (c.allCommittedAtLeast(target)) {
                converged = t;
                break;
            }
        }
        c.invariants.checkAll();

        String stats = "seed=" + seed + " leader=" + leader + " cut=" + xs + " term0=" + term0
                + " firstDeposedAtMs=" + firstDeposedAt + " ticksNotLeader=" + ticksNotLeader
                + " leaderChanges=" + leaderChanges + " leadersSeen=" + leadersSeen
                + " termInflation=" + termInflation + " offered=" + offered + " accepted=" + accepted
                + " leaderCommit=" + leaderCommit + "/" + lastAcceptedIndex
                + " maxCommitStallMs=" + maxCommitStall + " cutFollowerPreVotes=" + cutFollowerPreVotes
                + " convergedAfterHealMs=" + converged;
        List<String> broken = new ArrayList<>();
        if (ticksNotLeader > 0 || leaderChanges > 0) {
            broken.add("healthy leader deposed");
        }
        if (termInflation > 0) {
            broken.add("term inflated");
        }
        if (accepted != offered || leaderCommit < lastAcceptedIndex) {
            broken.add("writes did not all commit on the leader");
        }
        if (maxCommitStall > MAX_COMMIT_STALL_MS) {
            broken.add("commit stalled");
        }
        if (converged < 0) {
            broken.add("no convergence after heal");
        }
        return new RunResult(broken, stats, maxCommitStall, termInflation, cutFollowerPreVotes);
    }

    /**
     * Leadership transfer is TimeoutNow-driven and bypasses PreVote, so leader stickiness must not
     * block it: with the X&harr;L link cut both ways, the leader hands off to the healthy follower,
     * and the new leader commits.
     */
    @Test
    void leadershipTransferToHealthyFollowerStillSucceedsUnderTheCut() {
        for (long seed = 0; seed < SEEDS; seed++) {
            Cluster c = new Cluster(3, seed);
            int leader = c.bootstrap();
            int x = cutFollowers(3, leader, 1, seed).getFirst();
            int y = 3 - leader - x;
            c.cut(leader, x, Cut.BOTH);
            for (int t = 0; t < 1_000; t++) {
                c.step();
            }
            assertEquals(leader, c.findLeader(), "seed " + seed + ": precondition - leader held under the cut");
            assertTrue(c.nodes.get(leader).transferLeadership(NodeId.of(y)),
                    "seed " + seed + ": transfer to an up-to-date voter must be accepted");
            int moved = -1;
            for (int t = 1; t <= 1_000; t++) {
                c.step();
                if (c.findLeader() == y) {
                    moved = t;
                    break;
                }
            }
            assertTrue(moved > 0, "seed " + seed + ": leadership did not move to " + y);
            ProposeOutcome po = c.nodes.get(y).propose(CommandCodec.encodePut("k/after", "v".getBytes()));
            assertTrue(po.accepted(), "seed " + seed + ": new leader must accept writes");
            for (int t = 0; t < 500 && c.logs.get(y).commitIndex() < po.index(); t++) {
                c.step();
            }
            assertTrue(c.logs.get(y).commitIndex() >= po.index(), "seed " + seed + ": new leader must commit");
            c.invariants.checkAll();
        }
    }

    /**
     * A leader that genuinely lost its quorum must still step down via CheckQuorum and be replaced,
     * even though PreVote stickiness makes a leader deny PreVote. Here L can receive from X but
     * cannot reach it, and Y cannot reach L: no follower's ack reaches L, so CheckQuorum must
     * demote it, after which X and Y elect a replacement that commits.
     */
    @Test
    void leaderThatLostQuorumStillStepsDownAndIsReplaced() {
        for (long seed = 0; seed < SEEDS; seed++) {
            Cluster c = new Cluster(3, seed);
            int leader = c.bootstrap();
            int x = cutFollowers(3, leader, 1, seed).getFirst();
            int y = 3 - leader - x;
            c.net.addPartition(NodeId.of(leader), NodeId.of(x));
            c.net.addPartition(NodeId.of(y), NodeId.of(leader));
            RaftNode l = c.nodes.get(leader);
            int steppedDown = -1;
            for (int t = 1; t <= 1_000; t++) {
                c.step();
                if (l.role() != RaftRole.LEADER) {
                    steppedDown = t;
                    break;
                }
            }
            assertTrue(steppedDown > 0, "seed " + seed + ": quorum-less leader never stepped down");
            int replaced = -1;
            for (int t = 1; t <= 3_000; t++) {
                c.step();
                int now = c.findLeader();
                if (now >= 0 && now != leader) {
                    replaced = t;
                    break;
                }
            }
            assertTrue(replaced > 0, "seed " + seed + ": no replacement leader after step-down");
            int newLeader = c.findLeader();
            ProposeOutcome po = c.nodes.get(newLeader).propose(CommandCodec.encodePut("k/new", "v".getBytes()));
            assertTrue(po.accepted(), "seed " + seed + ": replacement leader must accept writes");
            for (int t = 0; t < 1_000 && c.logs.get(newLeader).commitIndex() < po.index(); t++) {
                c.step();
            }
            assertTrue(c.logs.get(newLeader).commitIndex() >= po.index(),
                    "seed " + seed + ": replacement leader must commit");
            c.invariants.checkAll();
        }
    }
}
