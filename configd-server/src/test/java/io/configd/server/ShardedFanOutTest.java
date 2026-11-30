package io.configd.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.configd.common.Clock;
import io.configd.distribution.CommitNotification;
import io.configd.distribution.CommitNotificationSource.Result;
import io.configd.distribution.FanOutBuffer;
import io.configd.distribution.ReplaySource;
import io.configd.distribution.SnapshotReplaySource;
import io.configd.distribution.StateMachineReplaySource;
import io.configd.distribution.fanout.FanOutConfig;
import io.configd.distribution.fanout.FanOutSessionCore;
import io.configd.distribution.fanout.FanOutSessionMetrics;
import io.configd.distribution.fanout.TransportSink;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.ErrorCode;
import io.configd.observability.MetricsRegistry;
import io.configd.store.CommandCodec;
import io.configd.store.Compactor;
import io.configd.store.ConfigStateMachine;
import io.configd.store.VersionedConfigStore;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

/**
 * The N-way fan-out merge proof. Drives the real production helper
 * {@link ConfigdServer#registerShardedFanOut} - one {@link FanOutBuffer} + {@link Compactor} per shard,
 * each fed by its group's commit listener - and checks four properties:
 *
 * <ul>
 *   <li><b>N=1 byte-identity foundation</b> - a single shard builds exactly one buffer + compactor for
 *       the primary group, and the listener publishes the same per-commit notification as the
 *       single-buffer wiring.</li>
 *   <li><b>Per-shard isolation</b> - a committed write to shard k lands in shard k's buffer only; a
 *       sibling shard's buffer never sees it.</li>
 *   <li><b>Per-shard monotonicity through the merge</b> - each shard's buffer yields a strictly
 *       ascending, contiguous, per-shard seq run (no lost/dup/reordered-within-shard), and the seqs are
 *       independent per shard: there is no fabricated cross-shard global order.</li>
 *   <li><b>Thread-safety</b> - N threads (one per group, the owner-thread model) publishing concurrently
 *       to their own buffers cause no corruption (single-writer per buffer holds under real
 *       concurrency).</li>
 * </ul>
 */
class ShardedFanOutTest {

    /** Matches the production {@code ConfigdServer.FANOUT_BUFFER_CAPACITY}. */
    private static final int CAP = 10_000;

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static List<ConfigdServer.RaftGroupRuntime> runtimes(int n) {
        List<ConfigdServer.RaftGroupRuntime> rts = new ArrayList<>(n);
        for (int gid = 0; gid < n; gid++) {
            VersionedConfigStore store = new VersionedConfigStore();
            ConfigStateMachine sm = new ConfigStateMachine(store);
            rts.add(new ConfigdServer.RaftGroupRuntime(gid, null, null, store, sm, null, null, null));
        }
        return rts;
    }

    private static MetricsRegistry.Counter droppedCounter() {
        return new MetricsRegistry().counter("fanout.buffer.dropped");
    }

    private static List<CommitNotification> drain(FanOutBuffer buffer) {
        Result r = buffer.readSince(0);
        assertFalse(r.isGap(), "buffer should not GAP within capacity");
        return ((Result.Ok) r).notifications();
    }

    @Test
    void n1BuildsExactlyOnePrimaryBufferAndCompactorAndPublishesEachCommit() {
        List<ConfigdServer.RaftGroupRuntime> rts = runtimes(1);
        ConfigdServer.ShardedFanOut fan =
                ConfigdServer.registerShardedFanOut(rts, Clock.system(), droppedCounter(), CAP);

        assertEquals(1, fan.buffers().size(), "N=1 builds exactly one buffer");
        assertEquals(1, fan.compactors().size(), "N=1 builds exactly one compactor");
        assertTrue(fan.buffers().containsKey(0), "the one buffer is keyed by the primary gid 0");

        ConfigStateMachine sm = rts.get(0).stateMachine();
        sm.apply(1, 1, CommandCodec.encodePut("alpha", bytes("v0")));
        sm.apply(2, 1, CommandCodec.encodePut("beta", bytes("v1")));

        List<CommitNotification> out = drain(fan.buffers().get(0));
        assertEquals(2, out.size(), "both commits published to the primary buffer");
        assertEquals(1, out.get(0).seq());
        assertEquals(2, out.get(1).seq());
        assertEquals(2, fan.compactors().get(0).snapshotCount());
    }

    /**
     * RFC 02 W6-1 / W6-3 across a restart: the buffer starts empty over a store restored at 2, so a cursor below 2
     * must GAP to a snapshot (never TAIL past commits only the store holds), and the node reports 2 as its frontier.
     */
    @Test
    void aBufferBuiltOverARestoredStoreGapsCursorsBelowTheRestoredVersion() {
        List<ConfigdServer.RaftGroupRuntime> rts = runtimes(1);
        ConfigStateMachine sm = rts.get(0).stateMachine();
        sm.apply(1, 1, CommandCodec.encodePut("alpha", bytes("v1")));
        sm.apply(2, 1, CommandCodec.encodePut("beta", bytes("v2"))); // restored before the fan-out is wired

        FanOutBuffer buffer = ConfigdServer.registerShardedFanOut(rts, Clock.system(), droppedCounter(), CAP)
                .buffers().get(0);

        assertTrue(buffer.readSince(0).isGap(), "cursor 0 against a store at 2 must snapshot");
        assertTrue(buffer.readSince(1).isGap(), "commit 2 is in the store, not the ring");
        assertFalse(buffer.readSince(2).isGap(), "a cursor at the restored version tails");
        assertEquals(2L, buffer.latestSeq());

        sm.apply(3, 1, CommandCodec.encodePut("gamma", bytes("v3")));
        assertEquals(List.of(3L), ((Result.Ok) buffer.readSince(2)).notifications().stream()
                .map(CommitNotification::seq).toList());
    }

    /** An InstallSnapshot moves the store without a per-commit notification: the ring must not bridge the jump. */
    @Test
    void anInstalledSnapshotRaisesTheBufferFloor() {
        List<ConfigdServer.RaftGroupRuntime> leader = runtimes(1);
        ConfigStateMachine leaderSm = leader.get(0).stateMachine();
        for (long i = 1; i <= 5; i++) {
            leaderSm.apply(i, 1, CommandCodec.encodePut("k" + i, bytes("v" + i)));
        }
        byte[] snapshotAt5 = leaderSm.snapshot();

        List<ConfigdServer.RaftGroupRuntime> follower = runtimes(1);
        ConfigStateMachine sm = follower.get(0).stateMachine();
        FanOutBuffer buffer = ConfigdServer.registerShardedFanOut(follower, Clock.system(), droppedCounter(), CAP)
                .buffers().get(0);
        sm.apply(1, 1, CommandCodec.encodePut("k1", bytes("v1")));
        sm.restoreSnapshot(snapshotAt5);

        assertTrue(buffer.readSince(1).isGap(), "commits 2..5 arrived by snapshot, not through the ring");
        assertFalse(buffer.readSince(5).isGap());
        assertEquals(5L, buffer.latestSeq());
    }

    /**
     * RFC 02 W5-10a / W6-1 on the production wiring: a follower whose ring never recorded a commit installs a
     * snapshot at 5. The state machine swaps its store first and raises the ring's floor in a snapshot listener, so a
     * session subscribing in between sees an empty ring with no floor over a store at 5. Its base request must still
     * be a snapshot at 5, never TAIL at 0 (which a client applies as the shard's empty base). The session runs inside
     * a listener registered ahead of the fan-out's, which is exactly that window.
     */
    @Test
    void aBaseRequestBetweenTheInstallAndTheFloorRaiseIsASnapshotOfTheStore() {
        List<ConfigdServer.RaftGroupRuntime> leader = runtimes(1);
        ConfigStateMachine leaderSm = leader.get(0).stateMachine();
        for (long i = 1; i <= 5; i++) {
            leaderSm.apply(i, 1, CommandCodec.encodePut("k" + i, bytes("v" + i)));
        }
        byte[] snapshotAt5 = leaderSm.snapshot();

        List<ConfigdServer.RaftGroupRuntime> follower = runtimes(1);
        ConfigStateMachine sm = follower.get(0).stateMachine();
        AtomicReference<FanOutBuffer> ring = new AtomicReference<>();
        AtomicReference<String> inWindow = new AtomicReference<>();
        List<EdgeFrame> sent = new ArrayList<>();
        sm.addSnapshotListener(() -> {
            FanOutBuffer b = ring.get();
            inWindow.set("floor=" + b.historyFloor() + " ring=" + b.latestSeq() + " store="
                    + sm.store().currentVersion());
            TransportSink sink = new TransportSink() {
                @Override
                public boolean offer(EdgeFrame frame) {
                    return sent.add(frame);
                }

                @Override
                public void close(ErrorCode code, String message) {
                }
            };
            new FanOutSessionCore(b, new StateMachineReplaySource(sm::signedSnapshot), sink, FanOutConfig.defaults(),
                    FanOutSessionMetrics.NOOP, Clock.system())
                    .onSubscribe(new EdgeFrame.Subscribe(true, List.of(), 0L, -1L, "edge-1"));
        });
        ring.set(ConfigdServer.registerShardedFanOut(follower, Clock.system(), droppedCounter(), CAP)
                .buffers().get(0));
        sm.restoreSnapshot(snapshotAt5);

        assertEquals("floor=0 ring=-1 store=5", inWindow.get(), "precondition: the session ran in the window");
        EdgeFrame.SubscribeOk ok = (EdgeFrame.SubscribeOk) sent.get(0);
        assertEquals(EdgeFrame.Mode.SNAPSHOT_FIRST, ok.mode(), "a shard holding data at 5 was answered " + ok);
        assertEquals(5L, ok.latestSeq());
        assertEquals(5L, ring.get().historyFloor(), "and the floor rose after it");
    }

    @Test
    void perShardCommitsLandInTheirOwnBufferOnly() {
        int n = 4;
        List<ConfigdServer.RaftGroupRuntime> rts = runtimes(n);
        ConfigdServer.ShardedFanOut fan =
                ConfigdServer.registerShardedFanOut(rts, Clock.system(), droppedCounter(), CAP);
        assertEquals(n, fan.buffers().size());

        for (int gid = 0; gid < n; gid++) {
            rts.get(gid).stateMachine().apply(1, 1, CommandCodec.encodePut("k" + gid, bytes("v" + gid)));
        }

        for (int gid = 0; gid < n; gid++) {
            List<CommitNotification> out = drain(fan.buffers().get(gid));
            assertEquals(1, out.size(), "shard " + gid + " buffer holds exactly its own commit");
            String key = onlyKey(out.get(0));
            assertEquals("k" + gid, key, "shard " + gid + " buffer must hold ONLY its own key (no leak)");
        }
    }

    @Test
    void perShardSequenceIsMonotonicAndIndependentAcrossShards() {
        int n = 3;
        int writesPerShard = 50;
        List<ConfigdServer.RaftGroupRuntime> rts = runtimes(n);
        ConfigdServer.ShardedFanOut fan =
                ConfigdServer.registerShardedFanOut(rts, Clock.system(), droppedCounter(), CAP);

        for (int gid = 0; gid < n; gid++) {
            ConfigStateMachine sm = rts.get(gid).stateMachine();
            for (int i = 1; i <= writesPerShard; i++) {
                sm.apply(i, 1, CommandCodec.encodePut("g" + gid + ".k" + i, bytes("v" + i)));
            }
        }

        for (int gid = 0; gid < n; gid++) {
            List<CommitNotification> out = drain(fan.buffers().get(gid));
            assertEquals(writesPerShard, out.size(), "shard " + gid + " retained every commit");
            // Strictly ascending, contiguous, starting at 1 - per-shard monotonicity, no dup/gap/reorder.
            for (int i = 0; i < out.size(); i++) {
                assertEquals(i + 1L, out.get(i).seq(),
                        "shard " + gid + " seq must be the contiguous per-shard sequence");
            }
        }

        // No fabricated cross-shard global order: every shard's sequence independently starts at 1 and
        // runs 1..M, i.e. seq=1 exists in all N buffers simultaneously. A global merge sequence would
        // have made these disjoint.
        for (int gid = 0; gid < n; gid++) {
            assertEquals(1L, drain(fan.buffers().get(gid)).get(0).seq(),
                    "shard " + gid + " sequence is independent (per-shard), not a global counter");
        }
    }

    @Test
    void perShardReplaySourceFloorIsThatShardsVersion() {
        int n = 3;
        List<ConfigdServer.RaftGroupRuntime> rts = runtimes(n);
        ConfigdServer.registerShardedFanOut(rts, Clock.system(), droppedCounter(), CAP);

        // Different number of commits per shard -> distinct per-shard replay floors.
        for (int gid = 0; gid < n; gid++) {
            ConfigStateMachine sm = rts.get(gid).stateMachine();
            for (int i = 1; i <= gid + 1; i++) {
                sm.apply(i, 1, CommandCodec.encodePut("g" + gid + ".k" + i, bytes("v")));
            }
        }
        for (int gid = 0; gid < n; gid++) {
            ReplaySource replay = new SnapshotReplaySource(rts.get(gid).configStore()::snapshot);
            assertEquals(gid + 1L, replay.replayFromSnapshot().seq(),
                    "shard " + gid + " replay floor is its OWN per-shard version (a cursor vector, "
                            + "not a global snapshot)");
        }
    }

    @Test
    void concurrentPerShardPublishHasNoCorruption() throws Exception {
        int n = 8;
        int writesPerShard = 2_000; // well within CAP so nothing is evicted - every commit must survive
        assertTrue(writesPerShard <= CAP, "test invariant: no eviction expected");
        List<ConfigdServer.RaftGroupRuntime> rts = runtimes(n);
        ConfigdServer.ShardedFanOut fan =
                ConfigdServer.registerShardedFanOut(rts, Clock.system(), droppedCounter(), CAP);

        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(n);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        List<Thread> threads = new ArrayList<>(n);
        for (int gid = 0; gid < n; gid++) {
            final int g = gid;
            // One thread per group is the owner-thread model: each state machine (and thus its buffer)
            // is driven by exactly one thread, so the property under test is the genuine
            // single-writer-per-buffer design under real cross-buffer concurrency. The assertOwnerThread
            // tripwire itself is inert here (these state machines use the NOOP invariant checker), so
            // this test proves no-corruption, not the tripwire; the tripwire's non-vacuity is proven
            // elsewhere with live multi-owner simulations.
            Thread t = new Thread(() -> {
                try {
                    start.await();
                    ConfigStateMachine sm = rts.get(g).stateMachine();
                    for (int i = 1; i <= writesPerShard; i++) {
                        sm.apply(i, 1, CommandCodec.encodePut("g" + g + ".k" + i, bytes("v" + i)));
                    }
                } catch (Throwable th) {
                    failure.compareAndSet(null, th);
                } finally {
                    done.countDown();
                }
            }, "owner-" + gid);
            threads.add(t);
            t.start();
        }
        start.countDown();
        assertTrue(done.await(60, TimeUnit.SECONDS), "all owner threads finished");
        for (Thread t : threads) {
            t.join(TimeUnit.SECONDS.toMillis(10));
        }
        assertEquals(null, failure.get(), "no owner thread threw");

        for (int gid = 0; gid < n; gid++) {
            List<CommitNotification> out = drain(fan.buffers().get(gid));
            assertEquals(writesPerShard, out.size(),
                    "shard " + gid + " buffer lost/duplicated no commit under concurrency");
            for (int i = 0; i < out.size(); i++) {
                assertEquals(i + 1L, out.get(i).seq(), "shard " + gid + " seq " + (i + 1) + " intact");
            }
        }
    }

    @Test
    void sharedDroppedCounterAggregatesAcrossShards() {
        int n = 3;
        int smallCap = 4;
        int writesPerShard = 10;
        List<ConfigdServer.RaftGroupRuntime> rts = runtimes(n);
        MetricsRegistry.Counter dropped = droppedCounter();
        ConfigdServer.ShardedFanOut fan =
                ConfigdServer.registerShardedFanOut(rts, Clock.system(), dropped, smallCap);

        for (int gid = 0; gid < n; gid++) {
            ConfigStateMachine sm = rts.get(gid).stateMachine();
            for (int i = 1; i <= writesPerShard; i++) {
                sm.apply(i, 1, CommandCodec.encodePut("g" + gid + ".k" + i, bytes("v")));
            }
        }

        long expectedPerShard = writesPerShard - smallCap;
        for (int gid = 0; gid < n; gid++) {
            assertEquals(expectedPerShard, fan.buffers().get(gid).droppedTotal(),
                    "shard " + gid + " evicted independently (its own drop-amplification)");
        }
        assertEquals(expectedPerShard * n, dropped.get(),
                "the shared fanout.buffer.dropped counter is the AGGREGATE across shards");
    }

    private static String onlyKey(CommitNotification n) {
        assertEquals(1, n.delta().mutations().size(), "one mutation per single-key commit");
        return switch (n.delta().mutations().get(0)) {
            case io.configd.store.ConfigMutation.Put p -> p.key();
            case io.configd.store.ConfigMutation.Delete d -> d.key();
        };
    }
}
