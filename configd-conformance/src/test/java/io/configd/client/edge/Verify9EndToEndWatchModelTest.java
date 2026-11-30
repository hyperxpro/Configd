package io.configd.client.edge;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 9, the round-8 end-to-end model ({@link Verify8EndToEndModel}: the real trusted-edge client over
 * the real fan-out driver) with one more fault for the V8-3 fix: applications cancel their subscription or throw from
 * {@code onNext} as the run goes, on the shared connection (a sibling's reader must keep going) and on the dedicated
 * persisted watch (its persisted cursor must stop at what the application took). Every round-8 oracle still applies;
 * these add two:
 * <ul>
 *   <li>W5-10 (round 8): nothing is held for an application that cancelled ({@code bufferedBytes == 0});</li>
 *   <li>no event reaches an application after its subscription was cancelled.</li>
 * </ul>
 * The round-8 W6-1 oracle ({@code Watch.cursor()} and the persisted cursor never name a position past a matching
 * commit the application lacks) is what checks that a dropped event's position is never released, and quiescence
 * still requires every watch whose application is present to converge (a cancelled sibling never wedges the reader).
 *
 * <p>{@code -Dverify9.seeds=N} runs more seeds, {@code -Dverify9.seed=S} starts elsewhere.
 */
@Timeout(1800)
class Verify9EndToEndWatchModelTest {

    private static final int SEEDS = Integer.getInteger("verify9.seeds", 16);
    private static final long FIRST_SEED = Long.getLong("verify9.seed", 0x9E2E00L);
    private static final int STEPS = Integer.getInteger("verify9.steps", 300);

    @Test
    void cancelledAndFailingSubscribersNeverWedgeSiblingsOrPublishWhatTheyDidNotTake() throws Exception {
        int cancelled = 0;
        long events = 0;
        int shared = 0;
        for (int i = 0; i < SEEDS; i++) {
            long seed = FIRST_SEED + i;
            Verify8EndToEndModel run = new Verify8EndToEndModel(seed,
                    new Verify8EndToEndModel.Options(false, i % 2 == 1, STEPS));
            run.cancelSubscribers = true;
            try {
                run.play();
            } catch (AssertionError | Exception e) {
                throw new AssertionError("seed " + seed + ": " + e.getMessage() + "\n" + run.stats() + "\ntrace:\n  "
                        + run.trace(), e);
            } finally {
                run.close();
            }
            System.out.println("verify9 e2e seed " + seed + ": " + run.stats());
            cancelled += run.cancelledSubscribers;
            shared += run.sharedWatches;
            for (Verify8EndToEndModel.ModelWatch w : run.shared.watches) {
                events += w.events;
            }
            events += run.dedicated.watch.events;
        }
        assertTrue(cancelled > SEEDS && shared > SEEDS && events > 20L * SEEDS,
                "cancelledSubscribers=" + cancelled + " sharedWatches=" + shared + " events=" + events);
    }
}
