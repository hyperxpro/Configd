package io.configd.distribution;

import io.configd.distribution.CommitNotificationSource.Result;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigMutation;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RFC 02 W6-1 ("readSince => Ok (contiguous) or Gap; never a silent skip") for a ring that did not record the whole
 * history of the store it fronts: a node restarted with its store at V, or a follower that installed a snapshot.
 */
class FanOutBufferHistoryFloorTest {

    private static CommitNotification note(long seq) {
        return new CommitNotification(seq, 1_000L + seq, new ConfigDelta(seq - 1, seq,
                List.of(new ConfigMutation.Put("k" + seq, ("v" + seq).getBytes(StandardCharsets.UTF_8)))));
    }

    private static List<Long> seqs(Result r) {
        return assertInstanceOf(Result.Ok.class, r, "expected Ok, got " + r).notifications().stream()
                .map(CommitNotification::seq).toList();
    }

    @Test
    void aRestartedRingGapsEveryCursorBelowTheRestoredVersion() {
        FanOutBuffer buf = new FanOutBuffer(16);
        buf.startAfter(5);

        for (long c = 0; c < 5; c++) {
            Result.Gap gap = assertInstanceOf(Result.Gap.class, buf.readSince(c), "cursor " + c);
            assertEquals(6L, gap.oldestRetainedSeq(), "the first seq the ring can hold: a genuine fall-behind");
        }
        assertEquals(List.of(), seqs(buf.readSince(5)), "a cursor at the floor is caught up");
        assertEquals(5L, buf.latestSeq(), "the node holds data at 5 before it commits again");

        buf.publish(note(6));
        assertEquals(List.of(6L), seqs(buf.readSince(5)));
        Result.Gap gap = assertInstanceOf(Result.Gap.class, buf.readSince(3));
        assertTrue(gap.oldestRetainedSeq() > 3 + 1, "classified genuine by the session core");
        assertEquals(6L, buf.latestSeq());
    }

    @Test
    void aSnapshotInstallAboveTheRingGapsTheCursorsItJumpedOver() {
        FanOutBuffer buf = new FanOutBuffer(16);
        for (long s = 1; s <= 3; s++) {
            buf.publish(note(s));
        }
        buf.startAfter(10); // the store jumped from 3 to 10 without a per-commit notification
        buf.publish(note(11));

        for (long c = 0; c < 10; c++) {
            Result.Gap gap = assertInstanceOf(Result.Gap.class, buf.readSince(c), "cursor " + c);
            assertTrue(gap.oldestRetainedSeq() > c + 1, "cursor " + c + " is genuinely behind: " + gap);
        }
        assertEquals(List.of(11L), seqs(buf.readSince(10)));
        assertEquals(11L, buf.latestSeq());
    }

    @Test
    void theFloorOnlyRisesAndAFreshRingIsUnchanged() {
        FanOutBuffer buf = new FanOutBuffer(4);
        assertEquals(-1L, buf.latestSeq(), "a ring that recorded since genesis and holds nothing knows nothing");
        assertEquals(List.of(), seqs(buf.readSince(0)));

        buf.startAfter(7);
        buf.startAfter(4);
        assertEquals(7L, buf.historyFloor());
        assertThrows(IllegalArgumentException.class, () -> buf.startAfter(-1));
    }
}
