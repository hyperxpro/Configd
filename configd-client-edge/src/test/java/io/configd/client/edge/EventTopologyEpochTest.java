package io.configd.client.edge;

import io.configd.client.Carrier;
import io.configd.client.ErrorClassifier;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.Reaction;
import io.configd.client.UnavailableException;
import io.configd.client.edge.session.SignedChainVerifier;
import io.configd.client.edge.session.SnapshotReassembler;
import io.configd.client.edge.session.WatchSession;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeSnapshotCodec;
import io.configd.distribution.wire.ErrorCode;
import io.configd.distribution.wire.WatchCursor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;

import static io.configd.client.edge.TrustedWatchRehydrationTest.collect;
import static io.configd.client.edge.TrustedWatchRehydrationTest.connect;
import static io.configd.client.edge.TrustedWatchRehydrationTest.event;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every event and change carries the topology epoch it was served at (RFC 02 W5-10a, RFC 06 F6-6b), and positions
 * compare {@code (topologyEpoch, s)} lexicographically, so an application can tell a reshard's restarted sequence from
 * an older position.
 */
@Timeout(60)
class EventTopologyEpochTest {

    @Test
    void positionsCompareEpochFirst() {
        WatchEvent oldHigh = new WatchEvent(0, 40, 0, List.of());
        WatchEvent newLow = new WatchEvent(0, 3, 0, List.of(), WatchEvent.Kind.CHANGES, 2L);
        assertTrue(oldHigh.comparePosition(2L, 3L) < 0);
        assertTrue(newLow.comparePosition(1L, 40L) > 0);
        assertEquals(0, newLow.comparePosition(2L, 3L));
        assertTrue(WatchEvent.ordered(oldHigh, newLow), "an older epoch's event precedes a newer epoch's on one gid");
        assertFalse(WatchEvent.ordered(newLow, oldHigh));
        assertFalse(WatchEvent.ordered(oldHigh, new WatchEvent(1, 50, 0, List.of(), WatchEvent.Kind.CHANGES, 2L)),
                "different gids stay concurrent");
        ConfigChange c = ConfigChange.put("/k", new byte[]{1}, 3L, 2L);
        assertTrue(c.comparePosition(1L, 40L) > 0);
        assertTrue(ConfigChange.base(40L).comparePosition(2L, 3L) < 0);
        assertEquals(1L, ConfigChange.delete("/k", 5L).topologyEpoch(), "the epoch-less factories are at epoch 1");
    }

    @Test
    void anEventRefusesAnIllegalEpochOrAChangeOfAnotherEpoch() {
        assertThrows(IllegalArgumentException.class, () -> new WatchEvent(0, 1, 0, List.of(), WatchEvent.Kind.CHANGES,
                0L));
        assertThrows(IllegalArgumentException.class, () -> ConfigChange.put("/k", new byte[0], 1L, 0L));
        assertThrows(IllegalArgumentException.class, () -> WatchEvent.base(0, 1, 0,
                List.of(ConfigChange.put("/k", new byte[0], 1L)), 2L));
    }

    /** After a STALE_TOPOLOGY naming epoch 2, the bases, the dropped shard's empty base and the changes are at 2. */
    @Test
    void aTrustedWatchTagsEveryEventWithTheEpochItWasServedAt() throws Exception {
        try (Loopback loop = new Loopback()) {
            WatchSession ws = new WatchSession(WatchTarget.prefix("/w/"), SignedChainVerifier.trustUnverified(),
                    Loopback.LIMITS, new InMemoryCursorStore(), "w", Optional.empty());
            List<WatchEvent> got = collect(ws);
            Loopback.Link a = connect(loop, ws);
            long w1 = a.next(EdgeFrame.WatchCreate.class).watchId();
            ws.onFrame(a.conn, new EdgeFrame.WatchCreated(w1, List.of(new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL),
                    new EdgeFrame.ShardMode(1, 0, EdgeFrame.Mode.TAIL))));
            ws.onFrame(a.conn, event(w1, 0, 40, "/w/a", "a40"));
            ws.onFrame(a.conn, event(w1, 1, 7, "/w/b", "b7"));
            a.conn.fail(new UnavailableException("server restarting"));

            Loopback.Link b = connect(loop, ws);
            b.next(EdgeFrame.WatchCreate.class);
            Reaction r = ErrorClassifier.classify(ErrorCode.STALE_TOPOLOGY, Carrier.WATCH_CANCELED, "stale", 2L);
            ws.onPerWatch(b.conn, ((Reaction.PerWatch) r).exception());

            Loopback.Link c = connect(loop, ws);
            long w3 = c.next(EdgeFrame.WatchCreate.class).watchId();
            ws.onFrame(c.conn, new EdgeFrame.WatchCreated(w3,
                    List.of(new EdgeFrame.ShardMode(0, 3, EdgeFrame.Mode.SNAPSHOT_FIRST))));
            for (EdgeFrame f : StreamFixtures.watchSnapshotFrames(w3, 0, 3, Map.of("/w/b", "b3"), 64)) {
                ws.onFrame(c.conn, f);
            }
            ws.onFrame(c.conn, event(w3, 0, 4, "/w/a", "a4"));

            List<WatchEvent> epochTwo = got.subList(2, got.size());
            assertEquals(3, epochTwo.size(), "the dropped shard's empty base, shard 0's base, one change: " + got);
            for (WatchEvent e : epochTwo) {
                assertEquals(2L, e.topologyEpoch(), e.toString());
                e.changes().forEach(ch -> assertEquals(2L, ch.topologyEpoch()));
            }
            assertEquals(1L, got.get(0).topologyEpoch());
            assertTrue(epochTwo.get(0).isBase() && epochTwo.get(0).gid() == 1 && epochTwo.get(0).s() == 0);
            assertTrue(epochTwo.get(0).comparePosition(1L, 7L) > 0, "the empty base of dropped shard 1 is above "
                    + "the epoch-1 position the application holds for it, so an application ignoring older bases "
                    + "still applies it");
            assertTrue(epochTwo.get(1).comparePosition(1L, 40L) > 0, "shard 0's base at (2, 3) is after (1, 40)");
        }
    }

    /** A subscription's base run and the changes after it carry the epoch it adopted from the snapshot. */
    @Test
    void aSubscriptionTagsEveryChangeWithTheEpochItAdopted() throws Exception {
        InMemoryCursorStore cursors = new InMemoryCursorStore();
        cursors.save("sub:full", WatchCursor.of(1L, 0, 40L));
        List<ConfigChange> got = new CopyOnWriteArrayList<>();
        try (Loopback loop = new Loopback()) {
            Subscription sub = Subscription.create(SubscribeOptions.defaults(), true, List.of(),
                    SignedChainVerifier.trustUnverified(), new SnapshotReassembler(Loopback.LIMITS),
                    new LocalConfigView(), cursors);
            sub.subscribe(new Flow.Subscriber<>() {
                @Override
                public void onSubscribe(Flow.Subscription s) {
                    s.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(ConfigChange c) {
                    got.add(c);
                }

                @Override
                public void onError(Throwable t) {
                }

                @Override
                public void onComplete() {
                }
            });
            Loopback.Link link = loop.open(sub::onTerminal);
            sub.onConnected(link.conn);
            link.next(EdgeFrame.Subscribe.class);
            sub.onFrame(new EdgeFrame.SubscribeOk(3L, EdgeFrame.Mode.SNAPSHOT_FIRST));
            byte[] body = EdgeSnapshotCodec.appendTopologyEpoch(
                    EdgeSnapshotCodec.serialize(StreamFixtures.snapshotOf(3L, Map.of("/j", "w"))), 2L);
            List<EdgeFrame.SnapshotChunk> chunks = EdgeSnapshotCodec.chunk(body, 64);
            List<EdgeFrame> frames = new ArrayList<>();
            frames.add(new EdgeFrame.SnapshotBegin(3L, chunks.size(), body.length));
            frames.addAll(chunks);
            frames.add(new EdgeFrame.SnapshotEnd(3L));
            frames.forEach(sub::onFrame);
            sub.onFrame(StreamFixtures.notify(4L, 1L, StreamFixtures.unsignedPut(3L, 4L, "/m", "m4")));

            assertEquals(3, got.size(), "PUT /j, BASE, PUT /m: " + got);
            assertTrue(got.get(1).isBase());
            for (ConfigChange c : got) {
                assertEquals(2L, c.topologyEpoch(), c.toString());
            }
            assertEquals("m4", new String(got.get(2).value(), StandardCharsets.UTF_8));
        }
    }
}
