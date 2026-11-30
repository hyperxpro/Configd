package io.configd.client.edge;

import io.configd.client.InMemoryCursorStore;
import io.configd.client.edge.session.SignedChainVerifier;
import io.configd.client.edge.session.WatchSession;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.WatchCursor;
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
 * Verification round 7, finding V7-2 (LOW, CONFIRMED): on a shared connection, {@link Watch#cursor()} reports a
 * shard's position before the application has the base that position depends on.
 *
 * <p><b>Clause.</b> RFC 02 W6-1: "A driver MUST make a position durable, and report it as the watch's cursor, only
 * once it has handed the application every event up to it". W5-10: on {@code SNAPSHOT_FIRST} the driver "MUST NOT act
 * on a partial snapshot before {@code END}, and on {@code END} MUST set {@code cursor[gid] = snapshot_seq}".
 *
 * <p><b>Scenario.</b> A watch joins a shared connection asking for the existing state ({@code with_initial_snapshot};
 * also what a shared re-bootstrap after {@code STALE_TOPOLOGY} sends). Its {@code WATCH_CREATED} names shard 0
 * {@code SNAPSHOT_FIRST}: the server owes it a base. Before the base is on the wire the server sends the coalesced
 * {@code WATCH_PROGRESS}, whose shard-0 component is that shard's drained cursor (5).
 * {@code FanOutConnectionDriver.emitCoalescedProgress} includes every covered shard of every live watch, including one
 * whose base {@code WatchMultiplexSink} still owes; {@code Verify7SharedDrainModelTest} counts it happening on the
 * real driver ({@code progressBeforeBase}). {@code WatchSession.handleWatchProgress} merges it into the cursor and
 * releases it ({@code owedFrom} is null for an application's own initial-state request), so {@code Watch.cursor()}
 * reads {@code {0: 5}} while the application holds nothing of shard 0.
 *
 * <p><b>Consequence.</b> {@code Watch.cursor()} is the documented resume token. An application that records it and
 * later resumes a dedicated watch from it ({@code WatchOptions.resume}) tails shard 0 from 5 and never receives the
 * state at or below 5: every key of the shard it never saw stays missing. The live stream itself is not affected (the
 * base later lands at or past 5). Fix direction: while a shard's base is owed on this connection, do not advance its
 * component on {@code WATCH_PROGRESS} (or exclude it from what is released), exactly as the full_chain_verify watch
 * ignores bookmarks; server side, skip shards whose base is owed when building a watch's progress vector.
 *
 * <p><b>Fixed (client half).</b> The trusted watch ignores a {@code WATCH_PROGRESS} component for a shard whose base
 * is owed and hands over no commit of it before the base, so such a shard is never published or persisted above the
 * position held before the base was asked for.
 */
@Timeout(60)
class Verify7TrustedWatchFindingTest {

    @Test
    void aSharedWatchNeverReportsAPositionAheadOfTheBaseItIsOwed() throws Exception {
        try (Loopback loop = new Loopback()) {
            WatchSession ws = new WatchSession(WatchTarget.prefix("/a/").with(WatchTarget.Flag.WITH_INITIAL_SNAPSHOT),
                    SignedChainVerifier.trustUnverified(), Loopback.LIMITS, new InMemoryCursorStore(), null,
                    Optional.empty());
            List<WatchEvent> delivered = new CopyOnWriteArrayList<>();
            ws.subscribe(new Flow.Subscriber<>() {
                @Override
                public void onSubscribe(Flow.Subscription s) {
                    s.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(WatchEvent e) {
                    delivered.add(e);
                }

                @Override
                public void onError(Throwable t) {
                }

                @Override
                public void onComplete() {
                }
            });
            long[] ids = {40};
            ws.shareOn(err -> { }, id -> { }, () -> ++ids[0]); // a watch that joined a shared connection
            Loopback.Link link = loop.open(err -> ws.onTerminal(null, err));
            ws.onConnected(link.conn);
            EdgeFrame.WatchCreate create = link.next(EdgeFrame.WatchCreate.class);
            long id = create.watchId();
            assertTrue(create.withInitialSnapshot(), "precondition: it asks for the existing state");

            ws.onFrame(link.conn, new EdgeFrame.WatchCreated(id, List.of(
                    new EdgeFrame.ShardMode(0, 5L, EdgeFrame.Mode.SNAPSHOT_FIRST))));
            // The coalesced bookmark the driver sends while the base is still owed: shard 0's drained cursor.
            ws.onFrame(link.conn, new EdgeFrame.WatchProgress(id, new WatchCursor(1L, List.of(
                    new WatchCursor.Component(0, 5L))), 9_000L));

            assertTrue(delivered.isEmpty(), "precondition: the base has not been delivered: " + delivered);
            long reported = ws.cursorVector().components().stream().filter(c -> c.gid() == 0)
                    .mapToLong(WatchCursor.Component::s).findFirst().orElse(0L);
            assertEquals(0L, reported, "Watch.cursor() reports shard 0 at " + reported + " while the application has "
                    + "not been handed its base (W6-1); a resume from it would never deliver the state at or below it");

            // For completeness: the base then lands and the position is the application's.
            for (EdgeFrame f : StreamFixtures.watchSnapshotFrames(id, 0, 5L, Map.of("/a/k", "v"), 64)) {
                ws.onFrame(link.conn, f);
            }
            assertEquals(1, delivered.size());
        }
    }

    /**
     * Finding V7-7 (LOW, CONFIRMED): the trusted-edge watch bounds what it holds for a slow application in events
     * only, never in bytes.
     *
     * <p><b>Clause.</b> RFC 02 W5-10: "A driver MUST also bound, in bytes as well as in count, what it holds for the
     * application and what waits to be verified". The full_chain_verify watch does
     * ({@code FullChainWatch.BACKLOG_BYTES_CEILING}, 64 MiB); {@code WatchSession.wantsMoreFrames} parks the reader
     * only at {@code DELIVERY_BUFFER_CAP} = 4096 events.
     *
     * <p><b>Scenario.</b> An application that has not requested anything yet (or a slow one); the server streams
     * {@code WATCH_EVENT}s each carrying a 1 MiB value (well inside the 2 MiB frame cap). The reader keeps reading:
     * after 96 MiB of buffered values it still wants more frames, and it would hold 4096 such events (4 GiB, or 8
     * GiB with 2 MiB frames) before it parked and let the server's slow-consumer ladder act. Consequence: a client
     * heap exhausted by an honest server and a slow consumer (an out-of-memory kill instead of a demotion). Fix
     * direction: account the buffered events' bytes as {@code FullChainWatch} does and park at a byte ceiling too.
     */
    @Test
    void aSlowApplicationsTrustedWatchParksTheReaderOnBytesNotOnlyOnEvents() {
        WatchSession ws = new WatchSession(WatchTarget.prefix("/a/"), SignedChainVerifier.trustUnverified(),
                Loopback.LIMITS, new InMemoryCursorStore(), null, Optional.empty());
        ws.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                // a slow application: nothing requested yet
            }

            @Override
            public void onNext(WatchEvent e) {
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onComplete() {
            }
        });
        byte[] value = new byte[1 << 20];
        long held = 0;
        int events = 0;
        while (ws.wantsMoreFrames() && events < 96) {
            events++;
            ws.onFrame(null, new EdgeFrame.WatchEvent(7L, 0, events, 1_000L + events,
                    List.of(EdgeFrame.WatchChange.put("/a/k" + events, value))));
            held += value.length;
        }
        assertTrue(!ws.wantsMoreFrames(), "after " + events + " events holding " + (held >> 20) + " MiB for an "
                + "application that took none, the reader still wants more frames: the delivery buffer is bounded in "
                + "events only (W5-10 requires bytes too)");
    }
}
