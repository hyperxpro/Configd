package io.configd.client.edge;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Verification round 8, finding V8-1 (MEDIUM, CONFIRMED) found by the end-to-end model: the same run as
 * {@link Verify8EndToEndWatchModelTest}, with the dedicated persisted watch asking for its initial state on every start
 * ({@code WITH_INITIAL_SNAPSHOT}, the natural setting for an application that rebuilds from a base). On any reconnect
 * or restart whose cursor has no 0 component, the watch resumes its position with {@code with_initial_snapshot}; a
 * lagging replica answers with a base below that position, {@code WatchSession.handleWatchSnapshotEnd} ignores it
 * without releasing the shard it owes, and every later commit of the shard on that connection is dropped. At quiescence
 * the application lacks the shard's later commits. Seed 9317904 (i = 16): a plain reconnect to the lagging replica B
 * leaves shard 1 at 8 while the store is at 15. The run uses the server's default {@code ackLagDemoteSeqs} (8192):
 * with the model's small random bound the server's ack-lag demotion re-snapshots the wedged shard within a few commits
 * and hides the wedge, which in production takes 8192 commits of the shard, or forever when another shard keeps the
 * connection-level ack moving. The deterministic reproduction, clause, consequence and fix direction are in
 * {@code configd-client-edge/.../Verify8TrustedWatchFindingTest}.
 */
@Tag("verify8-finding")
@Timeout(900)
class Verify8EndToEndWatchModelFindingTest {

    private static final int SEEDS = Integer.getInteger("verify8.seeds", 24);
    private static final long FIRST_SEED = Long.getLong("verify8.seed", 0x8E2E00L);

    @Test
    void aDedicatedWatchAskingForItsInitialStateOnEveryStartNeverWedges() throws Exception {
        for (int i = 0; i < SEEDS; i++) {
            long seed = FIRST_SEED + i;
            Verify8EndToEndModel run = new Verify8EndToEndModel(seed,
                    new Verify8EndToEndModel.Options(true, i % 2 == 1, 260, 8_192L)); // the default ack-lag bound
            try {
                run.play();
            } catch (AssertionError | Exception e) {
                throw new AssertionError("seed " + seed + ": " + e.getMessage() + "\ntrace:\n  " + run.trace(), e);
            } finally {
                run.close();
            }
        }
    }
}
