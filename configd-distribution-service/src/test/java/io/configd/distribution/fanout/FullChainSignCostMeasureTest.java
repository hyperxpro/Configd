package io.configd.distribution.fanout;

import io.configd.distribution.CommitNotification;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.ErrorCode;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigMutation;
import io.configd.store.ConfigSigner;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Red-team measurement (not a gate): the per-commit server CPU a full_chain_verify + shard_bound connection costs
 * (one Ed25519 re-sign per delta) versus the per-commit cost of what an ordinary connection may already legally
 * hold (1 match-all watch, and the per-connection cap of MAX_LIVE_WATCHES_PER_CONNECTION match-all watches). The
 * delegate encodes every frame, as the real transport would. Arms are warmed and alternated. Off by default;
 * run with {@code -Dconfigd.measure.fcvCost=true -Dtest=FullChainSignCostMeasureTest}.
 */
class FullChainSignCostMeasureTest {

    private static final int ROUNDS = 5;
    private static final int OFFERS = 2_000;

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "configd.measure.fcvCost", matches = "true")
    void measure() throws Exception {
        ConfigSigner signer = new ConfigSigner(KeyPairGenerator.getInstance("Ed25519").generateKeyPair());
        Arm fcv = new Arm("fcv shard_bound, 1 watch", signer, 1, true);
        Arm one = new Arm("trusted-edge, 1 FULL watch", null, 1, false);
        Arm cap = new Arm("trusted-edge, " + FanOutConnectionDriver.MAX_LIVE_WATCHES_PER_CONNECTION
                + " FULL watches", null, FanOutConnectionDriver.MAX_LIVE_WATCHES_PER_CONNECTION, false);
        List<Arm> arms = List.of(fcv, one, cap);
        for (Arm a : arms) {
            a.run(OFFERS); // warm
        }
        for (int r = 0; r < ROUNDS; r++) {
            for (Arm a : arms) {
                a.record(a.run(OFFERS));
            }
        }
        StringBuilder sb = new StringBuilder("\n[fcv-cost] env: ").append(Runtime.getRuntime().availableProcessors())
                .append(" cpus, ").append(System.getProperty("java.version")).append(", rounds=").append(ROUNDS)
                .append(" x offers=").append(OFFERS).append('\n');
        for (Arm a : arms) {
            sb.append(String.format("[fcv-cost] %-42s median %8.2f us/commit  (bytes/commit %d)%n", a.name,
                    a.medianNanos() / 1000.0, a.bytesPerCommit));
        }
        sb.append(String.format("[fcv-cost] ratio fcv / 1-watch = %.1fx ; fcv / per-connection cap = %.3fx%n",
                fcv.medianNanos() / one.medianNanos(), fcv.medianNanos() / cap.medianNanos()));
        System.out.println(sb);
        assertTrue(fcv.medianNanos() > 0);
    }

    private static final class Arm {
        final String name;
        final WatchMultiplexSink sink;
        final long[] samples = new long[ROUNDS];
        int n;
        long seq;
        long bytesPerCommit;
        long bytes;

        Arm(String name, ConfigSigner signer, int watches, boolean fullChain) {
            this.name = name;
            WatchRegistry registry = new WatchRegistry();
            TransportSink delegate = new TransportSink() {
                @Override
                public boolean offer(EdgeFrame frame) {
                    bytes += EdgeFrameCodec.encode(frame, EdgeFrameCodec.EDGE_WIRE_VERSION_V2).length;
                    return true;
                }

                @Override
                public void close(ErrorCode code, String message) {
                }
            };
            sink = new WatchMultiplexSink(delegate, registry, 0, new WatchMultiplexSink.Coordinator() {
                @Override
                public void onShardCreated(int gid, long latestSeq, EdgeFrame.Mode mode) {
                }

                @Override
                public boolean onIdleProgress(long serverNowMillis) {
                    return true;
                }
            });
            sink.setWatchConnection(true);
            sink.setChainSigning(signer, 1L);
            int flags = fullChain ? EdgeFrame.WATCH_FLAG_FULL_CHAIN_VERIFY | EdgeFrame.WATCH_FLAG_SIGNED_BASE
                    | EdgeFrame.WATCH_FLAG_SHARD_BOUND : 0;
            for (int i = 1; i <= watches; i++) {
                registry.register(new WatchRegistry.WatchEntry(i, "edge", Set.of(),
                        new WatchTarget(0, EdgeFrame.WATCH_TARGET_FULL, "", fullChain), new int[]{0}, 0L, flags));
            }
        }

        long run(int offers) {
            bytes = 0;
            long t0 = System.nanoTime();
            for (int i = 0; i < offers; i++) {
                seq++;
                ConfigDelta d = new ConfigDelta(seq - 1, seq, List.of(new ConfigMutation.Put("/app/k" + (seq % 64),
                        ("value-" + seq).getBytes(StandardCharsets.UTF_8))), new byte[64], seq, new byte[8]);
                sink.offer(new EdgeFrame.Notify(List.of(new CommitNotification(seq, 1_000L + seq, d))));
            }
            long dt = System.nanoTime() - t0;
            bytesPerCommit = bytes / offers;
            return dt / offers;
        }

        void record(long nsPerOffer) {
            samples[n++] = nsPerOffer;
        }

        double medianNanos() {
            long[] s = java.util.Arrays.copyOf(samples, n);
            java.util.Arrays.sort(s);
            return s[s.length / 2];
        }
    }
}
