package io.configd.client.edge;

import io.configd.client.InMemoryCursorStore;
import io.configd.client.edge.session.SignedChainVerifier;
import io.configd.client.edge.session.WatchSession;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.WatchCursor;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 8, finding V8-1 (MEDIUM, CONFIRMED): a trusted-edge watch that resumes a position and asks for its
 * initial state stops delivering a shard for the rest of the connection when the serving node's base of that shard is
 * below the position it resumed.
 *
 * <p><b>Clauses.</b> RFC 02 W5-10 ("on END MUST set {@code cursor[gid] = snapshot_seq} and resume"), W6-1 ("No silent
 * gap within the window": every matching commit of a covered shard is delivered or covered by a base; "A shard whose
 * base is owed ... hands the application no WATCH_EVENT of it before the base"), W5-10a ("An application may also pass
 * its own persisted position back as the watch's resume cursor, which makes it the driver's floor") and W3-4a ("it
 * never applies a base below the floor ... It reconnects instead").
 *
 * <p><b>Scenario.</b> A dedicated watch on {@code /a/} with {@code WITH_INITIAL_SNAPSHOT} (an application that wants a
 * base on every start) resumes at {@code {0: 10}}: its own persisted position passed as {@code WatchOptions.resume}, or
 * the cursor the client persisted before a restart. No component is 0 and nothing forces a re-bootstrap, so
 * {@code WatchSession.onConnected} sends the cursor as is, with the target's {@code with_initial_snapshot} flag, and
 * keeps no floor. The serving node is an honest replica lagging at 8: it answers {@code SNAPSHOT_FIRST} at 8, sends its
 * base at 8, and then tails 9, 10, 11 (a PUT) and 12 (a DELETE) as it catches up. {@code handleWatchCreated} puts shard
 * 0 in {@code owedGids}; {@code handleWatchSnapshotEnd} returns at {@code seq < known} (8 &lt; 10) without calling
 * {@code baseLanded(0)}, so shard 0 stays owed for the life of the connection. Every later {@code WATCH_EVENT} of shard
 * 0 is then dropped by the round-7 owed-base check in {@code handleWatchEvent}, and every {@code WATCH_PROGRESS}
 * component of it is ignored by {@code handleWatchProgress}.
 *
 * <p><b>Consequence.</b> The application silently stops receiving shard 0: commits 11 and 12, the delete included, never
 * arrive, {@code Watch.cursor()} stays at 10, and the stream looks healthy. Nothing ends the connection: the client acks
 * the maximum position over all shards, so on a multi-shard watch the other shards keep the connection-level
 * {@code CURSOR_ACK} moving and the server's ack-lag demotion (which would send a fresh catch-up) need never fire. The
 * shard recovers only if the connection happens to drop. This is the interaction of the round-7 owed-base hold
 * (400168d) with the older "backward snapshot, never regress" return, which predates it and was harmless before.
 *
 * <p><b>Fix direction.</b> In {@code handleWatchSnapshotEnd}, treat a base below the held position like a base below a
 * floor (fail the connection as lagging, keeping the position as a floor) or at least release the owed shard
 * ({@code baseLanded(gid)}) so its tail, deduplicated against the held position, is delivered; and keep the resumed
 * position as a floor whenever {@code with_initial_snapshot} is sent, as the re-bootstrap path does.
 */
@Tag("verify8-finding")
@Timeout(60)
class Verify8TrustedWatchFindingTest {

    @Test
    void aResumedWatchAskingForItsInitialStateKeepsDeliveringAShardWhoseBaseLagsItsPosition() throws Exception {
        WatchCursor applicationPosition = new WatchCursor(WatchCursor.INITIAL_TOPOLOGY_EPOCH,
                List.of(new WatchCursor.Component(0, 10L)));
        WatchSession ws = new WatchSession(WatchTarget.prefix("/a/").with(WatchTarget.Flag.WITH_INITIAL_SNAPSHOT),
                SignedChainVerifier.trustUnverified(), Loopback.LIMITS, new InMemoryCursorStore(), "w",
                Optional.of(applicationPosition));
        playLaggingBase(ws);
    }

    @Test
    void aRestartedPersistedWatchAskingForItsInitialStateKeepsDeliveringAShardWhoseBaseLagsItsPosition()
            throws Exception {
        InMemoryCursorStore store = new InMemoryCursorStore();
        store.save("w", new WatchCursor(WatchCursor.INITIAL_TOPOLOGY_EPOCH,
                List.of(new WatchCursor.Component(0, 10L)))); // what the previous process persisted
        WatchSession ws = new WatchSession(WatchTarget.prefix("/a/").with(WatchTarget.Flag.WITH_INITIAL_SNAPSHOT),
                SignedChainVerifier.trustUnverified(), Loopback.LIMITS, store, "w", Optional.empty());
        playLaggingBase(ws);
    }

    private static void playLaggingBase(WatchSession ws) throws Exception {
        List<WatchEvent> delivered = collect(ws);
        try (Loopback loop = new Loopback()) {
            Loopback.Link link = loop.open(err -> ws.onTerminal(null, err));
            ws.onConnected(link.conn);
            EdgeFrame.WatchCreate create = link.next(EdgeFrame.WatchCreate.class);
            long id = create.watchId();
            assertTrue(create.withInitialSnapshot(), "precondition: the target asks for its initial state");
            assertEquals(10L, create.cursor().components().get(0).s(), "precondition: the position is resumed as is");

            // An honest replica lagging at 8: its base, then its catch-up tail.
            ws.onFrame(link.conn, new EdgeFrame.WatchCreated(id, List.of(
                    new EdgeFrame.ShardMode(0, 8L, EdgeFrame.Mode.SNAPSHOT_FIRST))));
            for (EdgeFrame f : StreamFixtures.watchSnapshotFrames(id, 0, 8L,
                    Map.of("/a/k", "v8", "/a/gone", "x"), 64)) {
                ws.onFrame(link.conn, f);
            }
            ws.onFrame(link.conn, put(id, 9, "/a/k", "v9"));
            ws.onFrame(link.conn, put(id, 10, "/a/k", "v10"));
            ws.onFrame(link.conn, put(id, 11, "/a/new", "v11"));
            ws.onFrame(link.conn, new EdgeFrame.WatchEvent(id, 0, 12, 1_012L,
                    List.of(EdgeFrame.WatchChange.delete("/a/gone"))));
            ws.onFrame(link.conn, new EdgeFrame.WatchProgress(id, new WatchCursor(WatchCursor.INITIAL_TOPOLOGY_EPOCH,
                    List.of(new WatchCursor.Component(0, 12L))), 9_000L));

            if (link.ended != null) {
                // One acceptable fix: refuse the lagging base like a base below a floor and reconnect (W3-4a).
                assertTrue(link.ended instanceof io.configd.client.UnavailableException,
                        "a lagging base is retried, never terminal: " + link.ended);
                assertTrue(!ws.watchTerminal().isDone(), "the watch lives on");
                return;
            }
            List<Long> changes = delivered.stream().filter(e -> !e.isBase()).map(WatchEvent::s).toList();
            assertEquals(List.of(11L, 12L), changes, "the watch held shard 0 at 10 and the serving node streamed 11 and "
                    + "12 (a delete) on a live connection, but the application received " + delivered
                    + " and Watch.cursor() is " + ws.cursorVector() + ": the shard is wedged behind a base that was "
                    + "ignored for being below the resumed position (W5-10, W6-1)");
        }
    }

    private static EdgeFrame.WatchEvent put(long id, long s, String key, String value) {
        return new EdgeFrame.WatchEvent(id, 0, s, 1_000L + s,
                List.of(EdgeFrame.WatchChange.put(key, value.getBytes(java.nio.charset.StandardCharsets.UTF_8))));
    }

    private static List<WatchEvent> collect(WatchSession ws) {
        List<WatchEvent> got = new CopyOnWriteArrayList<>();
        ws.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(WatchEvent e) {
                got.add(e);
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onComplete() {
            }
        });
        return got;
    }
}
