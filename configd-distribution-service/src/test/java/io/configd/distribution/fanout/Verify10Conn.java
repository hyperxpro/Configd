package io.configd.distribution.fanout;

import io.configd.distribution.CommitNotification;
import io.configd.distribution.FanOutBuffer;
import io.configd.distribution.SnapshotReplaySource;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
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
 * Verification round 10: one watch connection on the real {@link FanOutConnectionDriver}, driven on the test thread
 * (the test is the session thread and the transport), as {@link Verify9Conn}, with one difference: the client reads
 * its socket at a byte rate. The outbound queue is the reference transports' ({@code NettyFanOutServer.offer}): at most
 * {@link #queueFrames} frames written and not yet flushed, and a frame leaves it only once all its bytes have gone, so a
 * large frame occupies its slot for as long as the client takes to read it. Nothing models the kernel's socket buffers,
 * which only delay the onset of what such a client sees (a few MiB at most). Like the reference transports, the
 * transport reports the bytes it has written ({@link TransportSink#bytesWritten}), which with no socket buffers are the
 * bytes the client has read, partial frames included; {@link #reportsBytesWritten} {@code false} makes it a transport
 * that cannot see its writes, and {@link #progressBurstBytes} one that sees them only in bursts, as a blocked socket
 * write resumes only once the kernel has a good share of its send buffer free again: its byte count and its freed
 * slots then both move only at a burst.
 */
final class Verify10Conn {

    final FakeClock clock = new FakeClock(1_000L);
    final List<ErrorCode> teardowns = new ArrayList<>();
    final List<String> teardownMessages = new ArrayList<>();
    final FanOutConnectionDriver driver;
    final int[] gids;
    final Map<Integer, FanOutBuffer> rings = new HashMap<>();
    final Map<Integer, ConfigSnapshot> stores = new HashMap<>();
    /** Every frame the client has read, in order. */
    final List<EdgeFrame> read = new ArrayList<>();
    final ArrayDeque<EdgeFrame> queue = new ArrayDeque<>();
    /** Every frame the transport accepted, and when (server side). */
    final List<EdgeFrame> offered = new ArrayList<>();
    final List<Long> offeredAt = new ArrayList<>();
    int queueFrames = 64;
    /** The client's read rate, in bytes per second (its link). */
    long bytesPerSecond = Long.MAX_VALUE;
    final SlowConsumerGovernor governor;
    /** Every transition of the governor's state, in order. */
    final List<SlowConsumerGovernor.TransitionEvent> transitions = new ArrayList<>();
    /** Whether the transport reports its write progress, as the reference transports do. */
    boolean reportsBytesWritten = true;
    /** The transport reports its write progress in whole multiples of this many bytes (1: every byte). */
    long progressBurstBytes = 1;
    /** Every byte the client has read. */
    long bytesRead;
    /** The byte offsets at which frames the client has read end, while the transport has not yet seen them go. */
    private final ArrayDeque<Long> readNotFreed = new ArrayDeque<>();
    /** Bytes of the head frame the client has already read. */
    private long headBytesRead;
    private long readBudget;
    private EdgeFrame headFrame;
    private long headSize;
    final Map<Long, Map<Integer, Long>> held = new HashMap<>();
    private long lastAckQueued;

    Verify10Conn(int shards, FanOutConfig config, SlowConsumerPolicyConfig policy) {
        gids = new int[shards];
        Map<Integer, io.configd.distribution.CommitNotificationSource> sources = new HashMap<>();
        Map<Integer, io.configd.distribution.ReplaySource> replays = new HashMap<>();
        for (int g = 0; g < shards; g++) {
            gids[g] = g;
            rings.put(g, new FanOutBuffer(8192));
            stores.put(g, new ConfigSnapshot(HamtMap.empty(), 0L, 0L));
            int gg = g;
            sources.put(g, rings.get(g));
            replays.put(g, new SnapshotReplaySource(() -> stores.get(gg)));
        }
        TransportSink transport = new TransportSink() {
            @Override
            public boolean offer(EdgeFrame frame) {
                freeSeenSlots();
                if (queue.size() + readNotFreed.size() >= queueFrames) {
                    return false;
                }
                queue.addLast(frame);
                offered.add(frame);
                offeredAt.add(clock.now());
                return true;
            }

            @Override
            public void close(ErrorCode code, String message) {
                teardowns.add(code);
                teardownMessages.add(message);
            }

            @Override
            public long bytesWritten() {
                return reportsBytesWritten ? bytesSeen() : 0L;
            }
        };
        int[] all = gids.clone();
        governor = new SlowConsumerGovernor(policy, FanOutSessionMetrics.NOOP, transitions::add);
        driver = new FanOutConnectionDriver(sources, replays, gids, t -> all.clone(),
                WatchCursor.INITIAL_TOPOLOGY_EPOCH, transport, config, FanOutSessionMetrics.NOOP, clock,
                governor, "edge-1",
                (code, msg) -> {
                    teardowns.add(code);
                    teardownMessages.add(msg);
                }, new WatchAuthorizer() {
                    @Override
                    public boolean authorizeWatch(String principal, java.util.Set<String> roles, WatchTarget target) {
                        return true;
                    }

                    @Override
                    public boolean authorizeSubscribe(String principal, java.util.Set<String> roles) {
                        return true; // the legacy whole-store feed an edge node hydrates with
                    }
                });
    }

    /** Puts {@code n} keys of {@code valueBytes} each into shard {@code g}'s store at {@code seq}, ring floored there. */
    void seedStore(int g, int n, int valueBytes, long seq) {
        byte[] v = new byte[valueBytes];
        java.util.Arrays.fill(v, (byte) 'x');
        HamtMap<String, VersionedValue> data = stores.get(g).data();
        for (int i = 0; i < n; i++) {
            data = data.put("/a/big" + i, new VersionedValue(v, seq, 0L));
        }
        stores.put(g, new ConfigSnapshot(data, seq, 0L));
        rings.get(g).startAfter(seq);
    }

    void create(long watchId, String prefix, boolean initial) {
        int kind = prefix.isEmpty() ? EdgeFrame.WATCH_TARGET_FULL : EdgeFrame.WATCH_TARGET_PREFIX;
        feed(new EdgeFrame.WatchCreate(watchId, 0, kind, bytes(prefix), WatchCursor.fromNow(),
                initial ? EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT : 0));
        held.putIfAbsent(watchId, new HashMap<>());
    }

    /** A legacy whole-store SUBSCRIBE at cursor 0: an edge node hydrating ({@code EdgeStreamClient}). */
    void subscribeLegacy() {
        feed(new EdgeFrame.Subscribe(true, List.of(), 0L, -1L, "edge-1"));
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

    /** One session sweep {@code ms} after the last; the client reads {@code ms} worth of bytes, then acknowledges. */
    void sweep(long ms) {
        clock.advance(ms);
        driver.drainInboundCommands();
        driver.maybeReauthorizeWatches();
        driver.sweep(clock.now());
        clientReads(ms);
    }

    private void clientReads(long ms) {
        if (bytesPerSecond == Long.MAX_VALUE) {
            readBudget = Long.MAX_VALUE;
        } else {
            readBudget = Math.min(readBudget + bytesPerSecond * ms / 1_000L, Long.MAX_VALUE / 2);
        }
        while (!queue.isEmpty()) {
            EdgeFrame f = queue.peekFirst();
            if (f != headFrame) {
                headFrame = f;
                headSize = wireBytes(f);
            }
            long need = headSize - headBytesRead;
            if (readBudget < need) {
                headBytesRead += readBudget;
                bytesRead += readBudget;
                readBudget = 0;
                return;
            }
            readBudget -= need;
            bytesRead += need;
            headBytesRead = 0;
            queue.pollFirst();
            readNotFreed.addLast(bytesRead);
            freeSeenSlots();
            read.add(f);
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
        if (bytesPerSecond == Long.MAX_VALUE) {
            readBudget = 0;
        }
    }

    /** The bytes the transport has seen go: all the client has read, or the last whole burst of it. */
    private long bytesSeen() {
        return bytesRead - bytesRead % progressBurstBytes;
    }

    private void freeSeenSlots() {
        while (!readNotFreed.isEmpty() && readNotFreed.peekFirst() <= bytesSeen()) {
            readNotFreed.pollFirst();
        }
    }

    /** The conforming driver's ack: the highest position a watch holds ({@code WatchSession.sendAck}). */
    private void hold(long watchId, int gid, long s) {
        Map<Integer, Long> h = held.computeIfAbsent(watchId, k -> new HashMap<>());
        h.merge(gid, s, Math::max);
        long max = 0;
        for (long v : h.values()) {
            max = Math.max(max, v);
        }
        if (max > lastAckQueued) {
            lastAckQueued = max;
            feed(new EdgeFrame.CursorAck(max));
        }
    }

    static long wireBytes(EdgeFrame f) {
        return EdgeFrameCodec.encode(f, (byte) 0x02).length;
    }

    long count(java.util.function.Predicate<EdgeFrame> p) {
        return read.stream().filter(p).count() + queue.stream().filter(p).count();
    }

    long basesRead(long watchId) {
        return read.stream().filter(f -> f instanceof EdgeFrame.WatchSnapshotEnd e && e.watchId() == watchId).count();
    }

    static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
