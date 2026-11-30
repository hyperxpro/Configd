package io.configd.distribution.fanout;

import io.configd.distribution.CommitNotification;
import io.configd.distribution.FanOutBuffer;
import io.configd.distribution.SnapshotReplaySource;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.ErrorCode;
import io.configd.distribution.wire.WatchCursor;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigMutation;
import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import io.configd.store.VersionedValue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Verification round 9: one watch connection on the real {@link FanOutConnectionDriver}, driven on the test thread
 * (the test is the session thread and the transport), with a conforming client on the other end. One shard per gid,
 * each with a real ring and store; a bounded outbound queue the client drains at a chosen rate; and a client that
 * acknowledges what a conforming driver acknowledges ({@code WatchSession.sendAck}: the highest position any of its
 * watches holds, from an event, a base's END or a bookmark component), optionally a fixed number of sweeps late (its
 * round trip).
 */
final class Verify9Conn {

    final FakeClock clock = new FakeClock(1_000L);
    final List<ErrorCode> teardowns = new ArrayList<>();
    final FanOutConnectionDriver driver;
    final int[] gids;
    final Map<Integer, FanOutBuffer> rings = new HashMap<>();
    final Map<Integer, ConfigSnapshot> stores = new HashMap<>();
    /** Every frame the client has read, in order. */
    final List<EdgeFrame> read = new ArrayList<>();
    final ArrayDeque<EdgeFrame> queue = new ArrayDeque<>();
    int queueFrames = Integer.MAX_VALUE;
    /** Frames the client reads per sweep (its read rate). */
    int readPerSweep = Integer.MAX_VALUE;
    /** How many sweeps after it holds a position the client's CURSOR_ACK for it reaches the server. */
    int ackDelaySweeps;
    /** False: the client sends no CURSOR_ACK at all (it stopped acknowledging). */
    boolean acking = true;
    final Map<Long, Map<Integer, Long>> held = new HashMap<>();
    private final ArrayDeque<long[]> acksInFlight = new ArrayDeque<>(); // {dueSweep, seq}
    private long lastAckQueued;
    long sweeps;

    Verify9Conn(int shards, long storeSeq, FanOutConfig config, SlowConsumerPolicyConfig policy) {
        this(shards, storeSeq, config, policy, null);
    }

    /** As above; {@code resolver} maps a target to its shards (null: every target covers every shard). */
    Verify9Conn(int shards, long storeSeq, FanOutConfig config, SlowConsumerPolicyConfig policy,
                ShardResolver resolver) {
        gids = new int[shards];
        Map<Integer, io.configd.distribution.CommitNotificationSource> sources = new HashMap<>();
        Map<Integer, io.configd.distribution.ReplaySource> replays = new HashMap<>();
        for (int g = 0; g < shards; g++) {
            gids[g] = g;
            FanOutBuffer ring = new FanOutBuffer(8192);
            if (storeSeq > 0) {
                ring.startAfter(storeSeq);
            }
            rings.put(g, ring);
            HamtMap<String, VersionedValue> data = HamtMap.empty();
            if (storeSeq > 0) {
                data = data.put("/a/g" + g, new VersionedValue(bytes("a" + storeSeq), storeSeq, 0L))
                        .put("/b/g" + g, new VersionedValue(bytes("b" + storeSeq), storeSeq, 0L));
            }
            stores.put(g, new ConfigSnapshot(data, storeSeq, 0L));
            int gg = g;
            sources.put(g, ring);
            replays.put(g, new SnapshotReplaySource(() -> stores.get(gg)));
        }
        TransportSink transport = new TransportSink() {
            @Override
            public boolean offer(EdgeFrame frame) {
                if (queue.size() >= queueFrames) {
                    return false;
                }
                queue.addLast(frame);
                return true;
            }

            @Override
            public void close(ErrorCode code, String message) {
                teardowns.add(code);
            }
        };
        ShardResolver shardsOf = resolver != null ? resolver : t -> gids.clone();
        driver = new FanOutConnectionDriver(sources, replays, gids, shardsOf,
                WatchCursor.INITIAL_TOPOLOGY_EPOCH, transport, config, FanOutSessionMetrics.NOOP, clock,
                new SlowConsumerGovernor(policy, FanOutSessionMetrics.NOOP), "edge-1",
                (code, msg) -> teardowns.add(code), (p, r, t) -> true);
    }

    void create(long watchId, String prefix, boolean initial) {
        int kind = prefix.isEmpty() ? EdgeFrame.WATCH_TARGET_FULL : EdgeFrame.WATCH_TARGET_PREFIX;
        feed(new EdgeFrame.WatchCreate(watchId, 0, kind, bytes(prefix), WatchCursor.fromNow(),
                initial ? EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT : 0));
        held.putIfAbsent(watchId, new HashMap<>());
    }

    /** Creates a from-now watch of one key. */
    void createKey(long watchId, String key) {
        feed(new EdgeFrame.WatchCreate(watchId, 0, EdgeFrame.WATCH_TARGET_KEY, bytes(key), WatchCursor.fromNow(), 0));
        held.putIfAbsent(watchId, new HashMap<>());
    }

    void cancel(long watchId) {
        feed(new EdgeFrame.WatchCancel(watchId));
    }

    void feed(EdgeFrame frame) {
        driver.onInboundFrame(frame);
        driver.drainInboundCommands();
    }

    /** Commits one write of {@code key} to shard {@code g}: the store first, then the ring (as the apply path does). */
    void commit(int g, String key) {
        ConfigSnapshot s = stores.get(g);
        long seq = s.version() + 1;
        byte[] v = bytes("v" + seq);
        stores.put(g, new ConfigSnapshot(s.data().put(key, new VersionedValue(v, seq, 0L)), seq, 0L));
        rings.get(g).publish(new CommitNotification(seq, clock.now(), new ConfigDelta(seq - 1, seq,
                List.of(new ConfigMutation.Put(key, v)))));
    }

    /** One session sweep {@code ms} after the last, then the client reads and acknowledges. */
    void sweep(long ms) {
        clock.advance(ms);
        driver.drainInboundCommands();
        driver.maybeReauthorizeWatches();
        driver.sweep(clock.now());
        sweeps++;
        clientReads();
        clientAcks();
    }

    private void clientReads() {
        int n = 0;
        while (!queue.isEmpty() && n < readPerSweep) {
            EdgeFrame f = queue.pollFirst();
            read.add(f);
            n++;
            switch (f) {
                case EdgeFrame.WatchEvent e -> hold(e.watchId(), e.gid(), e.s());
                case EdgeFrame.WatchSnapshotEnd e -> hold(e.watchId(), e.gid(), e.snapshotSeq());
                case EdgeFrame.WatchProgress p -> {
                    for (WatchCursor.Component c : p.cursor().components()) {
                        hold(p.watchId(), c.gid(), c.s());
                    }
                }
                default -> {
                }
            }
        }
    }

    private void hold(long watchId, int gid, long s) {
        Map<Integer, Long> h = held.computeIfAbsent(watchId, k -> new HashMap<>());
        h.merge(gid, s, Math::max);
        long max = 0;
        for (long v : h.values()) {
            max = Math.max(max, v);
        }
        if (acking && max > lastAckQueued) {
            lastAckQueued = max;
            acksInFlight.addLast(new long[]{sweeps + ackDelaySweeps, max});
        }
    }

    private void clientAcks() {
        while (!acksInFlight.isEmpty() && acksInFlight.peekFirst()[0] <= sweeps) {
            feed(new EdgeFrame.CursorAck(acksInFlight.pollFirst()[1]));
        }
    }

    long count(java.util.function.Predicate<EdgeFrame> p) {
        return read.stream().filter(p).count() + queue.stream().filter(p).count();
    }

    long demotionNotices() {
        return count(f -> f instanceof EdgeFrame.ErrorClose ec && ec.code() == ErrorCode.DEMOTED_TO_CATCHUP);
    }

    long progressFor(long watchId) {
        return count(f -> f instanceof EdgeFrame.WatchProgress p && p.watchId() == watchId);
    }

    long basesFor(long watchId) {
        return count(f -> f instanceof EdgeFrame.WatchSnapshotEnd e && e.watchId() == watchId);
    }

    static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
