package io.configd.edge;

import io.configd.common.Clock;
import io.configd.distribution.CommitNotification;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeSnapshotCodec;
import io.configd.distribution.wire.ErrorCode;
import io.configd.observability.InvariantMonitor;
import io.configd.observability.MetricsRegistry;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigMutation;
import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import io.configd.store.VersionedValue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 7, the edge node's subscribe plane across a topology epoch change during a write storm (RFC 06
 * F5-3, F6-6a, F6-8, F10-1c, F10-1f; RFC 02 W6-1; RFC 07 E3-1 code 12): a seeded model drives the real
 * {@link EdgeClientCore} (the edge node's protocol brain) through connections to serving nodes that answer exactly as
 * {@code FanOutConnectionDriver}'s legacy plane does - a positioned {@code SUBSCRIBE} of another epoch is refused
 * {@code STALE_TOPOLOGY}, a cursor-0 one of another epoch is served with every snapshot naming the node's epoch in
 * trailer TLV {@code 0x0003}, a cursor-0 one always gets a snapshot when data exists, a resume in the window tails -
 * while the store commits continuously (a NOTIFY stream that carries no HEARTBEAT), a reshard moves the deployment
 * from epoch 1 to epoch 2 (a fresh history whose versions restart low), some connections reach a node still at
 * epoch 1 (a rolling change, behind the edge), snapshots arrive in many chunks with reads between them, connections
 * drop mid-transfer, and the server demotes the session to a catch-up snapshot.
 *
 * <p>After every frame the model checks what an edge's readers may see: the view is exactly the genuine state of the
 * history of the epoch the edge names, at the version it reports (never a mix of epochs, never a partial snapshot,
 * never an emptied view); within an epoch the version never moves back; and the resume cursor names that epoch's
 * position. It also checks liveness both ways: a NOTIFY stream without HEARTBEATs is never mistaken for a dead server
 * (F6-8), and a server that goes silent is detected within the deadline. At the end the edge holds epoch 2's state.
 */
@Timeout(120)
class Verify7EdgeEpochStormModelTest {

    private static final int SEEDS = Integer.getInteger("verify7.seeds", 60);
    private static final long FIRST_SEED = Long.getLong("verify7.seed", 0xED6EL);
    private static final long HEARTBEAT_MS = EdgeClientCore.DEFAULT_HEARTBEAT_MS;
    private static final int SILENCE_FACTOR = EdgeClientCore.DEFAULT_SILENCE_FACTOR;

    @Test
    void theEdgeNeverServesAMixedPartialOrRolledBackViewAndFollowsTheReshard() {
        int adopted = 0;
        int staleRefusals = 0;
        int rollingNodes = 0;
        int midTransferDrops = 0;
        for (int i = 0; i < SEEDS; i++) {
            long seed = FIRST_SEED + i;
            Run run = new Run(seed);
            try {
                run.play();
            } catch (AssertionError e) {
                throw new AssertionError("seed " + seed + ": " + e.getMessage() + "\ntrace: " + run.trace(), e);
            }
            adopted += run.core.topologyEpochChanges();
            staleRefusals += run.core.staleTopologyRefusals();
            rollingNodes += run.rollingNodes;
            midTransferDrops += run.midTransferDrops;
        }
        assertTrue(adopted > 0 && staleRefusals > 0 && rollingNodes > 0 && midTransferDrops > 0,
                "adopted=" + adopted + " stale=" + staleRefusals + " rolling=" + rollingNodes
                        + " midTransferDrops=" + midTransferDrops);
    }

    static final class History {
        final long epoch;
        final List<Map<String, String>> commits = new ArrayList<>();

        History(long epoch) {
            this.epoch = epoch;
        }

        long latest() {
            return commits.size();
        }

        Map<String, String> stateAt(long v) {
            Map<String, String> st = new TreeMap<>();
            for (int i = 0; i < v; i++) {
                commits.get(i).forEach((k, val) -> {
                    if (val == null) {
                        st.remove(k);
                    } else {
                        st.put(k, val);
                    }
                });
            }
            return st;
        }

        ConfigSnapshot snapshotAt(long v) {
            HamtMap<String, VersionedValue> data = HamtMap.empty();
            for (Map.Entry<String, String> e : stateAt(v).entrySet()) {
                data = data.put(e.getKey(), new VersionedValue(e.getValue().getBytes(StandardCharsets.UTF_8), v, v));
            }
            return new ConfigSnapshot(data, v, v);
        }

        CommitNotification notification(long s, long ts) {
            List<ConfigMutation> ms = new ArrayList<>();
            commits.get((int) s - 1).forEach((k, v) -> ms.add(v == null ? new ConfigMutation.Delete(k)
                    : new ConfigMutation.Put(k, v.getBytes(StandardCharsets.UTF_8))));
            return new CommitNotification(s, ts, new ConfigDelta(s - 1, s, ms));
        }
    }

    static final class ManualClock implements Clock {
        long now = 1_000_000L;

        @Override
        public long currentTimeMillis() {
            return now;
        }

        @Override
        public long nanoTime() {
            return now * 1_000_000L;
        }
    }

    final class Run {
        final long seed;
        final Random rng;
        final ManualClock clock = new ManualClock();
        final Map<Long, History> histories = new HashMap<>();
        final List<String> trace = new ArrayList<>();
        final EdgeClientCore core;
        long epochNow = 1L;
        boolean resharded;
        int rollingNodes;
        int midTransferDrops;

        /** The connection the edge is on. */
        long nodeEpoch;
        long nodeFrozenAt = -1; // a node behind the reshard holds epoch 1 only up to here
        boolean namesEpoch;
        long sessionPos = -1; // what the node has drained to this session (-1: no session)
        final List<EdgeFrame> pendingSnapshot = new ArrayList<>();
        boolean connected;
        long lastFrameAt;
        long epochSeen;
        long versionSeen = -1;

        Run(long seed) {
            this.seed = seed;
            this.rng = new Random(seed);
            histories.put(1L, new History(1L));
            MetricsRegistry metrics = new MetricsRegistry();
            core = new EdgeClientCore(clock, new InvariantMonitor(metrics, false),
                    metrics.counter(StalenessTracker.IMPLAUSIBLE_METRIC), StrongReadKeyClass.DEFAULT,
                    frame -> true, HEARTBEAT_MS, SILENCE_FACTOR, null, null, new PoisonPillPolicy());
            epochSeen = core.topologyEpoch();
        }

        String trace() {
            return String.join(" | ", trace.subList(Math.max(0, trace.size() - 70), trace.size()));
        }

        void note(String s) {
            trace.add(s);
        }

        void play() {
            for (int i = 0; i < 3 + rng.nextInt(5); i++) {
                commit();
            }
            connect();
            int steps = 200 + rng.nextInt(150);
            int reshardAt = 40 + rng.nextInt(steps - 80);
            for (int step = 0; step < steps; step++) {
                if (step == reshardAt) {
                    reshard();
                }
                int r = rng.nextInt(100);
                if (r < 30) {
                    commit();
                } else if (r < 73) {
                    serverSends();
                } else if (r < 76) {
                    storm();
                } else if (r < 79) {
                    drop("reset");
                } else if (r < 82) {
                    demote();
                } else {
                    advance(10 + rng.nextInt(40));
                }
                if (!connected) {
                    reconnect();
                }
            }
            quiesce();
        }

        History h(long epoch) {
            return histories.get(epoch);
        }

        void commit() {
            History hist = h(epochNow);
            Map<String, String> muts = new LinkedHashMap<>();
            for (int i = 0; i < 1 + rng.nextInt(2); i++) {
                muts.put("k" + rng.nextInt(5), rng.nextInt(4) == 0 ? null : "e" + epochNow + "v" + rng.nextInt(1000));
            }
            hist.commits.add(muts);
            note("commit e" + epochNow + "@" + hist.latest() + muts.keySet());
        }

        /** The deployment moves to epoch 2: a fresh history (its versions restart) seeded with epoch 1's state. */
        void reshard() {
            History next = new History(2L);
            Map<String, String> seedState = h(1L).stateAt(h(1L).latest());
            if (!seedState.isEmpty()) {
                next.commits.add(new LinkedHashMap<>(seedState));
            }
            histories.put(2L, next);
            nodeFrozenAt = h(1L).latest();
            epochNow = 2L;
            resharded = true;
            note("RESHARD to epoch 2");
            drop("the node restarts into the new topology");
        }

        // ---- the shell: reconnect + SUBSCRIBE, and the node's answer ----------------------------------------

        void reconnect() {
            drainDirectives();
            connected = false;
            connect();
        }

        void connect() {
            core.onReconnected();
            long asked = core.topologyEpoch();
            long cursor = core.subscribeCursor();
            // A rolling change: one connection in four after the reshard reaches a node still at epoch 1.
            boolean rolling = resharded && rng.nextInt(4) == 0;
            nodeEpoch = rolling ? 1L : epochNow;
            if (rolling) {
                rollingNodes++;
            }
            connected = true;
            sessionPos = -1;
            pendingSnapshot.clear();
            note("SUBSCRIBE(e" + asked + ", " + cursor + ") -> node e" + nodeEpoch);
            boolean otherEpoch = asked != nodeEpoch;
            if (otherEpoch && cursor != 0L) {
                frame(new EdgeFrame.ErrorClose(ErrorCode.STALE_TOPOLOGY, "superseded topology epoch"));
                connected = false;
                return;
            }
            namesEpoch = otherEpoch;
            long latest = nodeLatest();
            boolean snapshotFirst = namesEpoch || (latest > 0 && cursor == 0L);
            if (cursor > 0 && cursor <= latest && rng.nextInt(6) == 0) {
                snapshotFirst = true; // the cursor fell behind the node's ring (F10-1c)
            }
            frame(new EdgeFrame.SubscribeOk(latest, snapshotFirst ? EdgeFrame.Mode.SNAPSHOT_FIRST
                    : EdgeFrame.Mode.TAIL));
            if (snapshotFirst) {
                queueSnapshot();
            } else {
                sessionPos = cursor; // a resume tails after the cursor (in this model a node never trails the edge)
            }
        }

        long nodeLatest() {
            long l = h(nodeEpoch).latest();
            return nodeEpoch == 1L && nodeFrozenAt >= 0 ? Math.min(l, nodeFrozenAt) : l;
        }

        void queueSnapshot() {
            long v = nodeLatest();
            byte[] body = EdgeSnapshotCodec.serialize(h(nodeEpoch).snapshotAt(v));
            if (namesEpoch) {
                body = EdgeSnapshotCodec.appendTopologyEpoch(body, nodeEpoch);
            }
            List<EdgeFrame.SnapshotChunk> chunks = EdgeSnapshotCodec.chunk(body, 7 + rng.nextInt(20));
            pendingSnapshot.add(new EdgeFrame.SnapshotBegin(v, chunks.size(), body.length));
            pendingSnapshot.addAll(chunks);
            pendingSnapshot.add(new EdgeFrame.SnapshotEnd(v));
            sessionPos = -1;
            note("snapshot e" + nodeEpoch + "@" + v + (namesEpoch ? " +TLV" : "") + " in " + chunks.size());
        }

        /** The node sends its next frame: a snapshot piece, a NOTIFY batch, or (only when idle) a HEARTBEAT. */
        void serverSends() {
            if (!connected) {
                return;
            }
            if (!pendingSnapshot.isEmpty()) {
                EdgeFrame f = pendingSnapshot.remove(0);
                if (f instanceof EdgeFrame.SnapshotEnd end) {
                    sessionPos = end.snapshotSeq();
                }
                frame(f);
                if (!pendingSnapshot.isEmpty() && rng.nextInt(12) == 0) {
                    midTransferDrops++;
                    drop("mid-transfer");
                }
                return;
            }
            if (sessionPos < 0) {
                return;
            }
            long latest = nodeLatest();
            if (sessionPos < latest) {
                List<CommitNotification> batch = new ArrayList<>();
                int n = 1 + rng.nextInt(3);
                while (batch.size() < n && sessionPos < latest) {
                    sessionPos++;
                    batch.add(h(nodeEpoch).notification(sessionPos, clock.now));
                }
                frame(new EdgeFrame.Notify(batch));
            } else {
                frame(new EdgeFrame.Heartbeat(latest, clock.now)); // idle: the only time a node sends one
            }
        }

        /**
         * A burst of commits streamed back to back: several silence deadlines of NOTIFY frames and no HEARTBEAT,
         * since a node sends one only when it has nothing else to send (F6-8).
         */
        void storm() {
            for (int i = 0; i < 12 + rng.nextInt(12); i++) {
                commit();
            }
            for (int i = 0; i < 200 && connected && (sessionPos < nodeLatest() || !pendingSnapshot.isEmpty()); i++) {
                serverSends();
            }
        }

        void demote() {
            if (connected && pendingSnapshot.isEmpty() && sessionPos >= 0) {
                frame(new EdgeFrame.ErrorClose(ErrorCode.DEMOTED_TO_CATCHUP, "ack-lag"));
                queueSnapshot();
            }
        }

        void drop(String why) {
            if (connected) {
                note("drop (" + why + ")");
                connected = false;
            }
        }

        void advance(long ms) {
            clock.now += ms;
            core.tick(clock.now);
            drainDirectives();
        }

        /**
         * The shell's loop: the node's frame is handled, then the core is ticked. A write storm sends the next frame
         * within a quarter of the silence deadline, and a node sends a HEARTBEAT only when it has nothing else to send.
         */
        void frame(EdgeFrame f) {
            clock.now += 1 + rng.nextInt((int) Math.max(2, SILENCE_FACTOR * HEARTBEAT_MS / 4));
            lastFrameAt = clock.now;
            note("> " + describe(f));
            core.onFrame(f);
            check();
            core.tick(clock.now);
            drainDirectives();
        }

        /** Acts on the core's directives as the shell does; a silence verdict while frames flow is a defect. */
        List<EdgeClientCore.ConnectionDirective> drainDirectives() {
            List<EdgeClientCore.ConnectionDirective> out = new ArrayList<>();
            EdgeClientCore.ConnectionDirective d;
            while ((d = core.pollDirective()) != null) {
                out.add(d);
                note("directive " + d);
                long silent = clock.now - lastFrameAt;
                if (d instanceof EdgeClientCore.ConnectionDirective.ReconnectNextEndpoint r
                        && r.reason().startsWith("server-silence") && silent <= (long) SILENCE_FACTOR * HEARTBEAT_MS) {
                    throw new AssertionError("a server-silence reconnect with the last frame " + silent + " ms ago "
                            + "(deadline " + SILENCE_FACTOR * HEARTBEAT_MS + " ms): a live stream taken for a dead "
                            + "server (F6-8)");
                }
                connected = false; // the shell reconnects
            }
            return out;
        }

        /** What a reader may see, after every frame. */
        void check() {
            long epoch = core.topologyEpoch();
            long version = core.currentVersion();
            ConfigSnapshot view = core.snapshot();
            History hist = h(epoch);
            assertTrue(hist != null, "the edge names epoch " + epoch + ", which no node serves");
            assertTrue(version <= hist.latest(), "version " + version + " beyond epoch " + epoch + "'s history");
            Map<String, String> got = new TreeMap<>();
            view.data().forEach((k, vv) -> got.put(k, new String(vv.valueUnsafe(), StandardCharsets.UTF_8)));
            assertEquals(hist.stateAt(version), got, "the view at epoch " + epoch + " version " + version
                    + " is not that epoch's state there (a mixed, partial or emptied view)");
            if (epoch == epochSeen) {
                assertTrue(version >= versionSeen, "the view moved back within epoch " + epoch + ": " + versionSeen
                        + " -> " + version);
            } else {
                assertTrue(epoch > epochSeen || resharded, "the edge moved from epoch " + epochSeen + " to " + epoch);
            }
            assertEquals(version, core.cursor(), "the cursor is the view's position");
            epochSeen = epoch;
            versionSeen = version;
        }

        void quiesce() {
            note("quiesce");
            for (int i = 0; i < 5_000; i++) {
                if (!connected || nodeEpoch != epochNow) {
                    reconnect();
                    continue;
                }
                if (pendingSnapshot.isEmpty() && sessionPos >= 0 && sessionPos == nodeLatest()
                        && core.topologyEpoch() == epochNow) {
                    break;
                }
                serverSends();
            }
            assertEquals(epochNow, core.topologyEpoch(), "the edge follows the deployment's epoch");
            assertEquals(h(epochNow).latest(), core.currentVersion(), "the edge caught up");
            // Liveness the other way: a node that stops sending anything is detected within the deadline.
            clock.now += (long) SILENCE_FACTOR * HEARTBEAT_MS + HEARTBEAT_MS;
            core.tick(clock.now);
            List<EdgeClientCore.ConnectionDirective> ds = drainDirectives();
            assertTrue(ds.stream().anyMatch(d -> d instanceof EdgeClientCore.ConnectionDirective.ReconnectNextEndpoint r
                            && r.reason().startsWith("server-silence")),
                    "a silent server was not detected: " + ds);
        }

        String describe(EdgeFrame f) {
            return switch (f) {
                case EdgeFrame.Notify n -> "NOTIFY " + n.notifications().get(0).seq() + ".."
                        + n.notifications().get(n.notifications().size() - 1).seq();
                case EdgeFrame.SnapshotBegin b -> "SNAP_BEGIN@" + b.snapshotSeq();
                case EdgeFrame.SnapshotChunk c -> "CHUNK#" + c.index();
                case EdgeFrame.SnapshotEnd e -> "SNAP_END@" + e.snapshotSeq();
                case EdgeFrame.SubscribeOk ok -> "SUBSCRIBE_OK " + ok.mode() + "@" + ok.latestSeq();
                case EdgeFrame.ErrorClose ec -> "ERROR_CLOSE " + ec.code();
                case EdgeFrame.Heartbeat hb -> "HEARTBEAT " + hb.latestSeq();
                default -> f.getClass().getSimpleName();
            };
        }
    }
}
