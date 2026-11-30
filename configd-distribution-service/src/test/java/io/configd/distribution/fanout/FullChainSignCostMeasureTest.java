package io.configd.distribution.fanout;

import io.configd.distribution.CommitNotification;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.ErrorCode;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigMutation;
import io.configd.store.ConfigSigner;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Red-team measurement (not a gate): the per-commit, per-connection server CPU of a full_chain_verify + shard_bound
 * connection versus what an ordinary connection may already legally hold (1 match-all watch, and the per-connection
 * cap of MAX_LIVE_WATCHES_PER_CONNECTION match-all watches). The shard-bound re-signature has nothing
 * connection-specific in it, so N connections share one {@link ServingNodeSigner} and its cache: the first pays one
 * verify + one sign per commit, the rest a cache hit. The delegate encodes every frame, as the real transport would;
 * leader signing (the state machine's cost) happens before timing. Arms are warmed and alternated. Off by default;
 * run with {@code -Dconfigd.measure.fcvCost=true -Dtest=FullChainSignCostMeasureTest}.
 */
class FullChainSignCostMeasureTest {

    private static final int ROUNDS = 5;
    private static final int OFFERS = 2_000;
    private static final int SHARED_CONNECTIONS = 16;

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "configd.measure.fcvCost", matches = "true")
    void measure() throws Exception {
        ConfigSigner key = new ConfigSigner(KeyPairGenerator.getInstance("Ed25519").generateKeyPair());
        List<CommitNotification> commits = leaderSignedCommits(key, OFFERS * (ROUNDS + 1));
        Arm fcv1 = new Arm("fcv shard_bound, 1 connection", new ServingNodeSigner(key), 1, true, 1, commits);
        Arm fcvN = new Arm("fcv shard_bound, " + SHARED_CONNECTIONS + " connections (per conn)",
                new ServingNodeSigner(key), 1, true, SHARED_CONNECTIONS, commits);
        Arm one = new Arm("trusted-edge, 1 FULL watch", null, 1, false, 1, commits);
        Arm cap = new Arm("trusted-edge, " + FanOutConnectionDriver.MAX_LIVE_WATCHES_PER_CONNECTION
                + " FULL watches", null, FanOutConnectionDriver.MAX_LIVE_WATCHES_PER_CONNECTION, false, 1, commits);
        List<Arm> arms = List.of(fcv1, fcvN, one, cap);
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
            sb.append(String.format("[fcv-cost] %-48s median %9.2f us/commit  (bytes/commit %d)%n", a.name,
                    a.medianNanos() / 1000.0, a.bytesPerCommit));
        }
        sb.append(String.format("[fcv-cost] ratio fcv(1 conn) / 1-watch = %.1fx ; fcv(per conn of %d) / 1-watch ="
                        + " %.1fx ; fcv(1 conn) / fcv(per conn of %d) = %.1fx%n",
                fcv1.medianNanos() / one.medianNanos(), SHARED_CONNECTIONS, fcvN.medianNanos() / one.medianNanos(),
                SHARED_CONNECTIONS, fcv1.medianNanos() / fcvN.medianNanos()));
        System.out.println(sb);
        assertTrue(fcvN.medianNanos() < fcv1.medianNanos(), "sharing the signer must make extra connections cheaper");
    }

    private static List<CommitNotification> leaderSignedCommits(ConfigSigner key, int n) throws Exception {
        List<CommitNotification> out = new ArrayList<>(n);
        for (long seq = 1; seq <= n; seq++) {
            List<ConfigMutation> m = List.of(new ConfigMutation.Put("/app/k" + (seq % 64),
                    ("value-" + seq).getBytes(StandardCharsets.UTF_8)));
            byte[] nonce = ByteBuffer.allocate(8).putLong(seq).array();
            ConfigDelta unsigned = new ConfigDelta(seq - 1, seq, m, null, seq, nonce);
            out.add(new CommitNotification(seq, 1_000L + seq,
                    new ConfigDelta(seq - 1, seq, m, key.sign(unsigned.signingPayload()), seq, nonce)));
        }
        return out;
    }

    private static final class Arm {
        final String name;
        final List<WatchMultiplexSink> sinks = new ArrayList<>();
        final List<CommitNotification> commits;
        final long[] samples = new long[ROUNDS];
        int n;
        int next;
        long bytesPerCommit;
        long bytes;

        Arm(String name, ServingNodeSigner signer, int watches, boolean fullChain, int connections,
            List<CommitNotification> commits) {
            this.name = name;
            this.commits = commits;
            for (int c = 0; c < connections; c++) {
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
                WatchMultiplexSink sink = new WatchMultiplexSink(delegate, registry, 0,
                        new WatchMultiplexSink.Coordinator() {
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
                        });
                sink.setWatchConnection(true);
                sink.setChainSigning(signer, 1L);
                int flags = fullChain ? EdgeFrame.WATCH_FLAG_FULL_CHAIN_VERIFY | EdgeFrame.WATCH_FLAG_SIGNED_BASE
                        | EdgeFrame.WATCH_FLAG_SHARD_BOUND | EdgeFrame.WATCH_FLAG_SIGNED_PROGRESS : 0;
                for (int i = 1; i <= watches; i++) {
                    registry.register(new WatchRegistry.WatchEntry(i, "edge", Set.of(),
                            new WatchTarget(0, EdgeFrame.WATCH_TARGET_FULL, "", fullChain), new int[]{0}, 0L, flags));
                }
                sinks.add(sink);
            }
        }

        /** Nanoseconds per commit per connection. */
        long run(int offers) {
            bytes = 0;
            long t0 = System.nanoTime();
            for (int i = 0; i < offers; i++) {
                EdgeFrame.Notify notify = new EdgeFrame.Notify(List.of(commits.get(next++)));
                for (WatchMultiplexSink sink : sinks) {
                    sink.offer(notify);
                }
            }
            long dt = System.nanoTime() - t0;
            bytesPerCommit = bytes / offers / sinks.size();
            return dt / offers / sinks.size();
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
