package io.configd.edge;

import io.configd.common.Clock;
import io.configd.distribution.CommitNotification;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeSnapshotCodec;
import io.configd.distribution.wire.ErrorCode;
import io.configd.distribution.wire.WatchCursor;
import io.configd.observability.InvariantMonitor;
import io.configd.observability.MetricsRegistry;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigMutation;
import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import io.configd.store.VersionedValue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The edge core follows the server's topology epoch on the subscribe plane (RFC 06 F5-3): it names its epoch in every
 * {@code SUBSCRIBE}, adopts the epoch a snapshot's trailer TLV {@code 0x0003} names (dropping every position of the
 * old one), and answers a {@code STALE_TOPOLOGY} refusal by re-subscribing from 0 while it keeps serving its last
 * complete view.
 */
class EdgeClientCoreTopologyEpochTest {

    private static final class TestClock implements Clock {
        long timeMs = 1_000_000L;
        @Override public long currentTimeMillis() { return timeMs; }
        @Override public long nanoTime() { return timeMs * 1_000_000L; }
    }

    private final List<EdgeFrame> sent = new ArrayList<>();
    private TestClock clock;
    private EdgeClientCore core;
    private PoisonPillPolicy policy;

    @BeforeEach
    void setUp() {
        clock = new TestClock();
        MetricsRegistry metrics = new MetricsRegistry();
        policy = new PoisonPillPolicy();
        // Fail-open, as the edge process wires it: a reader cursor from the old epoch above the new epoch's
        // version is refused, not thrown.
        core = new EdgeClientCore(clock, new InvariantMonitor(metrics, false),
                metrics.counter(StalenessTracker.IMPLAUSIBLE_METRIC), StrongReadKeyClass.DEFAULT,
                frame -> sent.add(frame), EdgeClientCore.DEFAULT_HEARTBEAT_MS,
                EdgeClientCore.DEFAULT_SILENCE_FACTOR, null, null, policy);
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static ConfigSnapshot snapshot(long version, String... kv) {
        HamtMap<String, VersionedValue> data = HamtMap.empty();
        for (int i = 0; i < kv.length; i += 2) {
            data = data.put(kv[i], new VersionedValue(bytes(kv[i + 1]), version, version));
        }
        return new ConfigSnapshot(data, version, version);
    }

    /** Feeds a snapshot transfer whose body names {@code epoch} in TLV 0x0003, or no trailer when it is 0. */
    private void feed(ConfigSnapshot snap, long epoch) {
        byte[] body = EdgeSnapshotCodec.serialize(snap);
        if (epoch != 0L) {
            body = EdgeSnapshotCodec.appendTopologyEpoch(body, epoch);
        }
        feedBody(body, snap.version());
    }

    private void feedBody(byte[] body, long seq) {
        List<EdgeFrame.SnapshotChunk> chunks = EdgeSnapshotCodec.chunk(body, 4096);
        core.onFrame(new EdgeFrame.SnapshotBegin(seq, chunks.size(), body.length));
        chunks.forEach(core::onFrame);
        core.onFrame(new EdgeFrame.SnapshotEnd(seq));
    }

    private CommitNotification put(long seq, String key, String value) {
        return new CommitNotification(seq, clock.currentTimeMillis(),
                new ConfigDelta(seq - 1, seq, List.of(new ConfigMutation.Put(key, bytes(value)))));
    }

    /** Hydrates at the initial epoch with a view at {@code version}. */
    private void hydrateAtInitialEpoch(long version) {
        core.onFrame(new EdgeFrame.SubscribeOk(version, EdgeFrame.Mode.SNAPSHOT_FIRST));
        feed(snapshot(version, "a", "e1-a", "b", "e1-b"), 0L);
        assertEquals(version, core.cursor());
        assertEquals(WatchCursor.INITIAL_TOPOLOGY_EPOCH, core.topologyEpoch());
    }

    private EdgeClientCore.ConnectionDirective.ReconnectNextEndpoint drainReconnect() {
        EdgeClientCore.ConnectionDirective d = core.pollDirective();
        assertNull(core.pollDirective(), "exactly one directive");
        return assertInstanceOf(EdgeClientCore.ConnectionDirective.ReconnectNextEndpoint.class, d);
    }

    @Test
    void aFreshCoreNamesTheInitialEpochAndSubscribesFromZero() {
        assertEquals(WatchCursor.INITIAL_TOPOLOGY_EPOCH, core.topologyEpoch());
        assertEquals(0L, core.subscribeCursor());
    }

    @Test
    void aFreshCoreAdoptsTheEpochItsHydrationSnapshotNames() {
        core.onFrame(new EdgeFrame.SubscribeOk(5, EdgeFrame.Mode.SNAPSHOT_FIRST));
        feed(snapshot(5, "a", "e2-a"), 2L);

        assertEquals(2L, core.topologyEpoch());
        assertEquals(5L, core.cursor());
        assertEquals(5L, core.subscribeCursor(), "a positioned resume at the adopted epoch");
        assertArrayEquals(bytes("e2-a"), core.get("a").value());
        assertEquals(1, core.topologyEpochChanges());
    }

    @Test
    void aSnapshotNamingANewEpochReplacesTheViewWhateverItsSeq() {
        hydrateAtInitialEpoch(40);

        feed(snapshot(3, "a", "e2-a", "c", "e2-c"), 2L);

        assertEquals(2L, core.topologyEpoch());
        assertEquals(3L, core.cursor(), "the old epoch's cursor is no floor in the new one");
        assertEquals(3L, core.currentVersion());
        assertEquals(0, core.backwardSnapshotsRefused(), "a new epoch's snapshot is not a backward one");
        assertArrayEquals(bytes("e2-a"), core.get("a").value());
        assertArrayEquals(bytes("e2-c"), core.get("c").value());
        assertFalse(core.get("b").found(), "the whole view is replaced: no key of the old epoch survives");
        assertEquals(3L, ((EdgeFrame.CursorAck) sent.get(sent.size() - 1)).seq(),
                "the snapshot is acked at its own seq");
    }

    @Test
    void aSnapshotWithoutAnEpochBelowTheCursorIsStillRefused() {
        hydrateAtInitialEpoch(40);

        feed(snapshot(3, "a", "lagging"), 0L);

        assertEquals(1, core.backwardSnapshotsRefused());
        assertEquals(40L, core.cursor());
        assertArrayEquals(bytes("e1-a"), core.get("a").value());
    }

    @Test
    void onceAdoptedTheNewEpochsPositionsGuardItsLaterSnapshots() {
        hydrateAtInitialEpoch(40);
        feed(snapshot(10, "a", "e2-a"), 2L);

        // The same session's next catch-up snapshot names the same epoch; below the cursor it is a backward one.
        feed(snapshot(7, "a", "older"), 2L);

        assertEquals(1, core.backwardSnapshotsRefused());
        assertEquals(10L, core.cursor());
        assertArrayEquals(bytes("e2-a"), core.get("a").value());
    }

    @Test
    void staleTopologyResubscribesFromZeroAndKeepsServingTheLastCompleteView() {
        hydrateAtInitialEpoch(40);

        core.onFrame(new EdgeFrame.ErrorClose(ErrorCode.STALE_TOPOLOGY, "superseded"));

        var reconnect = drainReconnect();
        assertEquals(0L, reconnect.resumeCursor());
        assertEquals(0L, core.subscribeCursor(), "the next SUBSCRIBE asks from 0");
        assertEquals(WatchCursor.INITIAL_TOPOLOGY_EPOCH, core.topologyEpoch(),
                "the refusal names no epoch; the snapshot does");
        assertEquals(1, core.staleTopologyRefusals());
        // Until a snapshot replaces it, the view is the old epoch's complete state, untouched.
        assertEquals(40L, core.currentVersion());
        assertArrayEquals(bytes("e1-a"), core.get("a").value());
        assertArrayEquals(bytes("e1-b"), core.get("b").value());

        core.onReconnected();
        core.onFrame(new EdgeFrame.SubscribeOk(4, EdgeFrame.Mode.SNAPSHOT_FIRST));
        assertEquals(40L, core.currentVersion(), "SUBSCRIBE_OK alone changes nothing a reader sees");
        feed(snapshot(4, "a", "e3-a"), 3L);

        assertEquals(3L, core.topologyEpoch());
        assertEquals(4L, core.cursor());
        assertEquals(4L, core.subscribeCursor(), "re-hydrated: a reconnect resumes positioned again");
        assertFalse(core.get("b").found());
    }

    @Test
    void staleTopologyAnsweredBySnapshotAtTheSameEpochKeepsTheFloor() {
        hydrateAtInitialEpoch(40);
        core.onFrame(new EdgeFrame.ErrorClose(ErrorCode.STALE_TOPOLOGY, "superseded"));
        drainReconnect();
        core.onReconnected();

        // Another endpoint still at this edge's epoch answers the cursor-0 SUBSCRIBE without a trailer: the
        // cursor's positions are valid there, so the floor still refuses a lagging snapshot.
        core.onFrame(new EdgeFrame.SubscribeOk(30, EdgeFrame.Mode.SNAPSHOT_FIRST));
        feed(snapshot(30, "a", "lagging"), 0L);

        assertEquals(1, core.backwardSnapshotsRefused());
        assertEquals(40L, core.cursor());
        assertEquals(40L, core.subscribeCursor(), "the server serves this epoch: resume positioned");
        assertArrayEquals(bytes("e1-a"), core.get("a").value());
    }

    @Test
    void tailFromZeroAtTheSameEpochEndsTheOwedRehydration() {
        hydrateAtInitialEpoch(40);
        core.onFrame(new EdgeFrame.ErrorClose(ErrorCode.STALE_TOPOLOGY, "superseded"));
        drainReconnect();
        core.onReconnected();

        // Only a server at the epoch the SUBSCRIBE named answers cursor 0 with TAIL (another epoch is always
        // served a snapshot), so the cursor is a position there.
        core.onFrame(new EdgeFrame.SubscribeOk(-1, EdgeFrame.Mode.TAIL));

        assertEquals(40L, core.subscribeCursor());
        assertEquals(40L, core.currentVersion());
    }

    @Test
    void anEpochChangeForgetsThePoisonQuarantineOfTheOldEpoch() {
        hydrateAtInitialEpoch(40);
        core.setApplyFaultInjectorForTest(new EdgeClientCore.ApplyFaultInjector() {
            @Override public void beforeApply(long seq) {
                if (seq == 41) {
                    throw new IllegalStateException("injected apply defect at seq " + seq);
                }
            }
        });
        for (int attempt = 0; attempt < PoisonPillPolicy.DEFAULT_MAX_RETRIES; attempt++) {
            core.onFrame(new EdgeFrame.Notify(List.of(put(41, "a", "poison"))));
            core.pollDirective();
            core.onReconnected();
        }
        assertEquals(41L, policy.quarantinedSeq(), "fixture: seq 41 of epoch 1 is quarantined");
        assertEquals(0L, core.subscribeCursor());

        feed(snapshot(5, "a", "e2-a"), 2L);

        assertEquals(-1L, policy.quarantinedSeq(), "seq 41 of epoch 1 names nothing in epoch 2");
        assertEquals(5L, core.subscribeCursor());
        assertFalse(core.isTerminal());
        // Seq 41 of the new epoch is another delta; it applies like any other.
        core.setApplyFaultInjectorForTest(null);
        for (long seq = 6; seq <= 41; seq++) {
            core.onFrame(new EdgeFrame.Notify(List.of(put(seq, "a", "e2-" + seq))));
        }
        assertEquals(41L, core.cursor());
        assertFalse(core.isTerminal());
    }

    @Test
    void aSnapshotWithAMalformedEpochTlvIsNeverApplied() {
        hydrateAtInitialEpoch(40);
        byte[] body = EdgeSnapshotCodec.serialize(snapshot(50, "a", "bad"));
        byte[] trailer = ByteBuffer.allocate(4 + 4 + 2 + 4 + 4)
                .putInt(0xC0FD7A11).putInt(10).putShort((short) EdgeSnapshotCodec.TOPOLOGY_EPOCH_TLV_TAG)
                .putInt(4).putInt(2).array();
        byte[] withBadTlv = ByteBuffer.allocate(body.length + trailer.length).put(body).put(trailer).array();

        feedBody(withBadTlv, 50);

        assertEquals(40L, core.cursor());
        assertEquals(WatchCursor.INITIAL_TOPOLOGY_EPOCH, core.topologyEpoch());
        assertArrayEquals(bytes("e1-a"), core.get("a").value());
        assertSame(EdgeClientCore.ConnectionDirective.ReconnectNextEndpoint.class,
                core.pollDirective().getClass(), "the refused snapshot goes through the retry ladder");
        assertTrue(policy.retries() >= 1);
    }
}
