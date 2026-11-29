package io.configd.testkit;

import org.junit.jupiter.api.Test;

import java.util.EnumMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Per-seed re-run and diagnosis for the inflight-window-leak stall class.
 * <p>
 * A 10k-seed adversarial sweep recorded 7 liveness stalls (no leader ever elected):
 * seeds 452, 869, 4740, 5100, 5159, 5500, 8319 - characterized as expected
 * never-healed-schedule artifacts (a sustained drop window and/or partitions never healed
 * before end-of-run, so the cluster correctly makes no progress; 0 safety violations).
 * The per-peer inflight-window leak was a candidate root-cause component for this
 * family. This test re-runs all 7 seeds against the inflight-window-leak-fixed kernel and
 * gives each its own diagnosis.
 * <p>
 * The discriminating question for each seed: is the stall a never-healed-schedule artifact
 * (the network is still faulted at end-of-run - benign, no recovery was ever possible) or a
 * recoverable-but-stuck bug (the network healed but no leader emerged - a real liveness
 * defect)? This test reads the authoritative end-of-run network state to answer it per seed.
 * <p>
 * Seeds 869 and 5100 no longer stall. In each pre-fix run a node's PreVote round outlived a term
 * change, and late grants completed it into an election one term beyond the one they approved.
 * In 869, node 4 (a term-1 candidate with a round open for term 2) voted for node 2 at term 2 at
 * tick 555, and a delayed grant at tick 618 sent it to term 3 against the candidate it had voted
 * for. In 5100, node 1 (a round open at term 0) stepped to term 1 on a higher-term grant at tick 276,
 * and the next grant at tick 282 sent it to term 2. A node now abandons its round when it changes
 * term, so neither election happens, and both seeds elect a leader despite their open drop window.
 * Each run is identical to its pre-fix run up to that tick. 5159 also hit the defect, at tick 1002,
 * but stalls with the fix as well. 452, 4740, 5500 and 8319 run identically before and after it.
 */
class Rr095StallSeedDiagnosisTest {

    private static final int NODES = 5;
    private static final int TICKS = 1_500;
    private static final long[] STALL_SEEDS = {452, 4740, 5159, 5500, 8319};
    private static final long[] STALE_PREVOTE_SEEDS = {869, 5100};

    @Test
    void everyRr095StallSeedIsANeverHealedArtifactNotARecoverableStuckBug() {
        for (long seed : STALL_SEEDS) {
            AdversarialSim sim = new AdversarialSim(seed, NODES, TICKS);
            sim.run(); // throws on any safety violation (none expected)

            boolean leaderElected = sim.activity().leaderElected();
            double endDropRate = sim.network().dropRateForTest();
            int endPartitions = sim.network().activePartitionsForTest();

            Map<AdversarialSchedule.FaultKind, Integer> counts =
                    new EnumMap<>(AdversarialSchedule.FaultKind.class);
            for (AdversarialSchedule.Event e : sim.schedule().events()) {
                counts.merge(e.kind(), 1, Integer::sum);
            }
            int dropBegins = counts.getOrDefault(AdversarialSchedule.FaultKind.DROP_WINDOW_BEGIN, 0);
            int dropEnds = counts.getOrDefault(AdversarialSchedule.FaultKind.DROP_WINDOW_END, 0);
            int unpairedDropWindows = dropBegins - dropEnds;

            boolean networkUnhealedAtEnd = endDropRate > 0.0 || endPartitions > 0;

            System.out.printf(
                    "[RR-095 seed=%d] leaderElected=%b | endDropRate=%.3f endPartitions=%d "
                            + "| dropWindows=%d(unpaired=%d) partAdds=%d partRemoves=%d heals=%d "
                            + "=> %s%n",
                    seed, leaderElected, endDropRate, endPartitions, dropBegins,
                    unpairedDropWindows,
                    counts.getOrDefault(AdversarialSchedule.FaultKind.PARTITION_ADD, 0),
                    counts.getOrDefault(AdversarialSchedule.FaultKind.PARTITION_REMOVE, 0),
                    counts.getOrDefault(AdversarialSchedule.FaultKind.HEAL_ALL, 0),
                    networkUnhealedAtEnd ? "NEVER-HEALED ARTIFACT (benign)"
                            : "HEALED-BUT-STUCK (would be a real liveness bug!)");

            assertFalse(leaderElected,
                    "seed " + seed + " was a registered RR-095 stall; post-RR-103-fix it must"
                            + " still stall (RR-103 is a leader-side window leak, a different"
                            + " mechanism from no-leader-elected) — if it now elects, the causal"
                            + " link must be recorded, not silently absorbed");

            assertTrue(networkUnhealedAtEnd,
                    "seed " + seed + " stalls with a HEALED network (dropRate=" + endDropRate
                            + ", partitions=" + endPartitions + ") — that would be a real"
                            + " recoverable-but-stuck liveness bug, not a benign artifact; it must"
                            + " get its own register row, not be filed under RR-095");
        }
    }

    @Test
    void seedsThatStalledOnAStalePreVoteRoundNowElect() {
        for (long seed : STALE_PREVOTE_SEEDS) {
            AdversarialSim sim = new AdversarialSim(seed, NODES, TICKS);
            sim.run(); // throws on any safety violation

            assertTrue(sim.activity().leaderElected(),
                    "seed " + seed + " stalled only because a stale PreVote round started an unapproved"
                            + " election; if it stalls again, find the new cause rather than re-registering"
                            + " it under RR-095");
            assertTrue(sim.network().dropRateForTest() > 0.0,
                    "seed " + seed + " elects with its drop window still open at the end; a healed end state"
                            + " means the schedule changed and this pin no longer covers the stall");
        }
    }
}
