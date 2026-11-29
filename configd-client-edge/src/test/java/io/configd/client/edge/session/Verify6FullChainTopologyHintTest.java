package io.configd.client.edge.session;

import io.configd.client.Carrier;
import io.configd.client.ConfigdException;
import io.configd.client.ErrorClassifier;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.InMemoryEpochStore;
import io.configd.client.Reaction;
import io.configd.client.UnavailableException;
import io.configd.client.edge.WatchEvent;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.ErrorCode;
import io.configd.distribution.wire.WatchCursor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.KeyPair;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 6, property 3: a forged {@code STALE_TOPOLOGY} on a full_chain_verify watch (RFC 02 W5-9, W8-4d
 * "Topology changes") changes nothing but the epoch the next {@code WATCH_CREATE} tries. While the detour lasts the
 * watch keeps reporting and persisting the epoch-1 position it holds, a process restart in the middle of it resumes
 * from that position, and the floor it returns with refuses an older genuine base.
 */
@Timeout(60)
class Verify6FullChainTopologyHintTest {

    @Test
    void aForgedTopologyHintMovesNeitherTheReportedNorThePersistedPosition() throws Exception {
        KeyPair key = FcvHarness.ed25519();
        InMemoryCursorStore cursors = new InMemoryCursorStore();
        InMemoryEpochStore epochs = new InMemoryEpochStore();
        FcvHarness h = new FcvHarness(key, "w", cursors, epochs);
        FcvHarness.FakeLink c1 = new FcvHarness.FakeLink("c1");
        h.post(new FullChainWatch.ReaderStarting(c1));
        h.post(new FullChainWatch.ConnectionUp(c1));
        h.open(c1, EdgeFrame.Mode.TAIL, 0);
        for (long s = 1; s <= 5; s++) {
            h.post(new FullChainWatch.Frame(c1, FcvHarness.notifyOf(h.delta(0, s - 1, s, s, "v" + s))));
        }
        WatchCursor held = WatchCursor.of(1L, 0, 5L);
        assertEquals(held, h.watch.cursorVector());

        // The relay forges a refusal naming epoch 9, then drops the epoch-9 attempt before anything is signed.
        h.post(new FullChainWatch.PerWatchEnded(c1, staleNaming(9)));
        FcvHarness.FakeLink c2 = reconnect(h, c1, staleNaming(9), "c2");
        EdgeFrame.WatchCreate at9 = c2.lastCreate();
        assertEquals(9L, at9.cursor().topologyEpoch());
        assertTrue(at9.cursor().isFromNow() && at9.withInitialSnapshot(), "no epoch-1 position is sent at epoch 9");
        h.post(new FullChainWatch.Frame(c2, FcvHarness.created(c2.watchId(), EdgeFrame.Mode.SNAPSHOT_FIRST, 0)));
        c2.fail(new UnavailableException("relay closed"));
        h.post(new FullChainWatch.ConnectionDown(c2, c2.failure));
        assertFalse(h.watch.isEnded());
        assertEquals(1L, h.watch.topologyEpoch(), "the watch's epoch moved on an unsigned hint");
        assertEquals(held, h.watch.cursorVector(), "Watch.cursor() during the detour");
        assertEquals(held, cursors.load("w").orElseThrow(), "the persisted cursor during the detour");

        // The process restarts in the middle of the detour: it resumes from the epoch-1 position it held.
        FcvHarness restarted = new FcvHarness(key, "w", cursors, epochs);
        FcvHarness.FakeLink r1 = new FcvHarness.FakeLink("r1");
        restarted.post(new FullChainWatch.ReaderStarting(r1));
        restarted.post(new FullChainWatch.ConnectionUp(r1));
        EdgeFrame.WatchCreate resume = r1.lastCreate();
        assertEquals(1L, resume.cursor().topologyEpoch());
        assertEquals(List.of(new WatchCursor.Component(0, 5)), resume.cursor().components());

        // The original process instead reaches the honest node at epoch 1, which names epoch 1: back, with floor 5.
        FcvHarness.FakeLink c3 = new FcvHarness.FakeLink("c3");
        h.post(new FullChainWatch.BackoffStarted());
        h.post(new FullChainWatch.BackoffExpired());
        h.post(new FullChainWatch.ReaderStarting(c3));
        h.post(new FullChainWatch.ConnectionUp(c3));
        h.post(new FullChainWatch.PerWatchEnded(c3, staleNaming(1)));
        FcvHarness.FakeLink c4 = reconnect(h, c3, staleNaming(1), "c4");
        EdgeFrame.WatchCreate back = c4.lastCreate();
        assertEquals(1L, back.cursor().topologyEpoch());
        assertTrue(back.withInitialSnapshot());
        h.open(c4, EdgeFrame.Mode.SNAPSHOT_FIRST, 0);
        for (EdgeFrame f : h.base(c4.watchId(), 0, 3, 3, "v3", true)) {
            h.post(new FullChainWatch.Frame(c4, f));
        }
        assertTrue(h.events.stream().noneMatch(e -> e.isBase() && e.s() < 5), "an older genuine base was applied: "
                + h.events);
        assertTrue(h.watch.cursorVector().components().get(0).s() >= 5, "reported " + h.watch.cursorVector());
        assertEquals(1L, h.watch.cursorVector().topologyEpoch());
        long deliveredBelow = h.events.stream().filter(WatchEvent::isBase).count();
        assertEquals(0L, deliveredBelow);
    }

    private static ConfigdException staleNaming(long epoch) {
        Reaction r = ErrorClassifier.classify(ErrorCode.STALE_TOPOLOGY, Carrier.WATCH_CANCELED, "stale", epoch);
        return ((Reaction.PerWatch) r).exception();
    }

    /** The session's part: the failed connection goes down, backs off, and a fresh one authenticates. */
    private static FcvHarness.FakeLink reconnect(FcvHarness h, FcvHarness.FakeLink old, ConfigdException why,
                                                 String name) {
        h.post(new FullChainWatch.ConnectionDown(old, why));
        h.post(new FullChainWatch.BackoffStarted());
        h.post(new FullChainWatch.BackoffExpired());
        FcvHarness.FakeLink next = new FcvHarness.FakeLink(name);
        h.post(new FullChainWatch.ReaderStarting(next));
        h.post(new FullChainWatch.ConnectionUp(next));
        return next;
    }
}
