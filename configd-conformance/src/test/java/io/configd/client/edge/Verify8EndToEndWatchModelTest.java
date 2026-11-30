package io.configd.client.edge;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 8, properties P1-P10 of the watch plane end to end: the real trusted-edge client over the real
 * fan-out driver ({@link Verify8EndToEndModel}), under lagging replicas, server restarts, snapshot installs, dropped
 * connections, stalled consumers (byte-bounded delivery, demotion, quarantine), shared watches joining and leaving, and
 * a dedicated persisted watch that crashes, closes and restarts (from its persisted cursor, or from the application's
 * own position). See the model for the oracle. The dedicated watch here does not ask for its initial state on every
 * start: with that flag it wedges ({@code Verify8EndToEndWatchModelFindingTest}, finding V8-1). Nor does it cancel the
 * drain owner of a live shared connection: that wedges or quarantines its siblings (V8-5, which this model found at
 * seed 9317895; {@code Verify8OwnerlessCatchUpFindingTest}), and it keeps every connection's queue larger than its
 * live watches: one idle heartbeat's progress burst larger than the queue closes the connection or starves owed bases
 * (V8-7, found at seed 9317927; {@code Verify8ProgressBurstFindingTest}).
 *
 * <p>{@code -Dverify8.seeds=N} runs more seeds, {@code -Dverify8.seed=S} starts elsewhere.
 */
@Timeout(1800)
class Verify8EndToEndWatchModelTest {

    private static final int SEEDS = Integer.getInteger("verify8.seeds", 16);
    private static final long FIRST_SEED = Long.getLong("verify8.seed", 0x8E2E00L);
    private static final int STEPS = Integer.getInteger("verify8.steps", 260);

    @Test
    void trustedWatchesOverTheRealDriverNeverLoseRollBackOrWedge() throws Exception {
        int restarts = 0;
        int closes = 0;
        int serverRestarts = 0;
        int installs = 0;
        int lagging = 0;
        int shared = 0;
        int drops = 0;
        long events = 0;
        long bases = 0;
        for (int i = 0; i < SEEDS; i++) {
            long seed = FIRST_SEED + i;
            Verify8EndToEndModel run = new Verify8EndToEndModel(seed,
                    new Verify8EndToEndModel.Options(false, i % 2 == 1, STEPS));
            try {
                run.play();
            } catch (AssertionError | Exception e) {
                throw new AssertionError("seed " + seed + ": " + e.getMessage() + "\n" + run.stats() + "\ntrace:\n  "
                        + run.trace(), e);
            } finally {
                run.close();
            }
            System.out.println("verify8 e2e seed " + seed + ": " + run.stats());
            restarts += run.restarts;
            closes += run.closes;
            serverRestarts += run.serverRestarts;
            installs += run.installs;
            lagging += run.laggingConnects;
            shared += run.sharedWatches;
            drops += run.drops;
            for (Verify8EndToEndModel.ModelWatch w : run.shared.watches) {
                events += w.events;
                bases += w.bases;
            }
            events += run.dedicated.watch.events;
            bases += run.dedicated.watch.bases;
        }
        // The run must not go vacuous: every fault class happened somewhere, and the watches carried data.
        assertTrue(restarts > 0 && closes > 0 && serverRestarts > 0 && installs > 0 && lagging > 0 && shared > SEEDS
                        && drops > 0 && events > 20L * SEEDS && bases > 5L * SEEDS,
                "restarts=" + restarts + " closes=" + closes + " serverRestarts=" + serverRestarts + " installs="
                        + installs + " lagging=" + lagging + " sharedWatches=" + shared + " drops=" + drops
                        + " events=" + events + " bases=" + bases);
    }
}
