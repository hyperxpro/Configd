package io.configd.distribution.fanout;

import io.configd.distribution.wire.EdgeFrame;
import io.configd.store.ConfigSnapshot;
import io.configd.store.VersionedValue;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 9, finding V9-5 (LOW, CONFIRMED; found by {@code Verify9EndToEndWatchModelTest} at seed
 * 11000025): a from-now watch that joins a shared connection whose shard drain is already past the shard's ring is
 * created {@code TAIL} at the ring's position, below the drain, and silently misses the commits in between.
 *
 * <p><b>Clauses.</b> RFC 02 W5-5 ({@code WATCH_CREATED.latest_seq} is where a {@code TAIL} shard's stream starts),
 * W3-4 (a from-now watch gets every commit after that position), W6-1 (no silent gap: the drain then bookmarks the
 * watch past commits it was never sent).
 *
 * <p><b>Scenario.</b> One shard whose ring has recorded up to 2 when the node's store moves to 6 without a per-commit
 * notification: an InstallSnapshot, in the moment between {@code ConfigStateMachine.restoreSnapshot} swapping the
 * store and its snapshot listener raising the ring's history floor ({@code FanOutBuffer.startAfter}); or any commit,
 * between the store applying it and the change listener publishing it. In that moment a catch-up (the first watch
 * asks for its initial state) is taken from the store at 6, so the shard's drain cursor is 6; then a second, from-now
 * watch joins. {@code FanOutConnectionDriver.emitSubsequentWatchCreated} names its position
 * {@code shardPosition(g)}, the ring's 2, not the drain's 6. The drain never sends anything at or below its cursor, so
 * the watch is told {@code TAIL} from 2, is sent nothing for 3..6, and its first bookmark names 6.
 *
 * <p><b>Consequence.</b> The watch's own statement of where its stream starts is wrong by the commits in the window,
 * and an application that pairs a from-now watch with a read (the documented way to get current state plus changes,
 * W3-4) and checks the read's version against {@code latest_seq} believes those commits are coming. The window is
 * narrow in production (microseconds on the apply thread against a session-loop iteration that must both cut over
 * a catch-up and admit the watch), hence LOW. Fix direction: a subsequent from-now watch starts at
 * {@code max(shardPosition(g), cores.get(g).cursor())}, the position the drain will actually resume from.
 */
@Tag("verify9-finding")
class Verify9FromNowJoinBelowDrainFindingTest {

    @Test
    void aFromNowWatchJoiningADrainPastTheRingStartsWhereTheDrainIs() {
        Verify9Conn c = new Verify9Conn(1, 0L, FanOutConfig.defaults(), SlowConsumerPolicyConfig.defaults());
        c.commit(0, "/a/k");
        c.commit(0, "/a/k"); // the ring has recorded 1..2
        ConfigSnapshot s = c.stores.get(0);
        for (long v = 3; v <= 6; v++) { // the store moves to 6 with no notification (an install, before the listener)
            s = new ConfigSnapshot(s.data().put("/a/k", new VersionedValue(Verify9Conn.bytes("v" + v), v, 0L)), v, 0L);
        }
        c.stores.put(0, s);

        c.create(1L, "", true);  // the first watch asks for its initial state: a catch-up from the store at 6
        c.sweep(10);
        assertTrue(c.basesFor(1L) == 1, "precondition: the drain's catch-up (at 6) went out");
        c.create(2L, "", false); // a from-now watch joins
        c.sweep(10);
        c.rings.get(0).startAfter(6); // the listener raises the floor before the next publish
        c.commit(0, "/a/k");          // 7
        for (int i = 0; i < 40; i++) {
            c.sweep(10);
        }

        EdgeFrame.WatchCreated created = (EdgeFrame.WatchCreated) c.read.stream()
                .filter(f -> f instanceof EdgeFrame.WatchCreated w && w.watchId() == 2L).findFirst().orElseThrow();
        long start = created.shards().get(0).latestSeq();
        List<Long> events = c.read.stream().filter(f -> f instanceof EdgeFrame.WatchEvent e && e.watchId() == 2L)
                .map(f -> ((EdgeFrame.WatchEvent) f).s()).toList();
        boolean gapless = start >= 6 || events.containsAll(List.of(3L, 4L, 5L, 6L));
        assertTrue(gapless, "watch 2 was created TAIL from " + start + " but sent only " + events + " and bookmarked "
                + "at " + c.held.get(2L) + ": the matching commits " + (start + 1) + "..6 were never sent (W6-1)");
    }
}
