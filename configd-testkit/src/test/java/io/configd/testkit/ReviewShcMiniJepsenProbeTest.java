package io.configd.testkit;

import io.configd.common.NodeId;
import io.configd.raft.RaftLog;
import io.configd.raft.RaftNode;
import io.configd.store.CommandCodec;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.random.RandomGenerator;
import java.util.random.RandomGeneratorFactory;

/**
 * Review diagnostic for PR #104: replays MiniJepsenSweepTest seed 1 exactly and, after the final heal, prints the
 * leader's per-peer replication state every heartbeat. Not an assertion; the pinned case is
 * {@code StaleRejectionWedgeTest} in configd-consensus-core.
 */
class ReviewShcMiniJepsenProbeTest {

    private static final int N = 5;
    private static final long SEED = Long.getLong("review.seed", 1);
    private static final int HORIZON = 6_000;

    @Test
    void dumpSeed() throws Exception {
        PartitionMatrixTest.Cluster c = new PartitionMatrixTest.Cluster(SEED);
        String ctx = "probe[seed=" + SEED + "]";
        RandomGenerator r = RandomGeneratorFactory.of("L64X128MixRandom")
                .create(AdversarialSchedule.mixSeed(SEED, 77_001));
        c.stepUntilLeader(600, ctx);
        for (int t = 0; t < HORIZON; t++) {
            c.step();
            if (t % 7 == 0) {
                int ldr = c.findLeader();
                if (ldr >= 0) {
                    c.nodes.get(ldr).propose(CommandCodec.encodePut("e/" + (t % 64), ("v" + t).getBytes()));
                }
            }
            if (t % 23 == 0) {
                int roll = r.nextInt(6);
                switch (roll) {
                    case 0, 1 -> {
                        int a = r.nextInt(N), b = r.nextInt(N);
                        if (a != b) {
                            if (r.nextBoolean()) {
                                c.net.isolate(NodeId.of(a), NodeId.of(b));
                            } else {
                                c.net.addPartition(NodeId.of(a), NodeId.of(b));
                            }
                        }
                    }
                    case 2 -> c.net.setDropRate(0.10 + 0.30 * r.nextDouble());
                    case 3 -> {
                        int a = r.nextInt(N), b = r.nextInt(N);
                        if (a != b) {
                            c.net.beginDelaySpike(a, b, 10 + r.nextInt(40));
                        }
                    }
                    case 4 -> {
                        c.net.setDropRate(0.0);
                        c.net.endDelaySpike();
                    }
                    case 5 -> c.net.healAll();
                }
            }
        }
        System.out.println("PROBE end of storm: " + nodes(c));
        c.net.healAll();
        c.net.setDropRate(0.0);
        c.net.endDelaySpike();
        int settle = c.stepUntilLeader(2_000, ctx);
        int ldr = c.findLeader();
        System.out.println("PROBE settle=" + settle + " leader=" + ldr + " " + nodes(c));
        c.nodes.get(ldr).propose(CommandCodec.encodePut("e/final", ("final" + SEED).getBytes()));
        long target = c.maxCommitIndex();
        System.out.println("PROBE target=" + target);
        for (int t = 1; t <= 3_000; t++) {
            c.step();
            if (t <= 400 || t % 250 == 0) {
                int l = c.findLeader();
                if (l >= 0 && (t <= 60 || t % 50 == 0)) {
                    System.out.println("PROBE t=" + t + " leader=" + l + " " + leaderState(c.nodes.get(l)) + " " + nodes(c));
                }
            }
            if (c.allConvergedAtLeast(target)) {
                System.out.println("PROBE converged at t=" + t);
                return;
            }
        }
        System.out.println("PROBE WEDGED: " + nodes(c));
    }

    private static String nodes(PartitionMatrixTest.Cluster c) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < N; i++) {
            RaftNode n = c.nodes.get(i);
            RaftLog log = c.logs.get(i);
            sb.append(" n").append(i).append("{").append(n.role()).append(" t=").append(n.currentTerm())
                    .append(" last=").append(log.lastIndex()).append("/").append(log.lastTerm())
                    .append(" commit=").append(log.commitIndex()).append("}");
        }
        return sb.toString();
    }

    private static String leaderState(RaftNode n) throws Exception {
        return "next=" + field(n, "nextIndex") + " match=" + field(n, "matchIndex")
                + " inflight=" + field(n, "inflightCount") + " stale=" + field(n, "staleRejections");
    }

    private static Object field(RaftNode n, String name) throws Exception {
        Field f;
        try {
            f = RaftNode.class.getDeclaredField(name);
        } catch (NoSuchFieldException e) {
            return "-";
        }
        f.setAccessible(true);
        Object v = f.get(n);
        return v instanceof Map<?, ?> m ? new java.util.TreeMap<>(m) : v;
    }
}
