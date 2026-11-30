package io.configd.distribution.fanout;

import io.configd.store.ConfigSnapshot;
import io.configd.store.VersionedValue;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The drain hold ({@code FanOutSessionCore.holdDrainWhile}, installed by the driver over
 * {@code WatchMultiplexSink.basesOwed}): a base owed when a catch-up cuts over goes out before the shard drains again
 * (RFC 02 W8-6a). It is what gets a sibling its base when the drain, run straight after the cutover, would demote.
 *
 * <p>Here the drain owner (the whole store) asks for its initial state and its catch-up is long: many small chunks over
 * an eight-frame queue the client drains four frames a sweep, while the owner's keys are written every sweep. The
 * catch-up's END leaves the queue nearly full and a backlog of commits behind it. Drained in the cutover's own tick,
 * that backlog is refused and the core demotes (TRANSPORT_BLOCK); its catch-up then repeats and ends the same way, so
 * the core is never streaming at the start of a sweep and the sibling ({@code /a/}, owed a base of its own) is never
 * sent it. Held, the drain waits a sweep: the client reads, the base goes out, and only then does the drain run (and
 * demote, as it must for a client this slow). A lenient policy keeps the connection up for the comparison.
 */
class OwedBaseDrainHoldTest {

    @Test
    void aSiblingsBaseOwedAtACutoverGoesOutEvenWhenTheDrainThenDemotes() {
        FanOutConfig cfg = new FanOutConfig(256, 80, 64, 262_144, 8_192L, 250L, 5L, 64,
                false, Set.of(), false, 10_000L);
        SlowConsumerPolicyConfig lenient = new SlowConsumerPolicyConfig(10_000L, 1_000, 1_000, 60_000L, 60_000L, 3,
                3_600_000L, 3_600_000L, 4_096);
        Verify9Conn c = new Verify9Conn(1, 100L, cfg, lenient);
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            big.append("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef");
        }
        ConfigSnapshot s = c.stores.get(0);
        c.stores.put(0, new ConfigSnapshot(s.data().put("/c/big",
                new VersionedValue(Verify9Conn.bytes(big.toString()), 100L, 0L)), 100L, 0L));
        c.queueFrames = 8;
        c.readPerSweep = 4;
        c.create(1L, "", true);
        c.create(2L, "/a/", true);
        for (int i = 0; i < 400; i++) {
            c.commit(0, "/c/k");
            c.sweep(10);
        }
        assertTrue(c.demotionNotices() > 0, "precondition: the drain after the cutover demoted (TRANSPORT_BLOCK)");
        assertTrue(c.basesFor(2L) >= 1, "the sibling's base, owed at the catch-up's cutover, never went out: the "
                + "drain ran in the cutover's tick and demoted, " + c.demotionNotices() + " times");
    }
}
