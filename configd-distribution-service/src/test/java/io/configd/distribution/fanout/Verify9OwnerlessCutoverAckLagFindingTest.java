package io.configd.distribution.fanout;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 9, finding V9-2 (MEDIUM, CONFIRMED): the catch-up acknowledgement grace of V8-8 does not cover a
 * catch-up that went to no watch, so the first commit drained after it demotes the connection unless the client's
 * acknowledgement of its sibling's base arrives within the same sweep.
 *
 * <p><b>Clauses.</b> RFC 02 §W8-6 (as round 8 wrote it): "A catch-up moves what has been delivered to the shard's
 * position in one step, and no client can acknowledge it before it has received and applied it, so until the client
 * acknowledges a position at or past the catch-up's, only what was delivered after the catch-up counts against that
 * bound"; W5-10 (every other watch on the shard is sent a base of its own); W8-6 (the ladder demotes a consumer that
 * does not keep up).
 *
 * <p><b>Scenario.</b> One shard at 9000 (past {@code ackLagDemoteSeqs}, 8192). Watch 1 (the whole store) starts the
 * drain asking for its initial state, watch 2 ({@code /a/}) also asks for its initial state and is owed a base of its
 * own; the application closes watch 1 before the catch-up goes out (the round-8 V8-5 seed). The client reads
 * everything at once and acknowledges each position five sweeps (50 ms) after it holds it, a LAN round trip; the
 * shard is written to {@code /a/k} every 10 ms. Round 8 made the swallowed catch-up's cutover leave
 * {@code highestDeliveredSeq} alone ({@code FanOutSessionCore.performSnapshotTransfer}, {@code catchUpServed}) and
 * hold the drain until watch 2's base is on the wire. But that cutover also leaves {@code catchUpSeq} and
 * {@code catchUpAtMillis} at their subscribe values (0, never), and the base watch 2 is sent by
 * {@code WatchMultiplexSink.flushBases} is not a catch-up to the core at all. So the first commit drained after the
 * base (9001) makes {@code highestDeliveredSeq - lastAckedSeq} = 9001 &gt; 8192 with
 * {@code highestDeliveredSeq - catchUpSeq} = 9001 &gt; 8192 and the deadline long passed: {@code ackLagBreached}
 * demotes in the next sweep, before the client's acknowledgement of the base (sent when it applied it) can arrive.
 * The re-snapshot is again swallowed (watch 1 is still the drain owner), watch 2 is owed its base again, and the
 * cycle repeats until an acknowledgement lands between a cutover and the next drain.
 *
 * <p><b>Consequence.</b> Each cycle is an {@code ack_lag} distress demotion and a full base re-sent to every watch on
 * the shard; with a client round trip of a few sweeps under a steady write rate this repeats, and three in a minute
 * quarantine the identity. Fix direction: count a base sent by {@code flushBases} (and a swallowed cutover) as the
 * catch-up for the ack-lag rule, i.e. set {@code catchUpSeq}/{@code catchUpAtMillis} to the base's position when it
 * is on the wire, rather than only when the drain owner's own catch-up is served.
 */
class Verify9OwnerlessCutoverAckLagFindingTest {

    /**
     * The base is unconfirmed data like any catch-up: one the client never acknowledges (lost on the way, or never
     * applied) is sent again once its deadline passes, not one sweep earlier and not never.
     */
    @Test
    void aSiblingsBaseTheClientNeverAcknowledgesIsSentAgainAtItsDeadline() {
        Verify9Conn c = new Verify9Conn(1, 9_000L, FanOutConfig.defaults(), SlowConsumerPolicyConfig.defaults());
        c.acking = false;
        c.create(1L, "", true);
        c.create(2L, "/a/", true);
        c.cancel(1L);
        for (int i = 0; i < 300; i++) { // 3 s: the base goes out, the deadline is 10 s away
            c.sweep(10);
        }
        assertEquals(1L, c.basesFor(2L), "precondition: watch 2 got its base");
        assertEquals(0, c.demotionNotices(), "demoted before the base's deadline");
        for (int i = 0; i < 1_000; i++) { // 10 s more: past the deadline
            c.sweep(10);
        }
        assertTrue(c.demotionNotices() >= 1, "a base the client never acknowledged was not re-sent at its deadline");
        assertTrue(c.basesFor(2L) >= 2, "watch 2 was not sent its base again: " + c.basesFor(2L));
    }

    private static Verify9Conn run(int ackDelaySweeps, int sweeps) {
        Verify9Conn c = new Verify9Conn(1, 9_000L, FanOutConfig.defaults(), SlowConsumerPolicyConfig.defaults());
        c.ackDelaySweeps = ackDelaySweeps;
        c.create(1L, "", true);
        c.create(2L, "/a/", true);
        c.cancel(1L); // the application closes watch 1 before the shard's catch-up goes out
        for (int i = 0; i < sweeps && c.teardowns.isEmpty(); i++) {
            c.commit(0, "/a/k");
            c.sweep(10);
        }
        return c;
    }

    @Test
    void aSiblingsBaseAfterASwallowedCatchUpGetsTheCatchUpsAcknowledgementGrace() {
        Verify9Conn c = run(5, 300);
        assertTrue(c.basesFor(2L) >= 1, "precondition: watch 2 got its base");
        assertEquals(0, c.demotionNotices(), "the connection was demoted (ack_lag) for the jump to watch 2's base "
                + "while the client's acknowledgement of it was 50 ms away; bases sent to watch 2: " + c.basesFor(2L));
        assertEquals(List.of(), c.teardowns);
    }

    /** The same with a 200 ms round trip: every cycle demotes again, and the third quarantines the identity. */
    @Test
    void aSlowerRoundTripIsNotQuarantined() {
        Verify9Conn c = run(20, 3_000);
        assertEquals(List.of(), c.teardowns, "quarantined after " + c.demotionNotices() + " demotions; bases sent "
                + "to watch 2: " + c.basesFor(2L));
    }
}
