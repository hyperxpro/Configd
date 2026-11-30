package io.configd.client.edge;

import io.configd.client.Carrier;
import io.configd.client.ConfigdException;
import io.configd.client.ErrorClassifier;
import io.configd.client.HostileServerLimits;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.Reaction;
import io.configd.client.UnavailableException;
import io.configd.client.edge.session.SignedChainVerifier;
import io.configd.client.edge.session.WatchMultiplexHandler;
import io.configd.client.edge.session.WatchSession;
import io.configd.common.Clock;
import io.configd.distribution.CommitNotification;
import io.configd.distribution.CommitNotificationSource;
import io.configd.distribution.FanOutBuffer;
import io.configd.distribution.ReplaySource;
import io.configd.distribution.SnapshotReplaySource;
import io.configd.distribution.fanout.FanOutConfig;
import io.configd.distribution.fanout.FanOutConnectionDriver;
import io.configd.distribution.fanout.FanOutSessionMetrics;
import io.configd.distribution.fanout.ShardResolver;
import io.configd.distribution.fanout.SlowConsumerGovernor;
import io.configd.distribution.fanout.SlowConsumerPolicyConfig;
import io.configd.distribution.fanout.TransportSink;
import io.configd.distribution.fanout.Verify8DriverSeam;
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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * Verification round 8: an end-to-end model of the watch plane with <b>no model on either side</b>. The real client
 * ({@link WatchSession}, {@link WatchMultiplexHandler}, on real {@code EdgeConnection}s from {@link Loopback}) talks to
 * the real server ({@link FanOutConnectionDriver} over real {@link FanOutBuffer}s and stores), driven on one thread:
 * the test plays the transport in both directions. Server to client, a bounded queue per connection is the outbound
 * queue (a refused offer is backpressure) and frames reach the client only while it wants more ({@code
 * wantsMoreFrames}, exactly as {@code EdgeConnection}'s reader parks), dispatched as the reader dispatches them
 * ({@code ErrorClassifier}). Client to server, every frame the client writes is read off its socket up to a marker
 * frame the test writes behind it, so the order is exact.
 *
 * <p>The cluster is two serving replicas of three shards over one committed history per shard; either can lag, restart
 * (an empty ring over its restored store, history floor at the store's version), or install a snapshot that moves its
 * store past its ring (the ring's floor is raised before its next publish, with sweeps in between). One client hosts
 * several trusted-edge watches on a single shared connection (from-now, some asking for their initial state, joining
 * and cancelling as the run goes); another runs a dedicated persisted watch that crashes and restarts (its application
 * state outlives the process; optionally it resumes from the application's own position). Connections drop, servers
 * restart, consumers stall (byte-bounded delivery parks the reader, the server demotes and quarantines), and the client
 * reconnects to either replica.
 *
 * <p>Each application applies the stream by the documented rules (RFC 02 W5-10a): a base of shard {@code g} replaces
 * the keys it holds from {@code g} unless it is below the position it holds for {@code g}; a change event at or below
 * that position is dropped. The oracle checks, from the genuine history:
 * <ul>
 *   <li>every event is the genuine filtered commit and every base the genuine filtered state at its position, at
 *       topology epoch 1;</li>
 *   <li>within one client process, a shard's events ascend strictly and a base is never below a position already
 *       handed over (W3-4a, W6-5);</li>
 *   <li>no matching commit falls between two positions the application holds without a base covering it (no silent
 *       gap, W6-1); a watch that asked for its state gets a base of every covered shard before any of its events;</li>
 *   <li>{@code Watch.cursor()} and the persisted cursor never name a position past a matching commit the application
 *       does not hold (W6-1);</li>
 *   <li>on the wire: no frame of a watch before its {@code WATCH_CREATED} (W5-5) or after its {@code WATCH_CANCELED}
 *       (W5-8), no {@code WATCH_PROGRESS} component and no event for a shard whose announced base is still owed (W5-7,
 *       W6-1);</li>
 *   <li>at quiescence (replicas caught up), every live watch holds the store's state for its target, from its creation
 *       point for a from-now watch that never had a base of a shard (liveness: nothing wedges).</li>
 * </ul>
 */
final class Verify8EndToEndModel {

    static final int N = 3;
    static final long EPOCH = WatchCursor.INITIAL_TOPOLOGY_EPOCH;
    static final long BYTES_CAP = 24 * 1024;
    static final boolean DEBUG = Boolean.getBoolean("verify8.debug");

    static String brief(EdgeFrame f) {
        return switch (f) {
            case EdgeFrame.WatchCreate c -> "CREATE " + c.watchId() + " " + c.cursor() + (c.withInitialSnapshot()
                    ? " +initial" : "");
            case EdgeFrame.WatchCreated c -> "CREATED " + c.watchId() + " " + c.shards();
            case EdgeFrame.WatchEvent e -> "EVENT " + e.watchId() + " g" + e.gid() + " s" + e.s();
            case EdgeFrame.WatchProgress p -> "PROGRESS " + p.watchId() + " " + p.cursor().components();
            case EdgeFrame.WatchSnapshotBegin b -> "BEGIN " + b.watchId() + " g" + b.gid() + " s" + b.snapshotSeq();
            case EdgeFrame.WatchSnapshotEnd e -> "END " + e.watchId() + " g" + e.gid() + " s" + e.snapshotSeq();
            case EdgeFrame.WatchSnapshotChunk c -> "CHUNK " + c.watchId() + " g" + c.gid();
            case EdgeFrame.WatchCanceled c -> "CANCELED " + c.watchId() + " " + c.code();
            case EdgeFrame.WatchCancel c -> "CANCEL " + c.watchId();
            case EdgeFrame.ErrorClose e -> "ERROR_CLOSE " + e.code();
            default -> f.getClass().getSimpleName();
        };
    }
    /** A small byte bound, so a stalled consumer parks the reader on bytes (round-7 V7-7) as well as on events. */
    static final HostileServerLimits LIMITS = new HostileServerLimits(EdgeFrameCodec.MAX_EDGE_FRAME_SIZE,
            2_000, 2_000, 600_000, 24 * 1024, 65_536);
    private static final EdgeFrame MARKER = new EdgeFrame.Heartbeat(987_654_321L, 0L);

    /** Run options. */
    record Options(boolean dedicatedAsksInitialState, boolean dedicatedResumesAppPosition, int steps,
                   long ackLagDemoteSeqs) {

        Options(boolean dedicatedAsksInitialState, boolean dedicatedResumesAppPosition, int steps) {
            this(dedicatedAsksInitialState, dedicatedResumesAppPosition, steps, 0L);
        }
    }

    // ---- the committed history ------------------------------------------------------------------------------

    static final class History {
        final int gid;
        final List<Map<String, String>> commits = new ArrayList<>();

        History(int gid) {
            this.gid = gid;
        }

        long latest() {
            return commits.size();
        }

        Map<String, String> stateAt(long s, Predicate<String> f) {
            Map<String, String> st = new TreeMap<>();
            for (int i = 0; i < s; i++) {
                commits.get(i).forEach((k, v) -> {
                    if (f.test(k)) {
                        if (v == null) {
                            st.remove(k);
                        } else {
                            st.put(k, v);
                        }
                    }
                });
            }
            return st;
        }

        Map<String, String> matching(long s, Predicate<String> f) {
            Map<String, String> out = new LinkedHashMap<>();
            commits.get((int) s - 1).forEach((k, v) -> {
                if (f.test(k)) {
                    out.put(k, v);
                }
            });
            return out;
        }

        /** The first matching commit in {@code (from, to]}, or -1. */
        long firstMatchIn(long from, long to, Predicate<String> f) {
            for (long s = Math.max(1, from + 1); s <= Math.min(to, latest()); s++) {
                if (!matching(s, f).isEmpty()) {
                    return s;
                }
            }
            return -1L;
        }

        long lastChange(String key) {
            for (int i = commits.size() - 1; i >= 0; i--) {
                if (commits.get(i).containsKey(key)) {
                    return i + 1;
                }
            }
            return 0L;
        }
    }

    static final class FakeClock implements Clock {
        long now = 1_000_000L;

        @Override
        public long currentTimeMillis() {
            return now;
        }

        @Override
        public long nanoTime() {
            return TimeUnit.MILLISECONDS.toNanos(now);
        }
    }

    // ---- one serving replica --------------------------------------------------------------------------------

    final class Node {
        final String name;
        final long[] applied = new long[N];
        final FanOutBuffer[] buffers = new FanOutBuffer[N];
        final ConfigSnapshot[] stores = new ConfigSnapshot[N];
        final boolean[] floorOwed = new boolean[N];
        final int[] capacity = new int[N];

        Node(String name) {
            this.name = name;
            for (int g = 0; g < N; g++) {
                capacity[g] = 3 + rng.nextInt(12);
                buffers[g] = new FanOutBuffer(capacity[g]);
                stores[g] = new ConfigSnapshot(HamtMap.empty(), 0L, 0L);
            }
        }

        boolean behind(int g) {
            return applied[g] < history[g].latest();
        }

        /** Applies the next commit of shard {@code g}; {@code publish} false is a commit a snapshot install brings. */
        void applyNext(int g, boolean publish) {
            if (publish && floorOwed[g]) {
                raiseFloor(g); // the state machine's listener raises the floor before the next publish
            }
            long s = applied[g] + 1;
            Map<String, String> muts = history[g].commits.get((int) s - 1);
            HamtMap<String, VersionedValue> data = stores[g].data();
            List<ConfigMutation> list = new ArrayList<>();
            for (Map.Entry<String, String> m : muts.entrySet()) {
                if (m.getValue() == null) {
                    data = data.remove(m.getKey());
                    list.add(new ConfigMutation.Delete(m.getKey()));
                } else {
                    byte[] b = m.getValue().getBytes(StandardCharsets.UTF_8);
                    data = data.put(m.getKey(), new VersionedValue(b, s, 0L));
                    list.add(new ConfigMutation.Put(m.getKey(), b));
                }
            }
            stores[g] = new ConfigSnapshot(data, s, 0L);
            applied[g] = s;
            if (publish) {
                buffers[g].publish(new CommitNotification(s, 1_000L + s, new ConfigDelta(s - 1, s, list)));
            } else {
                floorOwed[g] = true;
            }
        }

        void raiseFloor(int g) {
            buffers[g].startAfter(applied[g]);
            floorOwed[g] = false;
        }

        /** A restart: the store is restored at its version, the ring is new and starts after it. */
        void restart() {
            for (int g = 0; g < N; g++) {
                buffers[g] = new FanOutBuffer(capacity[g]);
                buffers[g].startAfter(applied[g]);
                floorOwed[g] = false;
            }
        }
    }

    // ---- one connection: the transport in both directions ---------------------------------------------------

    final class Conn {
        final Node node;
        final FanOutConnectionDriver driver;
        final ArrayDeque<EdgeFrame> wire = new ArrayDeque<>();
        final int capacity;
        final Loopback.Link link;
        final ClientHost host;
        boolean serverClosed;
        boolean tornDown;
        boolean clientEnded;
        final Set<Long> created = new HashSet<>();
        final Set<Long> canceled = new HashSet<>();
        final Set<Long> sentCancel = new HashSet<>();
        /** (watchId, gid) whose SNAPSHOT_FIRST base the WATCH_CREATED announced and whose END has not arrived. */
        final Set<List<Long>> announcedOwed = new HashSet<>();

        Conn(Node node, ClientHost host) throws Exception {
            this.node = node;
            this.host = host;
            this.capacity = 4 + rng.nextInt(36);
            Map<Integer, CommitNotificationSource> sources = new LinkedHashMap<>();
            Map<Integer, ReplaySource> replays = new LinkedHashMap<>();
            int[] gids = new int[N];
            for (int g = 0; g < N; g++) {
                final int gg = g;
                sources.put(g, node.buffers[g]);
                replays.put(g, new SnapshotReplaySource(() -> node.stores[gg]));
                gids[g] = g;
            }
            int[] all = gids.clone();
            ShardResolver resolver = t -> t.targetKind() == EdgeFrame.WATCH_TARGET_KEY
                    ? new int[]{Integer.parseInt(t.path().substring(2, 3))} : all.clone();
            TransportSink sink = new TransportSink() {
                @Override
                public boolean offer(EdgeFrame frame) {
                    if (serverClosed || tornDown || wire.size() >= capacity) {
                        return false;
                    }
                    wire.addLast(frame);
                    return true;
                }

                @Override
                public void close(ErrorCode code, String message) {
                    if (!serverClosed && !tornDown) {
                        serverClosed = true;
                        wire.addLast(new EdgeFrame.ErrorClose(code, message));
                    }
                }
            };
            this.driver = new FanOutConnectionDriver(sources, replays, gids, resolver, EPOCH, sink, config,
                    FanOutSessionMetrics.NOOP, clock,
                    new SlowConsumerGovernor(policy, FanOutSessionMetrics.NOOP),
                    "edge-1", (code, msg) -> {
                        if (!tornDown) {
                            note(host.name + ": server teardown " + code + " " + msg);
                            tornDown = true;
                            wire.addLast(new EdgeFrame.ErrorClose(code, msg)); // the best-effort final ERROR_CLOSE
                        }
                    }, (p, r, t) -> true);
            this.link = loop.open(err -> {
                clientEnded = true;
                host.onTerminal(this, err);
            });
        }

        boolean live() {
            return !clientEnded;
        }

        /** Forwards everything the client has written so far, in order, then runs it on the session thread. */
        void up() throws Exception {
            if (clientEnded) {
                return;
            }
            try {
                link.conn.send(MARKER, EdgeFrameCodec.EDGE_WIRE_VERSION_V2);
            } catch (java.io.IOException closed) {
                return;
            }
            while (true) {
                EdgeFrame f = link.fromClient.poll(10, TimeUnit.SECONDS);
                if (f == null) {
                    throw new AssertionError("the marker never came back");
                }
                if (f instanceof EdgeFrame.Heartbeat hb && hb.latestSeq() == 987_654_321L) {
                    break;
                }
                if (f instanceof EdgeFrame.WatchCancel wc) {
                    sentCancel.add(wc.watchId());
                }
                if (DEBUG && !(f instanceof EdgeFrame.CursorAck)) {
                    note(host.name + "@" + node.name + " -> " + brief(f));
                }
                if (!tornDown) {
                    driver.onInboundFrame(f);
                }
            }
            if (!tornDown) {
                Verify8DriverSeam.drain(driver);
            }
        }

        void sweep() throws Exception {
            if (tornDown || serverClosed || clientEnded) {
                return;
            }
            Verify8DriverSeam.sweep(driver, clock.now);
            if (Verify8DriverSeam.anyCoreClosed(driver) && !tornDown) {
                note(host.name + ": a core closed, the session loop tears the connection down");
                tornDown = true;
                wire.addLast(new EdgeFrame.ErrorClose(ErrorCode.SERVER_SHUTDOWN, "session ended"));
            }
        }

        /** Delivers up to {@code max} frames while the client's reader would read them. */
        int deliver(int max) throws Exception {
            int n = 0;
            while (n < max && !clientEnded && !wire.isEmpty() && host.wantsMoreFrames()) {
                EdgeFrame f = wire.pollFirst();
                n++;
                if (DEBUG) {
                    note(host.name + "@" + node.name + " <- " + brief(f));
                }
                checkWire(f);
                dispatch(f);
                delivered++;
            }
            up();
            if (!clientEnded && wire.isEmpty() && tornDown) {
                link.conn.fail(new UnavailableException("edge connection closed by server"));
            }
            return n;
        }

        private void dispatch(EdgeFrame frame) {
            switch (frame) {
                case EdgeFrame.ErrorClose ec -> react(ErrorClassifier.classify(ec.code(), Carrier.ERROR_CLOSE,
                        ec.message()), null);
                case EdgeFrame.WatchCanceled wc -> {
                    long epoch = wc.hasOldest() ? wc.oldest().topologyEpoch() : 0L;
                    react(ErrorClassifier.classify(wc.code(), Carrier.WATCH_CANCELED, wc.message(), epoch),
                            wc.watchId());
                }
                case EdgeFrame.Heartbeat hb -> host.onHeartbeat(this, hb);
                default -> host.onFrame(this, frame);
            }
        }

        private void react(Reaction reaction, Long watchId) {
            switch (reaction) {
                case Reaction.Fatal f -> link.conn.fail(f.exception());
                case Reaction.PerWatch p -> host.onPerWatch(this, watchId, p.exception());
                case Reaction.CatchUp c -> host.onCatchUp(this);
                case Reaction.CancelAck c -> host.onCancelAck(this, watchId);
            }
        }

        private void checkWire(EdgeFrame f) {
            Long id = switch (f) {
                case EdgeFrame.WatchEvent we -> we.watchId();
                case EdgeFrame.WatchProgress wp -> wp.watchId();
                case EdgeFrame.WatchSnapshotBegin b -> b.watchId();
                case EdgeFrame.WatchSnapshotChunk c -> c.watchId();
                case EdgeFrame.WatchSnapshotEnd e -> e.watchId();
                default -> null;
            };
            if (f instanceof EdgeFrame.WatchCreated wc) {
                check(!created.contains(wc.watchId()), "a second WATCH_CREATED for watch " + wc.watchId());
                check(!canceled.contains(wc.watchId()), "W5-5/W5-8: the WATCH_CREATED of watch " + wc.watchId()
                        + " after its WATCH_CANCELED (control frames out of order)");
                created.add(wc.watchId());
                for (EdgeFrame.ShardMode sm : wc.shards()) {
                    if (sm.mode() == EdgeFrame.Mode.SNAPSHOT_FIRST) {
                        announcedOwed.add(List.of(wc.watchId(), (long) sm.gid()));
                    }
                }
                host.sawCreated(this, wc);
                return;
            }
            if (f instanceof EdgeFrame.WatchCanceled wc) {
                canceled.add(wc.watchId());
                return;
            }
            if (id == null) {
                return;
            }
            check(created.contains(id), "W5-5: a " + f.getClass().getSimpleName() + " of watch " + id
                    + " before its WATCH_CREATED");
            check(!canceled.contains(id), "W5-8: a " + f.getClass().getSimpleName() + " of watch " + id
                    + " after its WATCH_CANCELED");
            switch (f) {
                case EdgeFrame.WatchEvent we -> check(!announcedOwed.contains(List.of(id, (long) we.gid())),
                        "W6-1: a WATCH_EVENT of watch " + id + " shard " + we.gid() + " at " + we.s()
                                + " before the base its WATCH_CREATED announced");
                case EdgeFrame.WatchProgress wp -> {
                    for (WatchCursor.Component c : wp.cursor().components()) {
                        check(!announcedOwed.contains(List.of(id, (long) c.gid())), "W5-7: a WATCH_PROGRESS of watch "
                                + id + " names shard " + c.gid() + " at " + c.s() + " while its base is owed");
                    }
                }
                case EdgeFrame.WatchSnapshotEnd e -> announcedOwed.remove(List.of(id, (long) e.gid()));
                default -> {
                }
            }
        }

        void close() {
            clientEnded = true;
            try {
                link.conn.close();
                link.serverSide.close();
            } catch (Exception ignored) {
                // gone
            }
        }
    }

    // ---- one watch as its application holds it --------------------------------------------------------------

    final class ModelWatch {
        final String name;
        final WatchTarget target;
        final int[] covered;
        WatchSession ws;
        Flow.Subscription subscription;
        boolean live = true;
        final boolean asksInitial;
        /** The application's durable state: key -> value, key -> gid, gid -> position held. */
        final Map<String, String> state = new TreeMap<>();
        final Map<String, Integer> gidOf = new HashMap<>();
        final Map<Integer, Long> held = new HashMap<>();
        /** Per gid: the application has every matching commit at or below it (null: nothing known yet). */
        final Map<Integer, Long> frontier = new HashMap<>();
        /** Per gid: the from-now point of the watch's first creation (null: it asked for a base). */
        final Map<Integer, Long> fromNowPoint = new HashMap<>();
        final Set<Integer> hadBase = new HashSet<>();
        /** Per gid, this process's last delivered position (reset by a restart). */
        final Map<Integer, Long> lastDelivered = new HashMap<>();
        boolean firstCreateSeen;
        /** Round 9: the application cancelled its subscription, or its onNext threw (V8-3); it takes nothing again. */
        boolean appGone;
        /** Round 9: the application's next onNext throws (the client turns that into a cancel). */
        boolean throwNext;
        int events;
        int bases;
        int ignoredBases;

        ModelWatch(String name, WatchTarget target, int[] covered) {
            this.name = name;
            this.target = target;
            this.covered = covered;
            this.asksInitial = target.withInitialSnapshot();
        }

        Flow.Subscriber<WatchEvent> subscriber() {
            return new Flow.Subscriber<>() {
                @Override
                public void onSubscribe(Flow.Subscription s) {
                    subscription = s;
                }

                @Override
                public void onNext(WatchEvent e) {
                    if (appGone) {
                        failures.add(new AssertionError(name + ": an event after the application's subscription was "
                                + "cancelled: " + e));
                        return;
                    }
                    if (throwNext) {
                        throwNext = false;
                        appGone = true;
                        note(name + ": the application's onNext throws on " + e.kind() + " g" + e.gid() + " s" + e.s());
                        throw new IllegalStateException("verify9: the application failed");
                    }
                    try {
                        deliver(e);
                    } catch (AssertionError ae) {
                        failures.add(ae);
                    }
                }

                @Override
                public void onError(Throwable t) {
                    if (live) {
                        failures.add(new AssertionError(name + ": the watch ended: " + t, t));
                    }
                }

                @Override
                public void onComplete() {
                }
            };
        }

        void deliver(WatchEvent e) {
            int g = e.gid();
            if (DEBUG) {
                note(name + " app <- " + e);
            }
            History h = history[g];
            Predicate<String> f = target::matches;
            check(e.topologyEpoch() == EPOCH, name + ": an event at topology epoch " + e.topologyEpoch());
            check(contains(covered, g), name + ": an event of shard " + g + " the watch does not cover");
            Long last = lastDelivered.get(g);
            if (e.isBase()) {
                bases++;
                check(e.s() <= h.latest(), name + ": a base past the history");
                check(toMap(e).equals(h.stateAt(e.s(), f)), name + " g" + g + ": the base at " + e.s() + " is not the "
                        + "genuine state " + h.stateAt(e.s(), f) + " but " + toMap(e));
                check(last == null || e.s() >= last, name + " g" + g + ": a base at " + e.s() + " below the position "
                        + last + " this process already handed over (W3-4a: the application moves back)");
                lastDelivered.put(g, e.s());
                Long hp = held.get(g);
                if (hp != null && e.s() < hp) {
                    ignoredBases++;
                    return; // the documented rule: an older base is ignored
                }
                state.keySet().removeIf(k -> gidOf.get(k) == g);
                for (ConfigChange c : e.changes()) {
                    state.put(c.key(), new String(c.value(), StandardCharsets.UTF_8));
                    gidOf.put(c.key(), g);
                }
                held.put(g, e.s());
                hadBase.add(g);
                Long fr = frontier.get(g);
                frontier.put(g, fr == null ? e.s() : Math.max(fr, e.s()));
                return;
            }
            events++;
            check(e.s() >= 1 && e.s() <= h.latest(), name + ": an event past the history at " + e.s());
            Map<String, String> genuine = h.matching(e.s(), f);
            check(toMap(e).equals(genuine) && !genuine.isEmpty(), name + " g" + g + ": the event at " + e.s()
                    + " is not the genuine filtered commit " + genuine + " but " + toMap(e));
            check(last == null || e.s() > last, name + " g" + g + ": an event at " + e.s() + " not above " + last
                    + ", already handed over in this process");
            lastDelivered.put(g, e.s());
            Long fr = frontier.get(g);
            check(fr != null, name + " g" + g + ": an event at " + e.s() + " before the base the watch asked for");
            if (e.s() > fr) {
                long missed = h.firstMatchIn(fr, e.s() - 1, f);
                check(missed < 0, name + " g" + g + ": the matching commit " + missed + " fell between " + fr + " and "
                        + e.s() + " with no base covering it (W6-1: a silent gap)");
                frontier.put(g, e.s());
            }
            Long hp = held.get(g);
            if (hp != null && e.s() <= hp) {
                return; // the documented rule: a redelivery
            }
            for (ConfigChange c : e.changes()) {
                if (c.isDelete()) {
                    state.remove(c.key());
                    gidOf.remove(c.key());
                } else {
                    state.put(c.key(), new String(c.value(), StandardCharsets.UTF_8));
                    gidOf.put(c.key(), g);
                }
            }
            held.put(g, e.s());
        }

        void sawCreated(EdgeFrame.WatchCreated wc) {
            if (firstCreateSeen) {
                return;
            }
            firstCreateSeen = true;
            if (asksInitial) {
                return;
            }
            for (EdgeFrame.ShardMode sm : wc.shards()) {
                if (sm.mode() == EdgeFrame.Mode.TAIL) {
                    fromNowPoint.put(sm.gid(), sm.latestSeq());
                    frontier.putIfAbsent(sm.gid(), sm.latestSeq());
                }
            }
        }

        /** W6-1: a reported or persisted position never passes a matching commit the application does not hold. */
        void checkCursor(WatchCursor c, String what) {
            if (c == null || c.isFromNow()) {
                return;
            }
            check(c.topologyEpoch() == EPOCH, name + ": " + what + " at topology epoch " + c.topologyEpoch());
            for (WatchCursor.Component comp : c.components()) {
                Long fr = frontier.get(comp.gid());
                long from = fr == null ? 0L : fr;
                long missed = history[comp.gid()].firstMatchIn(from, comp.s(), target::matches);
                check(missed < 0, name + ": " + what + " names shard " + comp.gid() + " at " + comp.s()
                        + " while the application lacks its matching commit " + missed + " (W6-1)");
            }
        }

        void checkConverged() {
            for (int g : covered) {
                History h = history[g];
                Map<String, String> truth = h.stateAt(h.latest(), target::matches);
                Map<String, String> mine = new TreeMap<>();
                state.forEach((k, v) -> {
                    if (gidOf.get(k) == g) {
                        mine.put(k, v);
                    }
                });
                if (hadBase.contains(g) || fromNowPoint.get(g) == null) {
                    check(truth.equals(mine), name + " g" + g + ": after quiescence the application holds " + mine
                            + " but the store holds " + truth + " (frontier " + frontier.get(g) + ", held "
                            + held.get(g) + ", cursor " + (ws == null ? null : ws.cursorVector()) + ")");
                } else {
                    long from = fromNowPoint.get(g);
                    Map<String, String> expect = new TreeMap<>();
                    Map<String, String> got = new TreeMap<>();
                    truth.forEach((k, v) -> {
                        if (h.lastChange(k) > from) {
                            expect.put(k, v);
                        }
                    });
                    mine.forEach((k, v) -> {
                        if (h.lastChange(k) > from) {
                            got.put(k, v);
                        }
                    });
                    check(expect.equals(got), name + " g" + g + ": a from-now watch (from " + from + ") lacks changes "
                            + "made after it was created: expected " + expect + " got " + got);
                }
            }
        }

        void request(long n) {
            Flow.Subscription s = subscription;
            if (s != null && live && !appGone) {
                s.request(n);
            }
        }
    }

    // ---- the two clients ------------------------------------------------------------------------------------

    abstract class ClientHost {
        final String name;
        Conn conn;

        ClientHost(String name) {
            this.name = name;
        }

        abstract boolean wantsMoreFrames();

        abstract void onFrame(Conn c, EdgeFrame f);

        abstract void onHeartbeat(Conn c, EdgeFrame.Heartbeat hb);

        abstract void onPerWatch(Conn c, Long watchId, ConfigdException e);

        abstract void onCatchUp(Conn c);

        abstract void onCancelAck(Conn c, Long watchId);

        abstract void onTerminal(Conn c, ConfigdException e);

        abstract void connected(Conn c) throws Exception;

        abstract List<ModelWatch> watches();

        void sawCreated(Conn c, EdgeFrame.WatchCreated wc) {
            for (ModelWatch w : watches()) {
                if (w.ws != null && w.ws.watchId() == wc.watchId() && w.live) {
                    w.sawCreated(wc);
                }
            }
        }

        boolean connectedNow() {
            return conn != null && conn.live();
        }

        void connect(Node node) throws Exception {
            if (conn != null) {
                conn.close();
            }
            conn = new Conn(node, this);
            note(name + ": connect to " + node.name);
            connected(conn);
            conn.up();
        }
    }

    /** Several from-now trusted-edge watches sharing one connection. */
    final class SharedClient extends ClientHost {
        final WatchMultiplexHandler mux = new WatchMultiplexHandler();
        final List<ModelWatch> watches = new ArrayList<>();
        int seq;

        SharedClient() {
            super("shared");
        }

        @Override
        boolean wantsMoreFrames() {
            return mux.wantsMoreFrames();
        }

        @Override
        void onFrame(Conn c, EdgeFrame f) {
            mux.onFrame(f);
        }

        @Override
        void onHeartbeat(Conn c, EdgeFrame.Heartbeat hb) {
            mux.onHeartbeat(hb);
        }

        @Override
        void onPerWatch(Conn c, Long watchId, ConfigdException e) {
            mux.onPerWatch(watchId, e);
        }

        @Override
        void onCatchUp(Conn c) {
            mux.onCatchUp();
        }

        @Override
        void onCancelAck(Conn c, Long watchId) {
            mux.onCancelAck(watchId);
        }

        @Override
        void onTerminal(Conn c, ConfigdException e) {
            note(name + ": terminal " + e);
            check(retryable(e), name + ": an honest server produced a non-retryable terminal " + e);
            mux.onTerminal(e);
        }

        @Override
        void connected(Conn c) {
            mux.bindConnection(c.link.conn);
            mux.onConnected(c.link.conn);
        }

        @Override
        List<ModelWatch> watches() {
            return watches;
        }

        void addWatch() throws Exception {
            WatchTarget t = randomTarget();
            if (rng.nextBoolean()) {
                t = t.with(WatchTarget.Flag.WITH_INITIAL_SNAPSHOT);
            }
            ModelWatch w = new ModelWatch(name + "-w" + (seq++) + "(" + describe(t) + ")", t, coveredBy(t));
            w.ws = new WatchSession(t, SignedChainVerifier.trustUnverified(), LIMITS, new InMemoryCursorStore(),
                    null, Optional.empty());
            w.ws.subscribe(w.subscriber());
            watches.add(w);
            note(name + ": add " + w.name);
            mux.add(w.ws);
            if (conn != null) {
                conn.up();
            }
            sharedWatches++;
        }

        void cancelOne() throws Exception {
            List<ModelWatch> live = watches.stream().filter(w -> w.live).toList();
            if (live.isEmpty() || watches.stream().filter(w -> w.live).count() < 2) {
                return;
            }
            ModelWatch w = live.get(rng.nextInt(live.size()));
            note(name + ": cancel " + w.name);
            w.live = false;
            w.ws.close();
            mux.remove(w.ws);
            if (conn != null) {
                conn.up();
            }
        }
    }

    /** One dedicated persisted watch that crashes and restarts; its application state outlives each process. */
    final class DedicatedClient extends ClientHost {
        final GuardedStore store = new GuardedStore();
        final ModelWatch watch;

        DedicatedClient(WatchTarget target) {
            super("dedicated");
            this.watch = new ModelWatch("dedicated(" + describe(target) + ")", target, coveredBy(target));
            start(Optional.empty());
        }

        void start(Optional<WatchCursor> resume) {
            watch.ws = new WatchSession(watch.target, SignedChainVerifier.trustUnverified(), LIMITS, store, "ded",
                    resume);
            watch.subscription = null;
            watch.appGone = false;
            watch.throwNext = false;
            watch.ws.subscribe(watch.subscriber());
            watch.lastDelivered.clear();
        }

        /**
         * The application closes the watch while frames are still in flight to it (its reader racing the close) and
         * events are still buffered for it, then starts a new one from the persisted cursor: once {@code close()}
         * has returned nothing may write the cursor store (round-7 {@code PersistenceGate}).
         */
        void closeAndRestart() throws Exception {
            note(name + ": close (with frames in flight), then start again");
            closes++;
            WatchSession old = watch.ws;
            old.close();
            store.sealed = true;
            if (conn != null) {
                for (int i = 0; i < 4 && !conn.wire.isEmpty(); i++) {
                    EdgeFrame f = conn.wire.pollFirst();
                    if (!(f instanceof EdgeFrame.ErrorClose) && !(f instanceof EdgeFrame.WatchCanceled)) {
                        old.onFrame(conn.link.conn, f);
                    }
                }
            }
            watch.request(16); // the application takes buffered events after close returned
            store.sealed = false;
            if (conn != null) {
                conn.close();
                conn = null;
            }
            start(Optional.empty());
        }

        void crashAndRestart(boolean resumeAppPosition) throws Exception {
            note(name + ": crash; restart" + (resumeAppPosition ? " from the application's own position" : ""));
            restarts++;
            if (conn != null) {
                conn.close();
                conn = null;
            }
            Optional<WatchCursor> resume = Optional.empty();
            if (resumeAppPosition && !watch.held.isEmpty()) {
                List<WatchCursor.Component> comps = new ArrayList<>();
                for (int g : watch.covered) {
                    comps.add(new WatchCursor.Component(g, watch.held.getOrDefault(g, 0L)));
                }
                resume = Optional.of(new WatchCursor(EPOCH, comps));
            }
            start(resume);
        }

        @Override
        boolean wantsMoreFrames() {
            return watch.ws.wantsMoreFrames();
        }

        @Override
        void onFrame(Conn c, EdgeFrame f) {
            watch.ws.onFrame(c.link.conn, f);
        }

        @Override
        void onHeartbeat(Conn c, EdgeFrame.Heartbeat hb) {
            watch.ws.onHeartbeat(hb);
        }

        @Override
        void onPerWatch(Conn c, Long watchId, ConfigdException e) {
            watch.ws.onPerWatch(c.link.conn, e);
        }

        @Override
        void onCatchUp(Conn c) {
            watch.ws.onCatchUp();
        }

        @Override
        void onCancelAck(Conn c, Long watchId) {
            watch.ws.onCancelAck(c.link.conn);
        }

        @Override
        void onTerminal(Conn c, ConfigdException e) {
            note(name + ": terminal " + e);
            check(retryable(e), name + ": an honest server produced a non-retryable terminal " + e);
            watch.ws.onTerminal(c.link.conn, e);
        }

        @Override
        void connected(Conn c) {
            watch.ws.onConnected(c.link.conn);
        }

        @Override
        List<ModelWatch> watches() {
            return List.of(watch);
        }
    }

    /** A cursor store that fails the run on a write while sealed (after a close returned). */
    final class GuardedStore implements io.configd.client.CursorStore {
        final InMemoryCursorStore delegate = new InMemoryCursorStore();
        boolean sealed;

        @Override
        public void save(String key, WatchCursor cursor) {
            if (sealed) {
                failures.add(new AssertionError("the cursor store was written (" + cursor + ") after the watch's "
                        + "close() returned (round-7 PersistenceGate)"));
            }
            delegate.save(key, cursor);
        }

        @Override
        public Optional<WatchCursor> load(String key) {
            return delegate.load(key);
        }
    }

    // ---- the run ---------------------------------------------------------------------------------------------

    final long seed;
    final Options options;
    final Random rng;
    final FakeClock clock = new FakeClock();
    final History[] history = new History[N];
    final Node[] nodes;
    final FanOutConfig config;
    final SlowConsumerPolicyConfig policy;
    final Loopback loop;
    final List<String> trace = new ArrayList<>();
    final List<AssertionError> failures = new ArrayList<>();
    final SharedClient shared;
    final DedicatedClient dedicated;
    int restarts;
    int serverRestarts;
    int installs;
    int laggingConnects;
    int sharedWatches;
    int demotions;
    int drops;
    int closes;
    /** Round 9: applications that cancelled their subscription or threw from onNext. */
    int cancelledSubscribers;
    /** Round 9: when set, applications cancel their subscriptions or throw from onNext as the run goes. */
    boolean cancelSubscribers;
    long delivered;
    long maxHeldBytes;

    Verify8EndToEndModel(long seed, Options options) throws Exception {
        this.seed = seed;
        this.options = options;
        this.rng = new Random(seed);
        for (int g = 0; g < N; g++) {
            history[g] = new History(g);
        }
        this.loop = new Loopback();
        this.nodes = new Node[]{new Node("A"), new Node("B")};
        // queueFrames, warnPct, batchMax, batchBytes, ackLagDemoteSeqs, heartbeatMs, idlePollMs, chunkBytes
        long ackLag = 6L + rng.nextInt(40);
        this.config = new FanOutConfig(6 + rng.nextInt(14), 50, 1 + rng.nextInt(3), 262_144,
                options.ackLagDemoteSeqs() > 0 ? options.ackLagDemoteSeqs() : ackLag, 50L, 5L, 48 + rng.nextInt(200));
        // Half the runs keep the default slow-consumer policy (quarantine after 3 distress demotions, V8-4); the other
        // half a lenient one, so that the stream also runs long between faults.
        this.policy = rng.nextBoolean() ? SlowConsumerPolicyConfig.defaults()
                : new SlowConsumerPolicyConfig(10_000L, 1_000, 1_000, 60_000L, 60_000L, 3, 3_600_000L, 3_600_000L,
                4_096);
        this.shared = new SharedClient();
        WatchTarget dt = rng.nextBoolean() ? WatchTarget.full() : WatchTarget.prefix("/g");
        if (options.dedicatedAsksInitialState()) {
            dt = dt.with(WatchTarget.Flag.WITH_INITIAL_SNAPSHOT);
        }
        this.dedicated = new DedicatedClient(dt);
    }

    void note(String s) {
        trace.add(s);
    }

    String trace() {
        int from = Math.max(0, trace.size() - (DEBUG ? 4000 : 120));
        return String.join("\n  ", trace.subList(from, trace.size()));
    }

    void check(boolean ok, String message) {
        if (!ok) {
            throw new AssertionError(message);
        }
    }

    /** White-box: the bytes of events a trusted watch holds for its application ({@code WatchSession.bufferedBytes}). */
    static long heldBytes(WatchSession ws) {
        try {
            java.lang.reflect.Field f = WatchSession.class.getDeclaredField("bufferedBytes");
            f.setAccessible(true);
            return f.getLong(ws);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    static boolean retryable(ConfigdException e) {
        return e instanceof UnavailableException || e instanceof io.configd.client.GapUnrecoverableException
                || e instanceof io.configd.client.StaleTopologyException
                || e instanceof io.configd.client.QuarantinedException;
    }

    static boolean contains(int[] a, int v) {
        for (int x : a) {
            if (x == v) {
                return true;
            }
        }
        return false;
    }

    static Map<String, String> toMap(WatchEvent e) {
        Map<String, String> out = new LinkedHashMap<>();
        for (ConfigChange c : e.changes()) {
            out.put(c.key(), c.isDelete() ? null : new String(c.value(), StandardCharsets.UTF_8));
        }
        if (e.isBase()) {
            return new TreeMap<>(out);
        }
        return out;
    }

    WatchTarget randomTarget() {
        return switch (rng.nextInt(5)) {
            case 0 -> WatchTarget.full();
            case 1 -> WatchTarget.prefix("/g");
            case 2 -> WatchTarget.prefix("/g1/");
            case 3 -> WatchTarget.prefix("/g0/k");
            default -> WatchTarget.key("/g" + rng.nextInt(N) + "/k1");
        };
    }

    static String describe(WatchTarget t) {
        return t.kind() + ":" + t.path() + (t.withInitialSnapshot() ? "+initial" : "");
    }

    int[] coveredBy(WatchTarget t) {
        if (t.kind() == WatchTarget.Kind.KEY) {
            return new int[]{Integer.parseInt(t.path().substring(2, 3))};
        }
        return new int[]{0, 1, 2};
    }

    void commit() {
        int g = rng.nextInt(N);
        Map<String, String> muts = new LinkedHashMap<>();
        int n = 1 + rng.nextInt(3);
        for (int i = 0; i < n; i++) {
            String key = "/g" + g + "/" + (rng.nextInt(4) == 0 ? "x" : "k") + rng.nextInt(4);
            muts.put(key, rng.nextInt(4) == 0 ? null : "v" + (history[g].latest() + 1) + "." + rng.nextInt(100));
        }
        history[g].commits.add(muts);
        if (DEBUG) {
            note("commit g" + g + " s" + history[g].latest() + " " + muts);
        }
        // Node A is usually close behind the leader; B lags more.
        if (rng.nextInt(3) != 0) {
            nodes[0].applyNext(g, true);
        }
    }

    void advance(Node node) {
        int g = rng.nextInt(N);
        int k = 1 + rng.nextInt(4);
        for (int i = 0; i < k && node.behind(g); i++) {
            node.applyNext(g, true);
        }
    }

    void install(Node node) {
        int g = rng.nextInt(N);
        if (!node.behind(g)) {
            return;
        }
        int k = 1 + rng.nextInt(5);
        for (int i = 0; i < k && node.behind(g); i++) {
            node.applyNext(g, false);
        }
        installs++;
        note(node.name + ": snapshot install of g" + g + " to " + node.applied[g]);
    }

    void restartServer(Node node) throws Exception {
        note(node.name + ": server restart");
        serverRestarts++;
        node.restart();
        for (ClientHost h : List.of(shared, dedicated)) {
            if (h.conn != null && h.conn.node == node && h.conn.live()) {
                h.conn.tornDown = true;
                h.conn.wire.clear();
                h.conn.link.conn.fail(new UnavailableException("edge connection closed by server (restart)"));
            }
        }
    }

    Node pickNode() {
        Node n = nodes[rng.nextInt(nodes.length)];
        boolean lagging = false;
        for (int g = 0; g < N; g++) {
            lagging |= n.behind(g);
        }
        laggingConnects += lagging ? 1 : 0;
        return n;
    }

    void pump(ClientHost h, int frames) throws Exception {
        if (h.conn == null) {
            return;
        }
        h.conn.sweep();
        h.conn.deliver(frames);
    }

    void step() throws Exception {
        int r = rng.nextInt(100);
        ClientHost h = rng.nextBoolean() ? shared : dedicated;
        if (r < 28) {
            commit();
        } else if (r < 33) {
            advance(nodes[rng.nextInt(2)]);
        } else if (r < 35) {
            install(nodes[rng.nextInt(2)]);
        } else if (r < 37) {
            Node n = nodes[rng.nextInt(2)];
            for (int g = 0; g < N; g++) {
                if (n.floorOwed[g]) {
                    n.raiseFloor(g);
                }
            }
        } else if (r < 62) {
            clock.now += rng.nextInt(40);
            pump(h, 1 + rng.nextInt(12));
        } else if (r < 75) {
            for (ModelWatch w : h.watches()) {
                w.request(rng.nextInt(4) == 0 ? 1 + rng.nextInt(3) : 1 + rng.nextInt(80));
            }
            if (h.conn != null) {
                h.conn.up();
            }
        } else if (r < 79) {
            if (!h.connectedNow()) {
                h.connect(pickNode());
            }
        } else if (r < 81) {
            if (h.connectedNow()) {
                note(h.name + ": connection drop");
                drops++;
                h.conn.tornDown = true;
                h.conn.link.conn.fail(new UnavailableException("edge transport error: reset"));
            }
        } else if (r < 83) {
            shared.addWatch();
        } else if (r < 84) {
            shared.cancelOne();
        } else if (r < 86) {
            if (rng.nextInt(3) == 0) {
                dedicated.closeAndRestart();
            } else {
                dedicated.crashAndRestart(options.dedicatedResumesAppPosition() && rng.nextBoolean());
            }
        } else if (r < 87) {
            restartServer(nodes[rng.nextInt(2)]);
        } else if (cancelSubscribers && rng.nextInt(12) == 0) {
            goneApplication(h);
        } else {
            clock.now += rng.nextInt(80);
            pump(h, 1 + rng.nextInt(4));
        }
        checkCursors();
    }

    /** Round 9 (off unless {@link #cancelSubscribers}): one application of {@code h} cancels or throws (V8-3). */
    void goneApplication(ClientHost h) throws Exception {
        List<ModelWatch> candidates = h.watches().stream().filter(w -> w.live && !w.appGone && !w.throwNext
                && w.subscription != null).toList();
        long present = shared.watches.stream().filter(w -> w.live && !w.appGone).count();
        if (candidates.isEmpty() || (h == shared && present < 2)) {
            return;
        }
        ModelWatch w = candidates.get(rng.nextInt(candidates.size()));
        cancelledSubscribers++;
        if (rng.nextBoolean()) {
            note(w.name + ": the application cancels its subscription");
            w.appGone = true;
            w.subscription.cancel();
        } else {
            w.throwNext = true;
            w.request(1);
        }
        if (h.conn != null) {
            h.conn.up();
        }
    }

    void checkCursors() {
        for (ClientHost h : List.of(shared, dedicated)) {
            for (ModelWatch w : h.watches()) {
                if (w.live && w.ws != null) {
                    long held = heldBytes(w.ws);
                    maxHeldBytes = Math.max(maxHeldBytes, held);
                    // The bound parks the reader once reached; one frame past it (a base, or one commit's event) may
                    // still land, and one base can carry a whole shard (W5-10, round-7 V7-7).
                    check(held <= BYTES_CAP + 4096, w.name + ": " + held + " bytes of events held for the application, "
                            + "past the delivery bound " + BYTES_CAP + " (W5-10)");
                    check(!w.appGone || held == 0, w.name + ": " + held + " bytes held for an application that "
                            + "cancelled its subscription (W5-10: the driver MUST then hold nothing more for it)");
                }
            }
        }
        for (ModelWatch w : shared.watches) {
            if (w.live) {
                w.checkCursor(w.ws.cursorVector(), "Watch.cursor()");
            }
        }
        dedicated.watch.checkCursor(dedicated.watch.ws.cursorVector(), "Watch.cursor()");
        dedicated.watch.checkCursor(dedicated.store.load("ded").orElse(null), "the persisted cursor");
    }

    long appDeliveries() {
        long n = 0;
        for (ClientHost h : List.of(shared, dedicated)) {
            for (ModelWatch w : h.watches()) {
                n += w.events + w.bases;
            }
        }
        return n;
    }

    String stats() {
        long events = 0;
        long bases = 0;
        for (ClientHost h : List.of(shared, dedicated)) {
            for (ModelWatch w : h.watches()) {
                events += w.events;
                bases += w.bases;
            }
        }
        return "events=" + events + " bases=" + bases + " frames=" + delivered + " restarts=" + restarts + " closes="
                + closes + " cancelledSubscribers=" + cancelledSubscribers + " serverRestarts=" + serverRestarts
                + " installs=" + installs + " laggingConnects="
                + laggingConnects + " sharedWatches=" + sharedWatches + " drops=" + drops + " maxHeldBytes="
                + maxHeldBytes + " ignoredBases=" + dedicated.watch.ignoredBases;
    }

    void throwFailures() {
        if (!failures.isEmpty()) {
            throw failures.get(0);
        }
    }

    void play() throws Exception {
        note("seed " + seed + " config " + config);
        shared.addWatch();
        shared.connect(pickNode());
        dedicated.connect(pickNode());
        for (int i = 0; i < options.steps(); i++) {
            step();
            throwFailures();
        }
        quiesce();
    }

    void quiesce() throws Exception {
        note("quiesce");
        for (Node n : nodes) {
            for (int g = 0; g < N; g++) {
                while (n.behind(g)) {
                    n.applyNext(g, true);
                }
                if (n.floorOwed[g]) {
                    n.raiseFloor(g);
                }
            }
        }
        for (ClientHost h : List.of(shared, dedicated)) {
            for (ModelWatch w : h.watches()) {
                w.request(Long.MAX_VALUE);
            }
        }
        int idle = 0;
        for (int round = 0; round < 1500 && idle < 40; round++) {
            long before = appDeliveries();
            for (ClientHost h : List.of(shared, dedicated)) {
                if (!h.connectedNow()) {
                    h.connect(nodes[round % 2]);
                    idle = 0;
                }
                clock.now += 30;
                pump(h, 64);
            }
            idle = appDeliveries() == before ? idle + 1 : 0;
            checkCursors();
            throwFailures();
        }
        if (DEBUG) {
            for (ClientHost h : List.of(shared, dedicated)) {
                if (h.conn != null) {
                    note(h.name + " driver:" + Verify8DriverSeam.describe(h.conn.driver) + " wire=" + h.conn.wire.size()
                            + "/" + h.conn.capacity + " stores=" + h.conn.node.applied[0] + "," + h.conn.node.applied[1]
                            + "," + h.conn.node.applied[2]);
                }
            }
        }
        for (ClientHost h : List.of(shared, dedicated)) {
            for (ModelWatch w : h.watches()) {
                if (w.live && !w.appGone) {
                    w.checkConverged();
                }
            }
        }
        demotions += shared.conn == null ? 0 : Verify8DriverSeam.demotions(shared.conn.driver);
    }

    void close() {
        try {
            loop.close();
        } catch (Exception ignored) {
            // best effort
        }
    }
}
