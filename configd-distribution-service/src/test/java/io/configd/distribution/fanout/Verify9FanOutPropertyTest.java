package io.configd.distribution.fanout;

import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.ErrorCode;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 9: properties of the round-8 server fan-out fixes (V8-4, V8-5, V8-7, V8-8) that hold on
 * {@code 55416d2}, checked on the real {@link FanOutConnectionDriver} with a conforming client ({@link Verify9Conn}).
 * The first two are the controls of {@code Verify9BusyShardBookmarkFindingTest} and
 * {@code Verify9OwnerlessCutoverAckLagFindingTest}: the same harness, the one variable changed, and no demotion.
 */
class Verify9FanOutPropertyTest {

    /** Control of V9-1: the same rate, but to a key the watch matches, so the client acknowledges as it goes. */
    @Test
    void aWatchThatMatchesTheWritesIsNeverDemoted() {
        Verify9Conn c = new Verify9Conn(1, 0L, FanOutConfig.defaults(), SlowConsumerPolicyConfig.defaults());
        c.create(1L, "/a/", false);
        for (long t = 0; t < 180_000L; t += 10) {
            if (t % 100 == 0) {
                c.commit(0, "/a/k");
            }
            c.sweep(10);
        }
        assertEquals(0, c.demotionNotices());
        assertEquals(List.of(), c.teardowns);
        assertEquals(1_800L, c.held.get(1L).get(0), "the watch holds every commit");
    }

    /** W5-7 on a quiet shard: an idle watch is bookmarked every heartbeat interval or so. */
    @Test
    void anIdleWatchOnAQuietShardIsBookmarked() {
        Verify9Conn c = new Verify9Conn(1, 0L, FanOutConfig.defaults(), SlowConsumerPolicyConfig.defaults());
        c.create(1L, "/a/", false);
        c.commit(0, "/b/k");
        for (int i = 0; i < 300; i++) { // 3 s
            c.sweep(10);
        }
        assertTrue(c.progressFor(1L) >= 8, "bookmarks in 3 s: " + c.progressFor(1L));
        assertEquals(1L, c.held.get(1L).get(0), "the bookmark carries the shard past the non-matching commit");
    }

    /** Control of V9-2: the drain owner stays, so its own catch-up is served and V8-8's grace applies. */
    @Test
    void aServedCatchUpWithAClientRoundTripIsNotDemoted() {
        Verify9Conn c = new Verify9Conn(1, 9_000L, FanOutConfig.defaults(), SlowConsumerPolicyConfig.defaults());
        c.ackDelaySweeps = 20;
        c.create(1L, "", true);
        c.create(2L, "/a/", true);
        for (int i = 0; i < 3_000 && c.teardowns.isEmpty(); i++) {
            c.commit(0, "/a/k");
            c.sweep(10);
        }
        assertEquals(0, c.demotionNotices());
        assertEquals(List.of(), c.teardowns);
        assertEquals(1L, c.basesFor(2L));
    }

    /**
     * V8-8: a client slower than the catch-up deadline (it acknowledges 12 s after it holds a position) is sent the
     * catch-up once more and then converges; it is not demoted in a loop or quarantined. Ten writes a second keep
     * {@code rate x deadline} far under {@code ackLagDemoteSeqs}.
     */
    @Test
    void aClientSlowerThanTheCatchUpDeadlineCostsOneResendNotALoop() {
        Verify9Conn c = new Verify9Conn(1, 9_000L, FanOutConfig.defaults(), SlowConsumerPolicyConfig.defaults());
        c.ackDelaySweeps = 1_200;
        c.create(1L, "/a/", true);
        for (long t = 0; t < 120_000L && c.teardowns.isEmpty(); t += 10) {
            if (t % 100 == 0) {
                c.commit(0, "/a/k");
            }
            c.sweep(10);
        }
        assertEquals(List.of(), c.teardowns);
        assertEquals(1, c.demotionNotices(), "the catch-up is re-sent once at its deadline, then never again");
        assertEquals(2L, c.basesFor(1L));
    }

    /**
     * V8-8, a deadline that expires mid-transfer: a large catch-up (2,000 chunks) over a queue of 64 frames that the
     * client reads 16 frames a sweep takes far longer than the deadline to send. The deadline counts from the END, so
     * the transfer itself is never demoted, and a client that acknowledges the base when it lands is not demoted.
     */
    @Test
    void aCatchUpLongerThanItsDeadlineIsNotDemotedWhileItIsSent() {
        FanOutConfig cfg = new FanOutConfig(256, 80, 64, 262_144, 8_192L, 250L, 5L, 64,
                false, Set.of(), false, 1_000L);
        Verify9Conn c = new Verify9Conn(1, 9_000L, cfg, SlowConsumerPolicyConfig.defaults());
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 2_000; i++) {
            big.append("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef");
        }
        c.stores.put(0, new io.configd.store.ConfigSnapshot(c.stores.get(0).data().put("/a/big",
                new io.configd.store.VersionedValue(Verify9Conn.bytes(big.toString()), 9_000L, 0L)), 9_000L, 0L));
        c.queueFrames = 64;
        c.readPerSweep = 16;
        c.ackDelaySweeps = 5;
        c.create(1L, "/a/", true);
        for (int i = 0; i < 6_000 && c.teardowns.isEmpty(); i++) {
            c.sweep(10);
        }
        assertEquals(1L, c.basesFor(1L));
        assertEquals(0, c.demotionNotices());
        assertEquals(List.of(), c.teardowns);
    }

    /**
     * V8-7 fairness: 100 idle watches over 3 shards on a 64-frame queue that the client reads 8 frames a sweep. Every
     * live watch gets a bookmark in every window of 60 sweeps (bounded rotation, none starved), no bookmark of a watch
     * precedes its {@code WATCH_CREATED} or follows its {@code WATCH_CANCELED} (W5-5, W5-8), and a refused bookmark
     * never closes the connection. Watches are created and cancelled as the run goes.
     */
    @Test
    void everyIdleWatchIsBookmarkedInTurnUnderBackpressure() {
        for (long seed = 1; seed <= 8; seed++) {
            Random rnd = new Random(seed);
            Verify9Conn c = new Verify9Conn(3, 0L, FanOutConfig.defaults(), SlowConsumerPolicyConfig.defaults());
            c.queueFrames = 64;
            c.readPerSweep = 8;
            Set<Long> live = new HashSet<>();
            long nextId = 1;
            for (; nextId <= 100; nextId++) {
                c.create(nextId, "/w" + nextId + "/", false);
                live.add(nextId);
            }
            Map<Long, Long> lastBookmarkSweep = new HashMap<>();
            Map<Long, Long> liveSince = new HashMap<>();
            for (long id : live) {
                liveSince.put(id, 0L);
            }
            int readBefore = 0;
            for (int sweep = 1; sweep <= 2_000; sweep++) {
                if (rnd.nextInt(50) == 0) {
                    long id = nextId++;
                    c.create(id, "/w" + id + "/", false);
                    live.add(id);
                    liveSince.put(id, (long) sweep);
                }
                if (rnd.nextInt(50) == 0 && live.size() > 1) {
                    long victim = live.stream().skip(rnd.nextInt(live.size())).findFirst().orElseThrow();
                    c.cancel(victim);
                    live.remove(victim);
                }
                c.sweep(10);
                for (int i = readBefore; i < c.read.size(); i++) {
                    if (c.read.get(i) instanceof EdgeFrame.WatchProgress p) {
                        lastBookmarkSweep.put(p.watchId(), (long) sweep);
                    }
                }
                readBefore = c.read.size();
                if (sweep > 200) {
                    for (long id : live) {
                        long since = Math.max(lastBookmarkSweep.getOrDefault(id, 0L), liveSince.get(id));
                        assertTrue(sweep - since <= 60, "seed " + seed + ": watch " + id + " had no bookmark for "
                                + (sweep - since) + " sweeps");
                    }
                }
            }
            assertEquals(List.of(), c.teardowns, "seed " + seed);
            Set<Long> created = new HashSet<>();
            Set<Long> canceled = new HashSet<>();
            for (EdgeFrame f : c.read) {
                switch (f) {
                    case EdgeFrame.WatchCreated w -> created.add(w.watchId());
                    case EdgeFrame.WatchCanceled w -> canceled.add(w.watchId());
                    case EdgeFrame.WatchProgress p -> {
                        assertTrue(created.contains(p.watchId()), "seed " + seed + ": bookmark before CREATED");
                        assertTrue(!canceled.contains(p.watchId()), "seed " + seed + ": bookmark after CANCELED");
                    }
                    default -> {
                    }
                }
            }
        }
    }

    /**
     * V8-4, the GAP half: when every shard of a three-shard connection falls behind its ring in the same sweep (a
     * snapshot install moved each store past what the drain had read), that is one GAP demotion of the connection,
     * not three. Four such sweeps count four against {@code gapDemoteLimit} (10), so an honest client is not
     * quarantined; counted per shard they would be twelve.
     */
    @Test
    void shardsThatGapInTheSameSweepCountOnceTowardTheGapLimit() {
        Verify9Conn c = new Verify9Conn(3, 0L, FanOutConfig.defaults(), SlowConsumerPolicyConfig.defaults());
        c.create(1L, "", false);
        c.sweep(10);
        for (int round = 1; round <= 4; round++) {
            for (int g = 0; g < 3; g++) {
                io.configd.store.ConfigSnapshot s = c.stores.get(g);
                long v = s.version() + 5;
                c.stores.put(g, new io.configd.store.ConfigSnapshot(s.data().put("/k" + g,
                        new io.configd.store.VersionedValue(Verify9Conn.bytes("r" + round), v, 0L)), v, 0L));
                c.rings.get(g).startAfter(v); // an install: the store moved past the ring with no notification
            }
            for (int i = 0; i < 20; i++) {
                c.sweep(10);
            }
        }
        assertTrue(c.demotionNotices() >= 12, "precondition: every shard demoted each round (" + c.demotionNotices() + ")");
        assertEquals(List.of(), c.teardowns, "four sweeps in which all three shards fell behind were counted as "
                + "more than ten GAP demotions");
    }

    /**
     * V8-5: a catch-up that goes to no watch is not ack lag, past V8-8's deadline too. The drain owner (the whole
     * store, two shards) leaves before its catch-ups go out; the one other watch is a KEY on shard 0, so shard 1's
     * catch-up (at 20000) goes to no watch and no base is owed there. The client acknowledges only shard 0's positions
     * (9000; CURSOR_ACK is one scalar per connection). Counting the swallowed cutover as delivered would put shard 1
     * 11000 behind the acknowledgement, and once the catch-up's deadline (10 s) passed the core would demote, re-send
     * to no one, and repeat until the identity is quarantined. Round 8's own test ran for 1.2 s, inside the deadline,
     * so it no longer caught that once V8-8 landed.
     */
    @Test
    void aCatchUpSentToNoWatchIsNeverAckLagEvenPastItsDeadline() {
        Verify9Conn c = new Verify9Conn(2, 9_000L, FanOutConfig.defaults(), SlowConsumerPolicyConfig.defaults(),
                t -> t.targetKind() == EdgeFrame.WATCH_TARGET_KEY ? new int[]{0} : new int[]{0, 1});
        io.configd.store.ConfigSnapshot s1 = c.stores.get(1);
        c.stores.put(1, new io.configd.store.ConfigSnapshot(s1.data().put("/b/g1",
                new io.configd.store.VersionedValue(Verify9Conn.bytes("x"), 20_000L, 0L)), 20_000L, 0L));
        c.rings.get(1).startAfter(20_000L);
        c.create(1L, "", true);
        c.createKey(2L, "/a/g0");
        c.cancel(1L);
        for (int i = 0; i < 6_000 && c.teardowns.isEmpty(); i++) { // 60 s
            c.sweep(10);
        }
        assertTrue(c.progressFor(2L) > 0, "precondition: watch 2 is bookmarked, so the client acknowledges 9000");
        assertEquals(0, c.demotionNotices(), "a catch-up that went to no watch was demoted as ack lag");
        assertEquals(List.of(), c.teardowns);
    }

    /**
     * V8-4 does not let an abusive client evade the ladder: one that reads its data but never acknowledges, on a
     * three-shard connection written on every shard, is still quarantined (each congested moment counts once, and
     * there are as many as it takes).
     */
    @Test
    void aClientThatNeverAcknowledgesIsStillQuarantined() {
        Verify9Conn c = new Verify9Conn(3, 0L, FanOutConfig.defaults(), SlowConsumerPolicyConfig.defaults());
        c.acking = false;
        c.create(1L, "", false);
        for (int i = 0; i < 30_000 && c.teardowns.isEmpty(); i++) {
            for (int g = 0; g < 3; g++) {
                c.commit(g, "/k" + g);
            }
            c.sweep(10);
        }
        assertEquals(List.of(ErrorCode.QUARANTINED), c.teardowns.subList(0, Math.min(1, c.teardowns.size())));
    }
}
