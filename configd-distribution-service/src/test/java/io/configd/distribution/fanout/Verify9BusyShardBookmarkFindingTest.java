package io.configd.distribution.fanout;

import io.configd.distribution.wire.ErrorCode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 9, finding V9-1 (HIGH, CONFIRMED): a watch whose target matches nothing on a shard that is being
 * written (a narrow prefix watch on a busy shard) never gets a bookmark, never acknowledges, and its connection is
 * demoted every 256 non-matching commits and quarantined.
 *
 * <p><b>Clauses.</b> RFC 02 W5-7: "The server <b>MUST</b> emit {@code WATCH_PROGRESS} <b>periodically</b> for an
 * otherwise-idle watch"; W4-4 names this exact case as the reason bookmarks exist: "an idle prefix-watcher on a
 * <b>busy</b> shard receives no matching events; if its component does not advance over the non-matching commits, the
 * shard compacts past it and forces an avoidable snapshot resync on reconnect"; W8-6 (the slow-consumer ladder is for
 * a consumer that does not keep up, not one that was sent nothing).
 *
 * <p><b>Scenario.</b> One shard (the default single-shard deployment), one trusted-edge watch of {@code /a/}, the
 * default {@link FanOutConfig} and {@link SlowConsumerPolicyConfig}, and ten writes a second to {@code /b/k}, which the
 * watch does not match. The client reads everything at once and acknowledges, as {@code WatchSession.sendAck} does,
 * the highest position its watch holds: from an event, a base's END, or a bookmark component.
 * <ul>
 *   <li>{@code FanOutSessionCore.drainStreaming} offers each commit as a {@code NOTIFY}; {@code
 *       WatchMultiplexSink.translateNotify} matches it to no watch, sends nothing and returns {@code true}, so the core
 *       counts it as delivered traffic: {@code lastTrafficMillis} moves, {@code highestDeliveredSeq} moves, and the frame
 *       joins {@code inFlightFrameMaxSeq}, to be released only by a {@code CURSOR_ACK} at or past it.</li>
 *   <li>{@code maybeHeartbeat} fires only after {@code heartbeatMs} (250 ms) without traffic, and the bookmark round
 *       ({@code FanOutConnectionDriver.onIdleProgress}) starts only from that heartbeat. A write every 100 ms keeps
 *       the shard's drain from ever being idle, so the watch gets no {@code WATCH_PROGRESS}, holds no position past
 *       its start, and never acknowledges.</li>
 *   <li>After 256 such commits ({@code queueFrames}) the in-flight accounting is full and the core demotes with
 *       {@code QUEUE_OVERFLOW}, a distress demotion; the catch-up resends the watch its base. The third such
 *       demotion within the 60 s window (here every 25.6 s) quarantines the identity.</li>
 * </ul>
 *
 * <p><b>Consequence.</b> On a single-shard deployment (or a connection whose every shard drain is busy), any watch
 * whose prefix is quiet while the shard is written at about 9 writes a second or more is torn down {@code QUARANTINED}
 * within two minutes, and every watch of the edge identity is refused for the cooldown (60 s, an hour once
 * {@code UNHEALTHY}); at any rate above 4 writes a second its connection re-sends it a full base every 256 commits and
 * its cursor never advances (the W4-4 resync it exists to avoid). Pre-existing (round 8 kept the
 * heartbeat-triggered round), but round 8's V8-7 text in RFC 02 W5-7 now documents the trigger. Fix direction: start
 * a bookmark round on a cadence per watch, not on shard-drain idleness (a watch that got no event for
 * {@code heartbeatMs} is owed one whatever the shard is doing), and do not count a NOTIFY that went to no watch as
 * unacknowledged in-flight data (it carries nothing the client could acknowledge).
 */
class Verify9BusyShardBookmarkFindingTest {

    private static final long SWEEP_MS = 10;

    /** Ten writes a second to a key the watch does not match, for {@code seconds} of session time. */
    private static Verify9Conn run(int seconds) {
        Verify9Conn c = new Verify9Conn(1, 0L, FanOutConfig.defaults(), SlowConsumerPolicyConfig.defaults());
        c.create(1L, "/a/", false);
        for (long t = 0; t < seconds * 1_000L && c.teardowns.isEmpty(); t += SWEEP_MS) {
            if (t % 100 == 0) {
                c.commit(0, "/b/k");
            }
            c.sweep(SWEEP_MS);
        }
        return c;
    }

    @Test
    void anIdleWatchOnABusyShardIsSentABookmark() {
        Verify9Conn c = run(5);
        assertTrue(c.progressFor(1L) > 0, "W5-7: no WATCH_PROGRESS in 5 s (20 heartbeat intervals) for a watch that "
                + "got no event, because the shard it watches was written every 100 ms; its cursor stays at "
                + c.held.get(1L));
    }

    @Test
    void aNarrowWatchOnABusyShardIsNeverDemoted() {
        Verify9Conn c = run(60);
        assertEquals(0, c.demotionNotices(), "a client that read and acknowledged everything it was sent was demoted "
                + "(DEMOTED_TO_CATCHUP) for commits it was never sent; bases re-sent: " + c.basesFor(1L));
    }

    @Test
    void aNarrowWatchOnABusyShardIsNeverQuarantined() {
        Verify9Conn c = run(180);
        assertEquals(List.of(), c.teardowns, "the identity was quarantined after " + c.demotionNotices()
                + " demotions for ten writes a second to keys its only watch does not match");
        assertTrue(!c.teardowns.contains(ErrorCode.QUARANTINED));
    }

    /**
     * The bookmark cadence is per watch: a sibling's events keep the shard's drain busy (its heartbeat never fires),
     * yet the quiet watch is still bookmarked about every heartbeat interval, and its position follows the shard.
     */
    @Test
    void aQuietWatchIsBookmarkedWhileASiblingsEventsKeepTheShardBusy() {
        Verify9Conn c = new Verify9Conn(1, 0L, FanOutConfig.defaults(), SlowConsumerPolicyConfig.defaults());
        c.create(1L, "/a/", false);
        c.create(2L, "/b/", false);
        for (long t = 0; t < 5_000L; t += SWEEP_MS) {
            if (t % 100 == 0) {
                c.commit(0, "/b/k");
            }
            c.sweep(SWEEP_MS);
        }
        assertTrue(c.progressFor(1L) >= 15, "the quiet watch got " + c.progressFor(1L) + " bookmarks in 5 s while its "
                + "sibling's events kept the shard busy");
        assertTrue(c.held.get(1L).get(0) >= 45L, "the quiet watch's position did not follow the shard: "
                + c.held.get(1L));
    }

    /**
     * The cadence counts what the watch was told: a watch sent an event of its only shard every 100 ms already holds
     * its position there, so it is owed no bookmark (W5-7 bookmarks an otherwise-idle watch).
     */
    @Test
    void aWatchStreamingEventsIsNotAlsoBookmarked() {
        Verify9Conn c = new Verify9Conn(1, 0L, FanOutConfig.defaults(), SlowConsumerPolicyConfig.defaults());
        c.create(1L, "/a/", false);
        for (long t = 0; t < 5_000L; t += SWEEP_MS) {
            if (t % 100 == 0) {
                c.commit(0, "/a/k");
            }
            c.sweep(SWEEP_MS);
        }
        assertEquals(50L, c.held.get(1L).get(0), "precondition: the watch got every event");
        assertEquals(0L, c.progressFor(1L), "a watch told its position by an event every 100 ms was also bookmarked");
    }

    /**
     * Per shard too: a two-shard watch that streams events on shard 0 hears nothing of shard 1, whose commits it does
     * not match; it is bookmarked for shard 1 all the same, so its shard-1 position follows the drain.
     */
    @Test
    void aShardAWatchHearsNothingAboutIsBookmarkedWhileAnotherStreamsEvents() {
        Verify9Conn c = new Verify9Conn(2, 0L, FanOutConfig.defaults(), SlowConsumerPolicyConfig.defaults());
        c.create(1L, "/a/", false);
        for (long t = 0; t < 5_000L; t += SWEEP_MS) {
            if (t % 100 == 0) {
                c.commit(0, "/a/k"); // an event for the watch on shard 0 every 100 ms
                c.commit(1, "/b/k"); // nothing for it on shard 1
            }
            c.sweep(SWEEP_MS);
        }
        assertTrue(c.held.get(1L).getOrDefault(1, 0L) >= 45L, "shard 1's position did not follow its drain while "
                + "shard 0 streamed events: " + c.held.get(1L));
    }

    /**
     * A commit that matched no watch put nothing on the wire, so it is neither in flight nor ack lag: a watch sent
     * nothing but bookmarks is never demoted, whether or not its client acknowledges them.
     */
    @Test
    void aWatchSentNothingButBookmarksIsNeverDemotedWhateverItsClientAcknowledges() {
        Verify9Conn c = new Verify9Conn(1, 0L, FanOutConfig.defaults(), SlowConsumerPolicyConfig.defaults());
        c.acking = false;
        c.create(1L, "/a/", false);
        for (int i = 0; i < 6_000 && c.teardowns.isEmpty(); i++) {
            for (int k = 0; k < 5; k++) {
                c.commit(0, "/b/k"); // 500 writes a second the watch does not match
            }
            c.sweep(SWEEP_MS);
        }
        assertEquals(0, c.demotionNotices(), "commits that went to no watch were counted against a client that was "
                + "sent nothing but bookmarks");
        assertEquals(List.of(), c.teardowns);
    }

    /**
     * The property: a client that reads and acknowledges everything it is sent is never demoted or quarantined, at
     * write rates from one to five hundred a second, to keys one of its watches matches and to keys none does, on one
     * shard and on two.
     */
    @Test
    void aClientThatReadsAndAcknowledgesEverythingIsNeverDemoted() {
        int[] commitsPerSecond = {1, 10, 50, 100, 500};
        for (int shards = 1; shards <= 2; shards++) {
            for (int rate : commitsPerSecond) {
                Verify9Conn c = new Verify9Conn(shards, 0L, FanOutConfig.defaults(),
                        SlowConsumerPolicyConfig.defaults());
                c.ackDelaySweeps = 3;
                c.create(1L, "/a/", false);
                c.create(2L, "/c/", false);
                double owed = 0;
                for (int i = 0; i < 9_000 && c.teardowns.isEmpty(); i++) { // 90 s
                    owed += rate * SWEEP_MS / 1_000.0;
                    for (; owed >= 1; owed--) {
                        int g = i % shards;
                        c.commit(g, (i % 7 == 0 ? "/a/k" : "/b/k") + g);
                    }
                    c.sweep(SWEEP_MS);
                }
                String run = shards + " shard(s), " + rate + " writes a second: ";
                assertEquals(0, c.demotionNotices(), run + "demoted");
                assertEquals(List.of(), c.teardowns, run + "torn down");
                assertTrue(c.progressFor(2L) > 0, run + "the watch that matches nothing was never bookmarked");
            }
        }
    }
}
