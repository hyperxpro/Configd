package io.configd.distribution.fanout;

import io.configd.distribution.CommitNotification;
import io.configd.distribution.FanOutBuffer;
import io.configd.distribution.SnapshotReplaySource;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigMutation;
import io.configd.store.ConfigSigner;
import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 10: the round-9 "a NOTIFY that reached no watch is not in flight" rule
 * ({@code FanOutSessionCore.setNotifyDelivered}, {@code WatchMultiplexSink.lastNotifyDelivered}) must not swallow the
 * one kind of delivery that is not a {@code WATCH_EVENT}: a {@code full_chain_verify} watch is sent every commit as its
 * re-signed NOTIFY (W8-4a), which is data the client acknowledges, so it is in flight and an ack-lag basis like any
 * event. Holds on {@code e46149b}; no round-9 test sent such a watch a commit through a core that asks the probe.
 */
class Verify10NotifyDeliveredPropertyTest {

    private static final int FCV = EdgeFrame.WATCH_FLAG_FULL_CHAIN_VERIFY | EdgeFrame.WATCH_FLAG_SHARD_BOUND
            | EdgeFrame.WATCH_FLAG_SIGNED_BASE | EdgeFrame.WATCH_FLAG_SIGNED_PROGRESS;

    private static final WatchMultiplexSink.Coordinator NO_COORDINATION = new WatchMultiplexSink.Coordinator() {
        @Override
        public void onShardCreated(int gid, long latestSeq, EdgeFrame.Mode mode) {
        }

        @Override
        public boolean onIdleProgress(long serverNowMillis) {
            return true;
        }

        @Override
        public void onWatchTold(long watchId, int gid) {
        }
    };

    /** A leader-signed commit at {@code seq} (epoch = seq), as the state machine emits it. */
    private static CommitNotification leaderSigned(KeyPair kp, long seq) throws Exception {
        List<ConfigMutation> m = List.of(new ConfigMutation.Put("/x" + seq, "v".getBytes(StandardCharsets.UTF_8)));
        byte[] nonce = java.nio.ByteBuffer.allocate(8).putLong(seq).array();
        ConfigDelta unsigned = new ConfigDelta(seq - 1, seq, m, null, seq, nonce);
        byte[] sig = new ConfigSigner(kp).sign(unsigned.signingPayload());
        return new CommitNotification(seq, 1_000L + seq, new ConfigDelta(seq - 1, seq, m, sig, seq, nonce));
    }

    @Test
    void aFullChainWatchsSignedChainIsDataInFlight() throws Exception {
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        FakeClock clock = new FakeClock(1_000L);
        RecordingTransportSink out = new RecordingTransportSink();
        WatchRegistry registry = new WatchRegistry();
        FanOutBuffer buffer = new FanOutBuffer(64);
        WatchMultiplexSink sink = new WatchMultiplexSink(out, registry, 0, NO_COORDINATION);
        FanOutSessionCore core = new FanOutSessionCore(buffer,
                new SnapshotReplaySource(() -> new ConfigSnapshot(HamtMap.empty(), 0L, 0L)), sink,
                FanOutConfig.defaults(), FanOutSessionMetrics.NOOP, clock);
        core.setNotifyDelivered(sink::lastNotifyDelivered); // as FanOutConnectionDriver.buildCore wires it
        sink.setWatchConnection(true);
        sink.setChainSigning(new ServingNodeSigner(new ConfigSigner(kp)), 1L);
        registry.register(new WatchRegistry.WatchEntry(1L, "edge", Set.of(),
                new WatchTarget(0, EdgeFrame.WATCH_TARGET_FULL, "", true), new int[]{0}, 0L, FCV));
        sink.setSnapshotOwner(1L);
        core.onSubscribe(new EdgeFrame.Subscribe(true, List.of(), 0L, -1L, "edge"));
        for (long s = 1; s <= 3; s++) {
            buffer.publish(leaderSigned(kp, s));
            core.tick(clock.now());
        }
        assertEquals(3, out.sentOfType(EdgeFrame.Notify.class).size(), "precondition: the chain was forwarded");
        assertTrue(sink.lastNotifyDelivered(), "a NOTIFY forwarded to a full_chain_verify watch reached it");
        assertEquals(3, core.inFlightFrames(), "the forwarded chain awaits the client's CURSOR_ACK");
        core.onCursorAck(3L);
        assertEquals(0, core.inFlightFrames());
    }
}
