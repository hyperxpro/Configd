package io.configd.distribution.fanout;

import io.configd.distribution.CommitNotification;
import io.configd.distribution.CommitNotificationSource;
import io.configd.distribution.FanOutBuffer;
import io.configd.distribution.ReplaySource;
import io.configd.distribution.SnapshotReplaySource;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.ErrorCode;
import io.configd.distribution.wire.WatchCursor;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigMutation;
import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import io.configd.store.VersionedValue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 8, properties P11-P14 (the round-7 control-frame hold, RFC 02 W5-5, W5-8, W7-5, W7-7): a seeded run
 * of one {@link FanOutConnectionDriver} on its session-thread seam whose bounded transport refuses offers at random and
 * stays congested for runs of sweeps, while watches are created (valid, invalid, at a stale topology epoch, with a
 * reused id), cancelled and revoked by a policy change, over three shards with commits. Checked on the wire:
 * <ul>
 *   <li>P11: the router's control frames ({@code WATCH_CREATED}, every {@code WATCH_CANCELED}) appear in exactly the
 *       order the commands produced them, none lost, none duplicated;</li>
 *   <li>P12: no data frame of a watch precedes its {@code WATCH_CREATED} or follows its {@code WATCH_CANCELED};</li>
 *   <li>P13: a rejected or revoked watch gets no data frame at all after the reject;</li>
 *   <li>P14: a connection whose client never reads is closed once more than {@code 2 x} the live-watch cap of control
 *       frames are held, and not before.</li>
 * </ul>
 */
@Timeout(300)
class Verify8ControlFrameOrderPropertyTest {

    private static final int SEEDS = Integer.getInteger("verify8.seeds", 60);
    private static final int N = 3;

    private static final class Congestible implements TransportSink {
        final List<EdgeFrame> sent = new ArrayList<>();
        final Random rng;
        int refuseFor;
        double refuseP;
        boolean closed;

        Congestible(Random rng) {
            this.rng = rng;
        }

        @Override
        public boolean offer(EdgeFrame frame) {
            if (closed) {
                return false;
            }
            if (refuseFor > 0 || rng.nextDouble() < refuseP) {
                return false;
            }
            sent.add(frame);
            return true;
        }

        @Override
        public void close(ErrorCode code, String message) {
            closed = true;
        }
    }

    @Test
    void controlFramesKeepTheirOrderAndFenceTheirWatchesDataUnderBackpressure() {
        int held = 0;
        int revoked = 0;
        for (int i = 0; i < SEEDS; i++) {
            long seed = 0xC0F8L + i;
            try {
                int[] r = run(seed);
                held += r[0];
                revoked += r[1];
            } catch (AssertionError e) {
                throw new AssertionError("seed " + seed + ": " + e.getMessage(), e);
            }
        }
        assertTrue(held > SEEDS && revoked > 0, "the run went vacuous: held=" + held + " revoked=" + revoked);
    }

    private int[] run(long seed) {
        Random rng = new Random(seed);
        FakeClock clock = new FakeClock(1_000L);
        Congestible out = new Congestible(rng);
        out.refuseP = 0.1 + rng.nextDouble() * 0.4;
        List<ErrorCode> teardowns = new ArrayList<>();
        FanOutBuffer[] buffers = new FanOutBuffer[N];
        ConfigSnapshot[] stores = new ConfigSnapshot[N];
        Map<Integer, CommitNotificationSource> sources = new LinkedHashMap<>();
        Map<Integer, ReplaySource> replays = new LinkedHashMap<>();
        int[] gids = new int[N];
        for (int g = 0; g < N; g++) {
            final int gg = g;
            buffers[g] = new FanOutBuffer(4 + rng.nextInt(16));
            stores[g] = new ConfigSnapshot(HamtMap.empty(), 0L, 0L);
            sources.put(g, buffers[g]);
            replays.put(g, new SnapshotReplaySource(() -> stores[gg]));
            gids[g] = g;
        }
        int[] all = gids.clone();
        ShardResolver resolver = t -> t.targetKind() == EdgeFrame.WATCH_TARGET_KEY
                ? new int[]{Integer.parseInt(t.path().substring(2, 3))} : all.clone();
        long[] policyVersion = {1L};
        Set<String> forbidden = new HashSet<>();
        Map<Long, String> pathOf = new HashMap<>();
        WatchAuthorizer authorizer = new WatchAuthorizer() {
            @Override
            public boolean authorizeWatch(String principal, Set<String> roles, WatchTarget target) {
                return !forbidden.contains(target.path());
            }

            @Override
            public long policyVersion() {
                return policyVersion[0];
            }
        };
        FanOutConnectionDriver driver = new FanOutConnectionDriver(sources, replays, gids, resolver,
                WatchCursor.INITIAL_TOPOLOGY_EPOCH, out, FanOutConfig.defaults(), FanOutSessionMetrics.NOOP, clock,
                new SlowConsumerGovernor(new SlowConsumerPolicyConfig(10_000L, 1_000, 1_000, 60_000L, 60_000L, 3,
                        3_600_000L, 3_600_000L, 4_096), FanOutSessionMetrics.NOOP),
                "edge-1", (code, msg) -> teardowns.add(code), authorizer);

        List<String> expectedControl = new ArrayList<>();
        Set<Long> live = new HashSet<>();
        List<Long> registered = new ArrayList<>();
        long attempts = 0;
        long nextId = 1;
        int revocations = 0;
        int heldMax = 0;
        long[] seq = new long[N];
        for (int step = 0; step < 300 && teardowns.isEmpty(); step++) {
            int r = rng.nextInt(100);
            if (r < 12) {
                // A create: valid (from-now or initial state), at a stale epoch, invalid, or a reused id.
                int kind = rng.nextInt(10);
                List<Long> ended = registered.stream().filter(x -> !live.contains(x)).toList();
                if (kind == 9 && ended.isEmpty()) {
                    kind = 0;
                }
                // A reused id is one the server registered and that has ended (W2-8: never reused even after it was
                // canceled); a refused create burns nothing, and a live id is never re-sent by any client we model.
                long id = kind == 9 ? ended.get(rng.nextInt(ended.size())) : nextId++;
                int targetKind = rng.nextBoolean() ? EdgeFrame.WATCH_TARGET_KEY : EdgeFrame.WATCH_TARGET_PREFIX;
                long unique = ++attempts; // every create names its own path, so a revocation forbids only its watch
                String path = targetKind == EdgeFrame.WATCH_TARGET_KEY ? "/g" + rng.nextInt(N) + "/k" + unique
                        : "/g" + rng.nextInt(N) + "/p" + unique + "/";
                WatchCursor cursor = kind == 8 ? WatchCursor.fromNow(7L) : WatchCursor.fromNow();
                int flags = rng.nextBoolean() ? EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT : 0;
                byte[] p = (kind == 7 ? "no-slash" : path).getBytes(StandardCharsets.UTF_8);
                driver.onInboundFrame(new EdgeFrame.WatchCreate(id, 0, targetKind, p, cursor, flags));
                driver.drainInboundCommands();
                if (kind == 7) {
                    expectedControl.add("CANCELED " + id + " BAD_SUBSCRIBE");
                } else if (kind == 9) {
                    expectedControl.add("CANCELED " + id + " BAD_SUBSCRIBE");
                } else if (kind == 8) {
                    expectedControl.add("CANCELED " + id + " STALE_TOPOLOGY");
                } else {
                    expectedControl.add("CREATED " + id);
                    live.add(id);
                    registered.add(id);
                    pathOf.put(id, path);
                }
            } else if (r < 18 && !live.isEmpty()) {
                long id = live.stream().skip(rng.nextInt(live.size())).findFirst().orElseThrow();
                driver.onInboundFrame(new EdgeFrame.WatchCancel(id));
                driver.drainInboundCommands();
                expectedControl.add("CANCELED " + id + " SERVER_SHUTDOWN");
                live.remove(id);
            } else if (r < 21 && !live.isEmpty()) {
                // A policy change revokes one live watch (W7-7).
                long id = live.stream().skip(rng.nextInt(live.size())).findFirst().orElseThrow();
                forbidden.add(pathOf.get(id));
                policyVersion[0]++;
                driver.maybeReauthorizeWatches();
                expectedControl.add("CANCELED " + id + " NOT_AUTHORIZED");
                live.remove(id);
                revocations++;
            } else if (r < 50) {
                int g = rng.nextInt(N);
                long s = ++seq[g];
                String key = "/g" + g + "/k" + (1 + rng.nextInt((int) Math.max(1, nextId)));
                byte[] v = ("v" + s).getBytes(StandardCharsets.UTF_8);
                stores[g] = new ConfigSnapshot(stores[g].data().put(key, new VersionedValue(v, s, 0L)), s, 0L);
                buffers[g].publish(new CommitNotification(s, 1_000L + s, new ConfigDelta(s - 1, s,
                        List.of(new ConfigMutation.Put(key, v)))));
            } else if (r < 55) {
                out.refuseFor = 1 + rng.nextInt(6); // a congested run of sweeps
            } else {
                clock.advance(1 + rng.nextInt(60));
                driver.sweep(clock.now());
                if (out.refuseFor > 0) {
                    out.refuseFor--;
                }
                long ackTo = 0;
                for (long s : seq) {
                    ackTo = Math.max(ackTo, s);
                }
                if (nextId > 1) { // a CURSOR_ACK is never a connection's first frame
                    driver.onInboundFrame(new EdgeFrame.CursorAck(ackTo));
                    driver.drainInboundCommands();
                }
            }
            heldMax = Math.max(heldMax, expectedControl.size() - controlOf(out.sent).size());
        }
        out.refuseFor = 0;
        out.refuseP = 0;
        for (int i = 0; i < 50 && teardowns.isEmpty(); i++) {
            clock.advance(60);
            driver.sweep(clock.now());
        }
        assertEquals(List.of(), teardowns, "an honest, eventually reading client was torn down");
        assertEquals(expectedControl, controlOf(out.sent), "P11: the control frames on the wire are not the ones the "
                + "commands produced, in their order");
        checkFencing(out.sent);
        return new int[]{heldMax, revocations};
    }

    private static List<String> controlOf(List<EdgeFrame> sent) {
        List<String> out = new ArrayList<>();
        for (EdgeFrame f : sent) {
            if (f instanceof EdgeFrame.WatchCreated c) {
                out.add("CREATED " + c.watchId());
            } else if (f instanceof EdgeFrame.WatchCanceled c) {
                out.add("CANCELED " + c.watchId() + " " + c.code());
            }
        }
        return out;
    }

    private static void checkFencing(List<EdgeFrame> sent) {
        Set<Long> created = new HashSet<>();
        Set<Long> ended = new HashSet<>();
        for (EdgeFrame f : sent) {
            Long id = switch (f) {
                case EdgeFrame.WatchEvent e -> e.watchId();
                case EdgeFrame.WatchProgress p -> p.watchId();
                case EdgeFrame.WatchSnapshotBegin b -> b.watchId();
                case EdgeFrame.WatchSnapshotChunk c -> c.watchId();
                case EdgeFrame.WatchSnapshotEnd e -> e.watchId();
                default -> null;
            };
            if (f instanceof EdgeFrame.WatchCreated c) {
                created.add(c.watchId());
            } else if (f instanceof EdgeFrame.WatchCanceled c) {
                ended.add(c.watchId());
            } else if (id != null) {
                assertTrue(created.contains(id), "P12: a " + f.type() + " of watch " + id + " before its WATCH_CREATED");
                assertTrue(!ended.contains(id), "P12/P13: a " + f.type() + " of watch " + id
                        + " after its WATCH_CANCELED");
            }
        }
    }

    /** P14: a client that never reads is closed past 2x the live-watch cap of held control frames, not before. */
    @Test
    void aClientThatNeverReadsIsClosedPastTwiceTheWatchCapOfHeldControlFrames() {
        Random rng = new Random(7);
        Congestible out = new Congestible(rng);
        List<ErrorCode> teardowns = new ArrayList<>();
        FanOutBuffer buffer = new FanOutBuffer(16);
        FanOutConnectionDriver driver = new FanOutConnectionDriver(Map.of(0, buffer),
                Map.of(0, new SnapshotReplaySource(() -> new ConfigSnapshot(HamtMap.empty(), 0L, 0L))), new int[]{0},
                t -> new int[]{0}, WatchCursor.INITIAL_TOPOLOGY_EPOCH, out, FanOutConfig.defaults(),
                FanOutSessionMetrics.NOOP, new FakeClock(1_000L),
                new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), FanOutSessionMetrics.NOOP), "edge-1",
                (code, msg) -> teardowns.add(code), (p, r, t) -> true);
        out.refuseFor = Integer.MAX_VALUE;
        int cap = FanOutConnectionDriver.MAX_PENDING_CONTROL_FRAMES;
        ArrayDeque<Long> ids = new ArrayDeque<>();
        int produced = 0;
        for (long id = 1; id <= cap; id++) {
            // Alternate creates and cancels so the live-watch cap never refuses them first.
            driver.onInboundFrame(new EdgeFrame.WatchCreate(id, 0, EdgeFrame.WATCH_TARGET_KEY,
                    ("/g0/k" + id).getBytes(StandardCharsets.UTF_8), WatchCursor.fromNow(), 0));
            driver.drainInboundCommands();
            produced++;
            assertTrue(teardowns.isEmpty() || produced > cap, "P14: closed with only " + produced + " held");
            ids.add(id);
            if (ids.size() > 8) {
                driver.onInboundFrame(new EdgeFrame.WatchCancel(ids.poll()));
                driver.drainInboundCommands();
                produced++;
                assertTrue(teardowns.isEmpty() || produced > cap, "P14: closed with only " + produced + " held");
            }
            if (!teardowns.isEmpty()) {
                break;
            }
        }
        // cap creates plus (cap - 8) cancels have been held; well past 2x the live cap.
        assertEquals(List.of(ErrorCode.SERVER_SHUTDOWN), teardowns, "P14: a client that never reads must be closed "
                + "once the held control frames pass " + cap);
        assertTrue(out.sent.isEmpty(), "nothing was sent to a client that never read");
    }
}
