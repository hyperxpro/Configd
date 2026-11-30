package io.configd.distribution.fanout;

import io.configd.distribution.FanOutBuffer;
import io.configd.distribution.SnapshotReplaySource;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.ErrorCode;
import io.configd.distribution.wire.WatchCursor;
import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 8, finding V8-7 (MEDIUM, CONFIRMED; found by {@code Verify8EndToEndWatchModelTest} seed 9317927):
 * the coalesced {@code WATCH_PROGRESS} burst of one idle heartbeat is one frame per live watch, offered in one go, so a
 * connection with more live watches than its outbound queue holds tears itself down on its first idle heartbeat.
 *
 * <p><b>Clauses.</b> RFC 02 W5-7: the server "MUST emit {@code WATCH_PROGRESS} periodically for an otherwise-idle
 * watch"; W2-8 / W8-6a: many watches are multiplexed over one connection (the reference server admits up to
 * {@code MAX_LIVE_WATCHES_PER_CONNECTION} = 1024 per connection); W8-6: a slow consumer is handled by the
 * demote/quarantine ladder, never by closing a healthy connection.
 *
 * <p><b>Scenario.</b> One shard, nothing committed, a transport whose outbound queue holds 64 frames (the bound both
 * reference transports use) and which the writer drains completely between session sweeps (a fast client). 70 from-now
 * KEY watches are created on the connection. When the core's idle heartbeat comes due, {@code WatchMultiplexSink}
 * forwards it to {@code FanOutConnectionDriver.onIdleProgress}, which offers one {@code WATCH_PROGRESS} per live watch;
 * the 65th is refused, {@code emitCoalescedProgress} returns false, the core reads the refused heartbeat as "the
 * transport is gone" ({@code FanOutSessionCore.emit} marks itself {@code CLOSED}) and the session loop tears the
 * connection down. In the end-to-end model the same burst, ten watches on a ten-frame queue, filled the queue in every
 * sweep ahead of the later shards' owed bases, which were then never sent.
 *
 * <p><b>Consequence.</b> A connection carrying more watches than its queue holds cannot stay up past its first idle
 * heartbeat (250 ms by default); the client reconnects, re-creates every watch with {@code with_initial_snapshot}
 * (round 7), and dies again on the next heartbeat; each connection lasts under the client's 1 s stability window, so the
 * client gives every watch up after about eleven rounds (V8-2). Below the queue size the burst still crowds data and
 * owed bases out of the queue (demotions, V8-4). Fix direction: emit progress for a bounded number of watches per sweep
 * (round-robin, resuming where the last burst stopped), and never treat a refused progress frame as a dead transport.
 */
class Verify8ProgressBurstFindingTest {

    /** A bounded outbound queue that the writer empties between sweeps. */
    private static final class BoundedQueue implements TransportSink {
        final ArrayDeque<EdgeFrame> queue = new ArrayDeque<>();
        final List<EdgeFrame> written = new ArrayList<>();
        final int capacity;

        BoundedQueue(int capacity) {
            this.capacity = capacity;
        }

        @Override
        public boolean offer(EdgeFrame frame) {
            if (queue.size() >= capacity) {
                return false;
            }
            queue.addLast(frame);
            return true;
        }

        @Override
        public void close(ErrorCode code, String message) {
        }

        void drain() {
            written.addAll(queue);
            queue.clear();
        }
    }

    /** {@code watches} idle from-now KEY watches on one shard, over a queue of {@code capacity} drained per sweep. */
    private static final class Run {
        final FakeClock clock = new FakeClock(1_000L);
        final BoundedQueue out;
        final List<ErrorCode> teardowns = new ArrayList<>();
        final FanOutConnectionDriver driver;
        final int watches;
        boolean closed;

        Run(int watches, int capacity) {
            this.watches = watches;
            out = new BoundedQueue(capacity);
            FanOutBuffer buffer = new FanOutBuffer(64);
            driver = new FanOutConnectionDriver(Map.of(0, buffer),
                    Map.of(0, new SnapshotReplaySource(() -> new ConfigSnapshot(HamtMap.empty(), 0L, 0L))),
                    new int[]{0}, t -> new int[]{0}, WatchCursor.INITIAL_TOPOLOGY_EPOCH, out, FanOutConfig.defaults(),
                    FanOutSessionMetrics.NOOP, clock,
                    new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), FanOutSessionMetrics.NOOP), "edge-1",
                    (code, msg) -> teardowns.add(code), (p, r, t) -> true);
            for (long id = 1; id <= watches; id++) {
                driver.onInboundFrame(new EdgeFrame.WatchCreate(id, 0, EdgeFrame.WATCH_TARGET_KEY,
                        ("/a/k" + id).getBytes(StandardCharsets.UTF_8), WatchCursor.fromNow(), 0));
                driver.drainInboundCommands();
                out.drain(); // the writer keeps up with the WATCH_CREATED acks
            }
            assertEquals(watches, out.written.stream().filter(f -> f instanceof EdgeFrame.WatchCreated).count(),
                    "precondition: every watch was created");
        }

        void sweeps(int n, long stepMillis) {
            for (int i = 0; i < n && !closed; i++) {
                clock.advance(stepMillis);
                driver.sweep(clock.now());
                out.drain();
                closed = Verify8Cores.anyClosed(driver);
            }
        }

        /** WATCH_PROGRESS frames each watch was sent, by watch id. */
        Map<Long, Long> progressPerWatch() {
            Map<Long, Long> n = new java.util.TreeMap<>();
            for (long id = 1; id <= watches; id++) {
                n.put(id, 0L);
            }
            out.written.stream().filter(f -> f instanceof EdgeFrame.WatchProgress)
                    .forEach(f -> n.merge(((EdgeFrame.WatchProgress) f).watchId(), 1L, Long::sum));
            return n;
        }
    }

    @Test
    void aConnectionWithMoreWatchesThanItsQueueSurvivesItsIdleHeartbeats() {
        Run run = new Run(70, 64);
        run.sweeps(20, 100); // the default heartbeat is 250 ms
        long progress = run.out.written.stream().filter(f -> f instanceof EdgeFrame.WatchProgress).count();
        assertTrue(!run.closed && run.teardowns.isEmpty(), "a connection with " + run.watches + " idle watches and a "
                + "64-frame queue that is drained between sweeps closed its core on an idle heartbeat (" + progress
                + " WATCH_PROGRESS frames were accepted): the coalesced progress burst is one frame per watch");
    }

    /** Each sweep sends a bounded share of a round, and the rotation reaches every watch equally often. */
    @Test
    void everyWatchGetsItsBookmarksInTurnABoundedShareEachSweep() {
        Run run = new Run(70, 64);
        run.sweeps(1, 1); // anchors the idle cadence
        int before = run.out.written.size();
        run.sweeps(1, FanOutConfig.defaults().heartbeatMs());
        assertEquals(FanOutConnectionDriver.MAX_PROGRESS_FRAMES_PER_SWEEP, run.out.written.size() - before,
                "the sweep whose heartbeat started the round sends one bounded share of it");
        run.sweeps(40, 50);
        Map<Long, Long> perWatch = run.progressPerWatch();
        long min = perWatch.values().stream().mapToLong(Long::longValue).min().orElseThrow();
        long max = perWatch.values().stream().mapToLong(Long::longValue).max().orElseThrow();
        assertTrue(min >= 1 && max - min <= 1, "bookmarks are not shared out in turn: " + perWatch);
        assertTrue(!run.closed && run.teardowns.isEmpty(), "closed: " + run.teardowns);
    }

    /**
     * A queue smaller than one sweep's share refuses bookmarks every sweep: the connection stays up, the refused
     * bookmark is retried first, and every watch still gets its bookmarks in turn.
     */
    @Test
    void aRefusedBookmarkIsRetriedAndNeverClosesTheConnection() {
        Run run = new Run(70, 5);
        run.sweeps(60, 50);
        Map<Long, Long> perWatch = run.progressPerWatch();
        long min = perWatch.values().stream().mapToLong(Long::longValue).min().orElseThrow();
        long max = perWatch.values().stream().mapToLong(Long::longValue).max().orElseThrow();
        assertTrue(!run.closed && run.teardowns.isEmpty(), "a refused WATCH_PROGRESS closed the connection");
        assertTrue(min >= 2 && max - min <= 1, "bookmarks are not shared out in turn under refusals: " + perWatch);
    }

    /** Reads the driver's cores (package-private state) without changing them. */
    static final class Verify8Cores {
        @SuppressWarnings("unchecked")
        static boolean anyClosed(FanOutConnectionDriver driver) {
            try {
                java.lang.reflect.Field f = FanOutConnectionDriver.class.getDeclaredField("cores");
                f.setAccessible(true);
                for (FanOutSessionCore c : ((Map<Integer, FanOutSessionCore>) f.get(driver)).values()) {
                    if (c.state() == FanOutSessionCore.SessionState.CLOSED) {
                        return true;
                    }
                }
                return false;
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }
    }
}
