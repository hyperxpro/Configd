package io.configd.client.edge;

import io.configd.client.InMemoryCursorStore;
import io.configd.client.UnavailableException;
import io.configd.client.edge.session.SignedChainVerifier;
import io.configd.client.edge.session.WatchSession;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.WatchCursor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.configd.client.edge.TrustedWatchRehydrationTest.applyByShard;
import static io.configd.client.edge.TrustedWatchRehydrationTest.collect;
import static io.configd.client.edge.TrustedWatchRehydrationTest.connect;
import static io.configd.client.edge.TrustedWatchRehydrationTest.event;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A watch that shares its connection has no resume of its own (RFC 02 W8-6a), so every reconnect after it was created
 * asks for its bases (W3-4a), keeps its positions as floors and keeps its cursor until the bases land, and a shard
 * whose base is owed never gets a position from a bookmark (W6-1). Each case is an exact sequence replayed on the
 * test thread over real connections ({@link Loopback}), the watch put in shared mode as the multiplex does.
 */
@Timeout(60)
class SharedWatchReconnectTest {

    private static WatchSession sharedWatch() {
        WatchSession ws = new WatchSession(WatchTarget.prefix("/a/"), SignedChainVerifier.trustUnverified(),
                Loopback.LIMITS, new InMemoryCursorStore(), null, Optional.empty());
        long[] ids = {100};
        ws.shareOn(err -> { }, id -> { }, () -> ++ids[0]);
        return ws;
    }

    /**
     * The reconnect asks for the bases and keeps {@code {0: 2}} published until one lands; a lagging replica's base
     * at 1 is refused (the connection fails, nothing is delivered), and a caught-up node's base at 3 replaces the
     * shard, so the key deleted while the connection was down is gone.
     */
    @Test
    void aSharedReconnectAsksForTheBasesKeepsTheCursorAndRefusesALaggingBase() throws Exception {
        try (Loopback loop = new Loopback()) {
            WatchSession ws = sharedWatch();
            List<WatchEvent> got = collect(ws);
            Loopback.Link a = connect(loop, ws);
            EdgeFrame.WatchCreate first = a.next(EdgeFrame.WatchCreate.class);
            assertFalse(first.withInitialSnapshot(), "a shared watch not created yet starts from-now");
            assertTrue(first.cursor().isFromNow());
            ws.onFrame(a.conn, new EdgeFrame.WatchCreated(first.watchId(),
                    List.of(new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL))));
            ws.onFrame(a.conn, event(first.watchId(), 0, 1, "/a/k", "1"));
            ws.onFrame(a.conn, event(first.watchId(), 0, 2, "/a/m", "2"));
            WatchCursor held = new WatchCursor(1L, List.of(new WatchCursor.Component(0, 2)));
            assertEquals(held, ws.cursorVector());
            a.conn.fail(new UnavailableException("connection reset"));

            Loopback.Link b = connect(loop, ws);
            EdgeFrame.WatchCreate again = b.next(EdgeFrame.WatchCreate.class);
            assertTrue(again.withInitialSnapshot(), "a created shared watch asks for its bases on a reconnect");
            assertTrue(again.cursor().isFromNow(), "and sends no position, which a shared drain cannot honour");
            assertEquals(held, ws.cursorVector(), "the position held stays published until the bases land");
            ws.onFrame(b.conn, new EdgeFrame.WatchCreated(again.watchId(),
                    List.of(new EdgeFrame.ShardMode(0, 1, EdgeFrame.Mode.SNAPSHOT_FIRST))));
            for (EdgeFrame f : StreamFixtures.watchSnapshotFrames(again.watchId(), 0, 1, Map.of("/a/k", "1"), 64)) {
                ws.onFrame(b.conn, f);
            }
            assertInstanceOf(UnavailableException.class, b.ended, "a base below the floor fails the connection");
            assertEquals(2, got.size(), "and is never delivered: " + got);
            assertEquals(held, ws.cursorVector());

            Loopback.Link c = connect(loop, ws);
            EdgeFrame.WatchCreate third = c.next(EdgeFrame.WatchCreate.class);
            assertTrue(third.withInitialSnapshot());
            ws.onFrame(c.conn, new EdgeFrame.WatchCreated(third.watchId(),
                    List.of(new EdgeFrame.ShardMode(0, 3, EdgeFrame.Mode.SNAPSHOT_FIRST))));
            for (EdgeFrame f : StreamFixtures.watchSnapshotFrames(third.watchId(), 0, 3, Map.of("/a/m", "2"), 64)) {
                ws.onFrame(c.conn, f);
            }
            assertNull(c.ended);
            assertEquals(Map.of("/a/m", "2"), applyByShard(got), "the delete of /a/k at S=3 reached the application "
                    + "through the base: " + got);
            assertEquals(new WatchCursor(1L, List.of(new WatchCursor.Component(0, 3))), ws.cursorVector());
            ws.onFrame(c.conn, event(third.watchId(), 0, 2, "/a/m", "2"));
            ws.onFrame(c.conn, event(third.watchId(), 0, 4, "/a/j", "4"));
            assertEquals(4, got.size(), "a redelivery at or below the base is dropped, a later commit delivered");
        }
    }

    /** A shared watch whose WATCH_CREATED never arrived holds no position (W3-4a): it is re-created from-now. */
    @Test
    void aSharedWatchNotCreatedYetIsReCreatedFromNow() throws Exception {
        try (Loopback loop = new Loopback()) {
            WatchSession ws = sharedWatch();
            collect(ws);
            Loopback.Link a = connect(loop, ws);
            a.next(EdgeFrame.WatchCreate.class);
            a.conn.fail(new UnavailableException("connection reset before WATCH_CREATED"));
            Loopback.Link b = connect(loop, ws);
            EdgeFrame.WatchCreate again = b.next(EdgeFrame.WatchCreate.class);
            assertFalse(again.withInitialSnapshot());
            assertTrue(again.cursor().isFromNow());
        }
    }

    /**
     * On a shared reconnect the shard owes its base; a bookmark before the base neither moves the published cursor
     * past the position held before the reconnect nor survives into the cursor once the base lands below it.
     */
    @Test
    void aBookmarkForAShardWhoseBaseIsOwedIsIgnored() throws Exception {
        try (Loopback loop = new Loopback()) {
            WatchSession ws = sharedWatch();
            List<WatchEvent> got = collect(ws);
            Loopback.Link a = connect(loop, ws);
            long w1 = a.next(EdgeFrame.WatchCreate.class).watchId();
            ws.onFrame(a.conn, new EdgeFrame.WatchCreated(w1, List.of(new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL))));
            ws.onFrame(a.conn, event(w1, 0, 2, "/a/k", "2"));
            a.conn.fail(new UnavailableException("connection reset"));

            Loopback.Link b = connect(loop, ws);
            long w2 = b.next(EdgeFrame.WatchCreate.class).watchId();
            ws.onFrame(b.conn, new EdgeFrame.WatchCreated(w2,
                    List.of(new EdgeFrame.ShardMode(0, 5, EdgeFrame.Mode.SNAPSHOT_FIRST))));
            ws.onFrame(b.conn, new EdgeFrame.WatchProgress(w2,
                    new WatchCursor(1L, List.of(new WatchCursor.Component(0, 9))), 9_000L));
            assertEquals(new WatchCursor(1L, List.of(new WatchCursor.Component(0, 2))), ws.cursorVector());
            for (EdgeFrame f : StreamFixtures.watchSnapshotFrames(w2, 0, 5, Map.of("/a/k", "5"), 64)) {
                ws.onFrame(b.conn, f);
            }
            assertEquals(new WatchCursor(1L, List.of(new WatchCursor.Component(0, 5))), ws.cursorVector(),
                    "the bookmark at 9 named state the application had not been handed");
            assertEquals(2, got.size());
        }
    }

    /**
     * A commit for a shard whose base is owed is not handed over and moves no position: the application would hold it
     * without the state it applies to, and the base, or the tail after it, carries it (W5-10, W8-6a).
     */
    @Test
    void aCommitForAShardWhoseBaseIsOwedWaitsForTheBase() throws Exception {
        try (Loopback loop = new Loopback()) {
            WatchSession ws = new WatchSession(WatchTarget.prefix("/a/").with(WatchTarget.Flag.WITH_INITIAL_SNAPSHOT),
                    SignedChainVerifier.trustUnverified(), Loopback.LIMITS, new InMemoryCursorStore(), null,
                    Optional.empty());
            long[] ids = {200};
            ws.shareOn(err -> { }, id -> { }, () -> ++ids[0]);
            List<WatchEvent> got = collect(ws);
            Loopback.Link a = connect(loop, ws);
            long w = a.next(EdgeFrame.WatchCreate.class).watchId();
            ws.onFrame(a.conn, new EdgeFrame.WatchCreated(w, List.of(new EdgeFrame.ShardMode(0, 5,
                    EdgeFrame.Mode.SNAPSHOT_FIRST))));
            ws.onFrame(a.conn, event(w, 0, 6, "/a/j", "6"));
            assertEquals(List.of(), got);
            assertEquals(new WatchCursor(1L, List.of(new WatchCursor.Component(0, 0))), ws.cursorVector());
            for (EdgeFrame f : StreamFixtures.watchSnapshotFrames(w, 0, 5, Map.of("/a/k", "5"), 64)) {
                ws.onFrame(a.conn, f);
            }
            ws.onFrame(a.conn, event(w, 0, 6, "/a/j", "6"));
            assertEquals(List.of("WatchEvent[gid=0, s=5, base, changes=1]", "WatchEvent[gid=0, s=6, changes=1]"),
                    got.stream().map(WatchEvent::toString).toList());
            assertEquals(Map.of("/a/k", "5", "/a/j", "6"), applyByShard(got));
            assertEquals(new WatchCursor(1L, List.of(new WatchCursor.Component(0, 6))), ws.cursorVector());
        }
    }
}
