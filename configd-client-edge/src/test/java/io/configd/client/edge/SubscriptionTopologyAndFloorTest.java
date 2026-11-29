package io.configd.client.edge;

import io.configd.client.ConfigdException;
import io.configd.client.GapUnrecoverableException;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.StaleTopologyException;
import io.configd.client.edge.session.SignedChainVerifier;
import io.configd.client.edge.session.SnapshotReassembler;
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
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The subscription's topology epoch (RFC 06 F5-3, RFC 07 E3-1) and its floor against a lagging replica (F10-1f),
 * each an exact sequence replayed on the test thread over real connections ({@link Loopback}).
 */
@Timeout(60)
class SubscriptionTopologyAndFloorTest {

    private static final String KEY = "sub:full";

    private static Subscription subscription(InMemoryCursorStore cursors) {
        return Subscription.create(SubscribeOptions.defaults(), true, List.of(), SignedChainVerifier.trustUnverified(),
                new SnapshotReassembler(Loopback.LIMITS), new LocalConfigView(), cursors);
    }

    private static Loopback.Link connect(Loopback loop, Subscription sub, List<ConfigdException> terminals)
            throws Exception {
        Loopback.Link link = loop.open(e -> {
            terminals.add(e);
            sub.onTerminal(e);
        });
        sub.onConnected(link.conn);
        return link;
    }

    /** A snapshot whose F7-2 trailer names {@code epoch}, as a node at another epoch serves a cursor-0 SUBSCRIBE. */
    private static List<EdgeFrame> namedSnapshot(long seq, long epoch, Map<String, String> entries) {
        byte[] body = EdgeSnapshotCodec.appendTopologyEpoch(
                EdgeSnapshotCodec.serialize(StreamFixtures.snapshotOf(seq, entries)), epoch);
        List<EdgeFrame.SnapshotChunk> chunks = EdgeSnapshotCodec.chunk(body, 16);
        List<EdgeFrame> frames = new ArrayList<>();
        frames.add(new EdgeFrame.SnapshotBegin(seq, chunks.size(), body.length));
        frames.addAll(chunks);
        frames.add(new EdgeFrame.SnapshotEnd(seq));
        return frames;
    }

    private static String value(Subscription sub, String key) {
        return sub.get(key).map(v -> new String(v, StandardCharsets.UTF_8)).orElse(null);
    }

    @Test
    void aSnapshotNamingANewEpochIsAdoptedPersistedAndReplacesTheOldEpochFloor() throws Exception {
        InMemoryCursorStore cursors = new InMemoryCursorStore();
        cursors.save(KEY, WatchCursor.of(1L, 0, 50L)); // a floor of epoch 1
        Subscription sub = subscription(cursors);
        List<ConfigdException> terminals = new CopyOnWriteArrayList<>();
        try (Loopback loop = new Loopback()) {
            Loopback.Link a = connect(loop, sub, terminals);
            EdgeFrame.Subscribe first = a.next(EdgeFrame.Subscribe.class);
            assertEquals(1L, first.topologyEpoch(), "the persisted epoch");
            assertEquals(0L, first.resumeCursor(), "an unhydrated view asks from 0");

            sub.onFrame(new EdgeFrame.SubscribeOk(3, EdgeFrame.Mode.SNAPSHOT_FIRST));
            for (EdgeFrame f : namedSnapshot(3, 2L, Map.of("/a", "a3"))) {
                sub.onFrame(f);
            }
            assertTrue(terminals.isEmpty(), "a snapshot at 3 of epoch 2 is not below the epoch-1 floor 50: " + terminals);
            assertEquals("a3", value(sub, "/a"));
            assertEquals(3L, sub.awaitHydrated(java.time.Duration.ofSeconds(1)));
            assertEquals(2L, sub.topologyEpoch());
            assertEquals(WatchCursor.of(2L, 0, 3L), cursors.load(KEY).orElseThrow(), "the epoch is persisted");

            a.conn.fail(new io.configd.client.UnavailableException("reset"));
            Loopback.Link b = connect(loop, sub, terminals);
            EdgeFrame.Subscribe resume = b.next(EdgeFrame.Subscribe.class);
            assertEquals(2L, resume.topologyEpoch(), "resumes at the learned epoch");
            assertEquals(3L, resume.resumeCursor());
        }
    }

    @Test
    void aStaleTopologyRefusalReSubscribesFromZeroAndASnapshotWithoutANewEpochKeepsTheFloor() throws Exception {
        InMemoryCursorStore cursors = new InMemoryCursorStore();
        Subscription sub = subscription(cursors);
        List<ConfigdException> terminals = new CopyOnWriteArrayList<>();
        try (Loopback loop = new Loopback()) {
            Loopback.Link a = connect(loop, sub, terminals);
            a.next(EdgeFrame.Subscribe.class);
            sub.onFrame(new EdgeFrame.SubscribeOk(9, EdgeFrame.Mode.SNAPSHOT_FIRST));
            for (EdgeFrame f : StreamFixtures.snapshotFrames(9, Map.of("/a", "a9"), 64)) {
                sub.onFrame(f);
            }
            a.conn.fail(new StaleTopologyException("stale", ErrorCode.STALE_TOPOLOGY, "stale"));

            Loopback.Link b = connect(loop, sub, terminals);
            EdgeFrame.Subscribe again = b.next(EdgeFrame.Subscribe.class);
            assertEquals(0L, again.resumeCursor(), "drop the position and re-hydrate (E3-1)");
            assertEquals(1L, again.topologyEpoch(), "the refusal named no epoch");

            // An answer that names no other epoch is the same topology: its floor still holds.
            sub.onFrame(new EdgeFrame.SubscribeOk(4, EdgeFrame.Mode.SNAPSHOT_FIRST));
            for (EdgeFrame f : StreamFixtures.snapshotFrames(4, Map.of("/a", "a4"), 64)) {
                sub.onFrame(f);
            }
            assertEquals("a9", value(sub, "/a"), "a snapshot below the floor of the same epoch is refused");
            assertEquals(9L, sub.cursor());
        }
    }

    /**
     * F10-1f: a restarted process (floor 10, no view) is answered by a replica lagging at 7. It refuses the snapshot
     * and must ask again at once, possibly of another endpoint, rather than sit on a connection that cannot hydrate
     * it (an idle lagging replica would never send the NOTIFY that used to end it).
     */
    @Test
    void anUnhydratedViewRefusingABelowFloorSnapshotReSubscribesAtOnce() throws Exception {
        InMemoryCursorStore cursors = new InMemoryCursorStore();
        cursors.save(KEY, WatchCursor.of(0, 10L));
        Subscription sub = subscription(cursors);
        List<ConfigdException> terminals = new CopyOnWriteArrayList<>();
        try (Loopback loop = new Loopback()) {
            Loopback.Link a = connect(loop, sub, terminals);
            a.next(EdgeFrame.Subscribe.class);
            sub.onFrame(new EdgeFrame.SubscribeOk(7, EdgeFrame.Mode.SNAPSHOT_FIRST));
            for (EdgeFrame f : StreamFixtures.snapshotFrames(7, Map.of("/a", "a7"), 64)) {
                sub.onFrame(f);
            }
            assertEquals(1, terminals.size(), "the connection is given up right after the refusal: " + terminals);
            assertInstanceOf(GapUnrecoverableException.class, terminals.get(0));
            assertFalse(sub.get("/a").isPresent(), "nothing below the floor was exposed");

            Loopback.Link b = connect(loop, sub, terminals);
            assertEquals(0L, b.next(EdgeFrame.Subscribe.class).resumeCursor());
            sub.onFrame(new EdgeFrame.SubscribeOk(12, EdgeFrame.Mode.SNAPSHOT_FIRST));
            for (EdgeFrame f : StreamFixtures.snapshotFrames(12, Map.of("/a", "a12"), 64)) {
                sub.onFrame(f);
            }
            assertEquals("a12", value(sub, "/a"));
        }
    }
}
