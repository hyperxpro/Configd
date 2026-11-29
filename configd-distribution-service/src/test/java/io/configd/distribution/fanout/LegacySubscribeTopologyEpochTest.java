package io.configd.distribution.fanout;

import io.configd.distribution.CommitNotificationSource;
import io.configd.distribution.FanOutBuffer;
import io.configd.distribution.ReplaySource;
import io.configd.distribution.SnapshotReplaySource;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeSnapshotCodec;
import io.configd.distribution.wire.ErrorCode;
import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import io.configd.store.VersionedValue;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RFC 06 F5-3 / RFC 07 E3-1 on the subscribe plane, at a node whose topology epoch is 2: a positioned SUBSCRIBE from
 * another epoch is refused STALE_TOPOLOGY; a cursor-0 one is the re-hydration that refusal asks for, so it is served
 * with a snapshot (even of an empty store) that names epoch 2 in its F7-2 TLV 0x0003. A SUBSCRIBE at the node's own
 * epoch is unchanged: no trailer, and TAIL from an empty store.
 */
class LegacySubscribeTopologyEpochTest {

    private static final long NODE_EPOCH = 2L;

    private final FakeClock clock = new FakeClock(1_000L);
    private final RecordingTransportSink out = new RecordingTransportSink();
    private final List<ErrorCode> teardowns = new ArrayList<>();

    private FanOutConnectionDriver driver(ConfigSnapshot store) {
        FanOutBuffer buffer = new FanOutBuffer(64);
        buffer.startAfter(store.version()); // a node booted over this store
        Map<Integer, CommitNotificationSource> sources = Map.of(0, buffer);
        Map<Integer, ReplaySource> replays = Map.of(0, new SnapshotReplaySource(() -> store));
        SlowConsumerGovernor gov =
                new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), FanOutSessionMetrics.NOOP);
        return new FanOutConnectionDriver(sources, replays, new int[]{0}, t -> new int[]{0}, NODE_EPOCH, out,
                FanOutConfig.defaults(), FanOutSessionMetrics.NOOP, clock, gov, "edge-1",
                (c, m) -> teardowns.add(c), null);
    }

    private void feed(FanOutConnectionDriver d, EdgeFrame.Subscribe sub) {
        d.onInboundFrame(sub);
        d.drainInboundCommands();
        for (int i = 0; i < 4; i++) {
            d.sweep(clock.now());
        }
    }

    private static EdgeFrame.Subscribe subscribe(long epoch, long cursor) {
        return new EdgeFrame.Subscribe(true, List.of(), epoch, cursor, -1L, "edge-1", false);
    }

    private static ConfigSnapshot storeAt(long version, String key, String value) {
        HamtMap<String, VersionedValue> data = HamtMap.<String, VersionedValue>empty()
                .put(key, new VersionedValue(value.getBytes(StandardCharsets.UTF_8), version, 0L));
        return new ConfigSnapshot(data, version, 0L);
    }

    private byte[] snapshotBody() {
        return EdgeSnapshotCodec.reassemble(out.sentOfType(EdgeFrame.SnapshotChunk.class));
    }

    @Test
    void aPositionedSubscribeFromAnotherEpochIsRefused() {
        feed(driver(storeAt(3, "/a", "1")), subscribe(1L, 3L));
        assertEquals(List.of(ErrorCode.STALE_TOPOLOGY), teardowns);
        assertTrue(out.sent().isEmpty(), "zero frames precede the refusal");
    }

    @Test
    void aCursorZeroSubscribeFromAnotherEpochIsServedASnapshotNamingTheNodeEpoch() {
        feed(driver(storeAt(3, "/a", "1")), subscribe(1L, 0L));
        assertTrue(teardowns.isEmpty(), "served, not refused: " + teardowns);
        assertEquals(EdgeFrame.Mode.SNAPSHOT_FIRST, out.sentOfType(EdgeFrame.SubscribeOk.class).get(0).mode());
        EdgeSnapshotCodec.Parsed parsed = EdgeSnapshotCodec.deserializeWithTrailer(snapshotBody());
        assertEquals(NODE_EPOCH, parsed.topologyEpoch());
        assertEquals(3L, parsed.snapshot().version());
        assertTrue(parsed.snapshot().containsKey("/a"));
        assertEquals(parsed.snapshot().data().size(), EdgeSnapshotCodec.deserialize(snapshotBody()).data().size(),
                "a reader that predates the tag decodes the same entries");
    }

    @Test
    void anEmptyStoreStillSendsTheEpochNamingSnapshot() {
        feed(driver(ConfigSnapshot.EMPTY), subscribe(1L, 0L));
        assertEquals(EdgeFrame.Mode.SNAPSHOT_FIRST, out.sentOfType(EdgeFrame.SubscribeOk.class).get(0).mode(),
                "a TAIL would leave the driver without the epoch and its old view unreplaced");
        assertEquals(NODE_EPOCH, EdgeSnapshotCodec.deserializeWithTrailer(snapshotBody()).topologyEpoch());
    }

    @Test
    void aSubscribeAtTheNodeEpochIsUnchanged() {
        feed(driver(storeAt(3, "/a", "1")), subscribe(NODE_EPOCH, 0L));
        assertEquals(EdgeSnapshotCodec.TrailerForm.NONE,
                EdgeSnapshotCodec.deserializeWithTrailer(snapshotBody()).form(), "trailer-less, as before");

        out.clear();
        feed(driver(ConfigSnapshot.EMPTY), subscribe(NODE_EPOCH, 0L));
        assertEquals(EdgeFrame.Mode.TAIL, out.sentOfType(EdgeFrame.SubscribeOk.class).get(0).mode());
    }
}
