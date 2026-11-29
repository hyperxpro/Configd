package io.configd.client.edge;

import io.configd.client.BadSubscribeException;
import io.configd.client.ChainVerificationException;
import io.configd.client.ConfigdClientConfig;
import io.configd.client.CursorStore;
import io.configd.client.EpochStore;
import io.configd.client.FileCursorStore;
import io.configd.client.FileEpochStore;
import io.configd.client.HostileServerLimits;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.InMemoryEpochStore;
import io.configd.client.RetryPolicy;
import io.configd.distribution.CommitNotification;
import io.configd.distribution.wire.ChainAttestation;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.EdgeSnapshotCodec;
import io.configd.distribution.wire.ErrorCode;
import io.configd.distribution.wire.WatchCursor;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigMutation;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.Signature;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The full_chain_verify driver contract (RFC 02 W8-4a / W8-4b) against a hostile edge that does not hold the
 * signing key. Every rejection is terminal ({@link ChainVerificationException}, no reconnect) with zero events
 * emitted from the offending delta or snapshot (the verified deltas before it in the same NOTIFY are emitted); every
 * redelivery is dropped without being verified.
 */
@Timeout(60)
class ClauseFullChainDriverTest {

    private static final String KEY = "/watched";

    // ---- W8-4a: hostile frames end the watch with zero events -------------------------------------------------

    @Test
    @Tag("clause:W8-4a")
    void anUnsignedWatchEventIsTerminal() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        Outcome o = run(key, inMemory(), (conn, wid) -> {
            created(key, conn, wid, 0);
            w(conn, new EdgeFrame.WatchEvent(wid, 0, 1, 100L,
                    List.of(EdgeFrame.WatchChange.put(KEY, "forged".getBytes(StandardCharsets.UTF_8)))));
        });
        o.assertTerminalWithNoEvents();
    }

    @Test
    @Tag("clause:W8-4a")
    void aLeaderSignedDeltaWithoutTheShardBindingIsTerminal() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        ConfigDelta leaderSigned = StreamFixtures.signedPut(key, 0, 1, 1, KEY, "v"); // genuinely signed, no gid
        Outcome o = run(key, inMemory(), (conn, wid) -> {
            created(key, conn, wid, 0);
            w(conn, StreamFixtures.notify(1, 100, leaderSigned));
        });
        o.assertTerminalWithNoEvents();
    }

    @Test
    @Tag("clause:W8-4a")
    void aDeltaForAnotherShardRelabelledViaTheHintFailsVerification() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        CommitNotification shard1 = StreamFixtures.shardPut(key, 1, 0, 1, 1, KEY, "from-shard-1");
        ConfigDelta d = shard1.delta();
        ConfigDelta relabelled = new ConfigDelta(d.fromVersion(), d.toVersion(), d.mutations(), d.signature(),
                d.epoch(), ChainAttestation.shardHintNonce(0));
        Outcome o = run(key, inMemory(), (conn, wid) -> {
            created(key, conn, wid, 0, 1);
            w(conn, StreamFixtures.notifyOf(new CommitNotification(1, shard1.commitTimestampMillis(), relabelled)));
        });
        o.assertTerminalWithNoEvents();
    }

    @Test
    @Tag("clause:W8-4a")
    void aDeltaForAShardTheWatchDoesNotCoverIsTerminal() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        Outcome o = run(key, inMemory(), (conn, wid) -> {
            created(key, conn, wid, 0);
            w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 7, 0, 1, 1, KEY, "v")));
        });
        o.assertTerminalWithNoEvents();
    }

    @Test
    @Tag("clause:W8-4a")
    void aDeltaSignedByAnotherKeyIsTerminal() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        KeyPair attacker = StreamFixtures.ed25519();
        Outcome o = run(key, inMemory(), (conn, wid) -> {
            created(key, conn, wid, 0);
            w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(attacker, 0, 0, 1, 1, KEY, "v")));
        });
        o.assertTerminalWithNoEvents();
    }

    @Test
    @Tag("clause:W8-4a")
    void aSkippedPositionIsTerminal() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        Outcome o = run(key, inMemory(), (conn, wid) -> {
            created(key, conn, wid, 0);
            w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 0, 1, 1, KEY, "one")));
            w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 2, 3, 3, KEY, "three"))); // skips 1->2
        });
        assertTrue(o.closedByClient);
        assertInstanceOf(ChainVerificationException.class, o.terminal);
        assertEquals(List.of("one"), o.values(), "only the linked delta was delivered");
    }

    @Test
    @Tag("clause:W8-4a")
    void anUnsignedSeqThatDisagreesWithTheSignedToVersionIsTerminal() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        CommitNotification genuine = StreamFixtures.shardPut(key, 0, 0, 1, 1, KEY, "v");
        Outcome o = run(key, inMemory(), (conn, wid) -> {
            created(key, conn, wid, 0);
            // seq is outside the signature: inflating it must not advance the cursor past toVersion
            w(conn, StreamFixtures.notifyOf(new CommitNotification(50, genuine.commitTimestampMillis(),
                    genuine.delta())));
        });
        o.assertTerminalWithNoEvents();
    }

    @Test
    @Tag("clause:W8-4a")
    void aRewrittenCommitTimestampFailsVerification() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        CommitNotification genuine = StreamFixtures.shardPut(key, 0, 0, 1, 1, KEY, "v");
        Outcome o = run(key, inMemory(), (conn, wid) -> {
            created(key, conn, wid, 0);
            w(conn, StreamFixtures.notifyOf(new CommitNotification(1, 999_999L, genuine.delta())));
        });
        o.assertTerminalWithNoEvents();
    }

    @Test
    @Tag("clause:W8-4a")
    void aNotifyBeforeWatchCreatedIsTerminal() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        Outcome o = run(key, inMemory(), (conn, wid) ->
                w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 0, 1, 1, KEY, "v"))));
        o.assertTerminalWithNoEvents();
    }

    @Test
    @Tag("clause:W8-4a")
    @Tag("clause:W8-4b")
    void anUnattestedSnapshotIsTerminalEvenWhenTheClientAskedForOne() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        Outcome o = run(key, inMemory(), withInitialSnapshot(), (conn, wid) -> {
            created(key, conn, wid, EdgeFrame.Mode.SNAPSHOT_FIRST, 0);
            for (EdgeFrame f : StreamFixtures.watchSnapshotFrames(wid, 0, 5, StreamFixtures.entries(KEY, "forged"),
                    64)) {
                w(conn, f);
            }
        });
        o.assertTerminalWithNoEvents();
    }

    // ---- W8-4a: what a genuine stream is allowed to do --------------------------------------------------------

    @Test
    @Tag("clause:W8-4a")
    @Tag("clause:W6-1")
    void aRedeliveryIsDroppedWithoutBeingVerified() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        CommitNotification d1 = StreamFixtures.shardPut(key, 0, 0, 1, 1, KEY, "one");
        CommitNotification d2 = StreamFixtures.shardPut(key, 0, 1, 2, 2, KEY, "two");
        CommitNotification d3 = StreamFixtures.shardPut(key, 0, 2, 3, 3, KEY, "three");
        ConfigDelta garbled = new ConfigDelta(1, 2, d2.delta().mutations(), new byte[64], 2,
                ChainAttestation.shardHintNonce(0));
        Outcome o = run(key, inMemory(), (conn, wid) -> {
            created(key, conn, wid, 0);
            w(conn, StreamFixtures.notifyOf(d1, d2));
            // An at-least-once redelivery of S=2 with a signature that would NOT verify: it must be dropped on
            // (gid, S) before any check, or a resume would fail closed on its own redelivery.
            w(conn, StreamFixtures.notifyOf(new CommitNotification(2, 100L, garbled), d1));
            w(conn, StreamFixtures.notifyOf(d3));
        }, "three");
        assertFalse(o.closedByClient, "a redelivery is not a verification failure");
        assertEquals(List.of("one", "two", "three"), o.values());
    }

    @Test
    @Tag("clause:W8-4a")
    void watchProgressNeverAdvancesTheCursor() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        Outcome o = run(key, inMemory(), (conn, wid) -> {
            created(key, conn, wid, 0);
            w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 0, 1, 1, KEY, "one")));
            // An unsigned bookmark far ahead: honouring it would make the next genuine delta look redelivered.
            w(conn, new EdgeFrame.WatchProgress(wid, WatchCursor.of(0, 50L), 1_000L));
            w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 1, 2, 2, KEY, "two")));
        }, "two");
        assertEquals(List.of("one", "two"), o.values());
        assertEquals(2L, o.cursorS(0), "the cursor is the signed toVersion, never the bookmark");
    }

    @Test
    @Tag("clause:W8-4a")
    void twoShardsAreVerifiedAndTaggedPerGidWithIndependentEpochs() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        Outcome o = run(key, inMemory(), (conn, wid) -> {
            created(key, conn, wid, 0, 1);
            w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 40, 41, 100, KEY, "s0")));
            // shard 1's counter is far behind shard 0's: a single client-wide high-water would reject this
            w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 1, 4, 5, 5, KEY, "s1")));
            w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 1, 5, 6, 6, KEY, "s1b")));
        }, "s1b");
        assertFalse(o.closedByClient);
        assertEquals(List.of("s0", "s1", "s1b"), o.values());
        assertEquals(List.of(0, 1, 1), o.events.stream().map(WatchEvent::gid).toList());
        assertEquals(41L, o.cursorS(0));
        assertEquals(6L, o.cursorS(1));
    }

    @Test
    @Tag("clause:W8-4a")
    @Tag("clause:W5-4a")
    void theClientAlwaysNegotiatesSignedBaseAndShardBound() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        Outcome o = run(key, inMemory(), (conn, wid) -> created(key, conn, wid, 0), null);
        assertTrue(o.create.fullChainVerify() && o.create.signedBase() && o.create.shardBound()
                && o.create.signedProgress(), "bit0 + bit3 + bit4 + bit5, always");
        assertFalse(o.create.withInitialSnapshot());
        Outcome again = run(key, inMemory(), (conn, wid) -> created(key, conn, wid, 0), null);
        assertTrue(o.create.watchId() != again.create.watchId() && o.create.watchId() != 1L,
                "the watch_id is a random client nonce (W8-4c), not a counter");
    }

    // ---- W8-4d: the signed coverage ---------------------------------------------------------------------------

    @Test
    @Tag("clause:W8-4d")
    void aWatchCreatedThatOmitsASignedShardIsTerminal() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        Outcome o = run(key, inMemory(), (conn, wid) -> {
            w(conn, new EdgeFrame.WatchCreated(wid, List.of(new EdgeFrame.ShardMode(1, 0, EdgeFrame.Mode.TAIL))));
            w(conn, FullChainServerFrames.coverage(key, wid, 0, 1));
            w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 1, 0, 1, 1, KEY, "v")));
        });
        o.assertTerminalWithNoEvents();
    }

    @Test
    @Tag("clause:W8-4d")
    @Tag("clause:W5-5")
    void dataBeforeTheCoverageStatementOrASecondWatchCreatedIsTerminal() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        run(key, inMemory(), (conn, wid) -> {
            w(conn, new EdgeFrame.WatchCreated(wid, List.of(new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL))));
            w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 0, 1, 1, KEY, "early")));
            w(conn, FullChainServerFrames.coverage(key, wid, 0));
        }).assertTerminalWithNoEvents();
        run(key, inMemory(), (conn, wid) -> {
            created(key, conn, wid, 0);
            w(conn, new EdgeFrame.WatchCreated(wid, List.of(new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL))));
            w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 0, 1, 1, KEY, "after")));
        }).assertTerminalWithNoEvents();
    }

    // ---- W5-10a: a base replaces the shard's state -----------------------------------------------------------

    @Test
    @Tag("clause:W5-10a")
    @Tag("clause:W8-4b")
    void aVerifiedBaseIsDeliveredAsAReplacementEvenWhenTheTargetHasNoKeyInIt() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        Outcome o = run(key, inMemory(), withInitialSnapshot(), (conn, wid) -> {
            created(key, conn, wid, EdgeFrame.Mode.SNAPSHOT_FIRST, 0);
            for (EdgeFrame f : StreamFixtures.attestedWatchSnapshotFrames(key, wid, 0, 5, 5,
                    StreamFixtures.entries("/other", "not-mine"), 16)) {
                w(conn, f);
            }
            w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 5, 6, 6, KEY, "tail")));
        }, "tail");
        assertEquals(2, o.events.size(), o.events.toString());
        assertTrue(o.events.get(0).isBase() && o.events.get(0).changes().isEmpty() && o.events.get(0).s() == 5L,
                "the base is delivered even though nothing of the target is in it");
        assertEquals(WatchEvent.Kind.CHANGES, o.events.get(1).kind());
    }

    // ---- W8-4b: the signed base ------------------------------------------------------------------------------

    @Test
    @Tag("clause:W8-4b")
    void anAttestedBaseIsVerifiedFilteredLocallyAndRaisesTheEpochFloor() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        Outcome o = run(key, inMemory(), withInitialSnapshot(), (conn, wid) -> {
            created(key, conn, wid, EdgeFrame.Mode.SNAPSHOT_FIRST, 0);
            for (EdgeFrame f : StreamFixtures.attestedWatchSnapshotFrames(key, wid, 0, 5, 5,
                    StreamFixtures.entries(KEY, "base", "/other", "not-mine"), 16)) {
                w(conn, f);
            }
            // epoch 5 is not above the attested floor: a genuine 5->6 always carries a larger epoch
            w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 5, 6, 6, KEY, "tail")));
        }, "tail");
        assertTrue(o.create.withInitialSnapshot() && o.create.signedBase());
        assertEquals(List.of("base", "tail"), o.values(), "the match-all base is filtered to the target locally");
        assertEquals(6L, o.cursorS(0));

        Outcome stale = run(key, inMemory(), withInitialSnapshot(), (conn, wid) -> {
            created(key, conn, wid, EdgeFrame.Mode.SNAPSHOT_FIRST, 0);
            for (EdgeFrame f : StreamFixtures.attestedWatchSnapshotFrames(key, wid, 0, 5, 5,
                    StreamFixtures.entries(KEY, "base"), 16)) {
                w(conn, f);
            }
            w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 5, 6, 5, KEY, "replayed-epoch")));
        });
        assertTrue(stale.closedByClient, "a delta at or below the attested signing epoch is a replay");
        assertEquals(List.of("base"), stale.values());
    }

    @Test
    @Tag("clause:W8-4b")
    void everyDefectiveAttestationIsTerminal() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        KeyPair attacker = StreamFixtures.ed25519();
        Map<String, String> entries = StreamFixtures.entries(KEY, "base");
        record Case(String name, KeyPair signer, int attGid, long attTopo, long attSeq) {
        }
        for (Case c : List.of(
                new Case("signed by another key", attacker, 0, 1, 5),
                new Case("attests another shard", key, 1, 1, 5),
                new Case("attests another topology epoch", key, 0, 2, 5),
                new Case("attests another seq", key, 0, 1, 6))) {
            byte[] body = attestedBody(c.signer, c.attGid, c.attTopo, c.attSeq, 5, entries);
            Outcome o = run(key, inMemory(), withInitialSnapshot(), (conn, wid) -> {
                created(key, conn, wid, EdgeFrame.Mode.SNAPSHOT_FIRST, 0, 1);
                for (EdgeFrame f : StreamFixtures.watchSnapshotFramesOf(wid, 0, 5, body, 32)) {
                    w(conn, f);
                }
            });
            assertTrue(o.closedByClient, c.name);
            assertInstanceOf(ChainVerificationException.class, o.terminal, c.name);
            assertEquals(0, o.events.size(), c.name);
        }

        byte[] genuine = attestedBody(key, 0, 1, 5, 5, entries);
        byte[] tampered = genuine.clone();
        tampered[28] ^= 1; // the first value byte ([8 seq][4 n][4 kLen]["/watched"][4 vLen][v..]): digest mismatch
        Outcome o = run(key, inMemory(), withInitialSnapshot(), (conn, wid) -> {
            created(key, conn, wid, EdgeFrame.Mode.SNAPSHOT_FIRST, 0);
            for (EdgeFrame f : StreamFixtures.watchSnapshotFramesOf(wid, 0, 5, tampered, 32)) {
                w(conn, f);
            }
        });
        o.assertTerminalWithNoEvents();
    }

    @Test
    @Tag("clause:W8-4a")
    void aDeltaCannotStandInForARequestedBaseButAnEmptyShardStartsAtZero() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        Outcome substituted = run(key, inMemory(), withInitialSnapshot(), (conn, wid) -> {
            created(key, conn, wid, 0); // TAIL, no base, then a mid-history delta
            w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 4, 5, 5, KEY, "mid-history")));
        });
        substituted.assertTerminalWithNoEvents();

        Outcome empty = run(key, inMemory(), withInitialSnapshot(), (conn, wid) -> {
            created(key, conn, wid, 0); // an empty shard is TAIL: its first genuine delta starts at version 0
            w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 0, 1, 1, KEY, "first")));
        }, "first");
        assertFalse(empty.closedByClient);
        assertEquals(List.of("first"), empty.values());
    }

    // ---- persistence order, per-watch high-water, client-side refusals ----------------------------------------

    @Test
    @Tag("clause:W8-4a")
    void theCursorIsPersistedBeforeTheEpochHighWater() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        List<String> order = new CopyOnWriteArrayList<>();
        InMemoryCursorStore cursors = new InMemoryCursorStore();
        InMemoryEpochStore epochs = new InMemoryEpochStore();
        CursorStore recordingCursors = new CursorStore() {
            @Override
            public void save(String k, WatchCursor c) {
                order.add("cursor:" + c.components().get(0).s());
                cursors.save(k, c);
            }

            @Override
            public Optional<WatchCursor> load(String k) {
                return cursors.load(k);
            }
        };
        EpochStore recordingEpochs = new EpochStore() {
            @Override
            public long load() {
                return epochs.load();
            }

            @Override
            public void save(long epoch) {
                save(0, epoch);
            }

            @Override
            public long load(int gid) {
                return epochs.load(gid);
            }

            @Override
            public void save(int gid, long epoch) {
                order.add("epoch:" + epoch);
                epochs.save(gid, epoch);
            }

            @Override
            public long load(String watchKey, int gid) {
                return epochs.load(watchKey, gid);
            }

            @Override
            public void save(String watchKey, int gid, long epoch) {
                order.add("watch-epoch:" + epoch);
                epochs.save(watchKey, gid, epoch);
            }
        };
        Stores stores = new Stores(recordingCursors, recordingEpochs, null);
        run(key, stores, WatchOptions.defaults().persistUnder("p"), false, (conn, wid) -> {
            created(key, conn, wid, 0);
            w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 0, 1, 1, KEY, "one")));
        }, "one");
        await("persisted", () -> order.size() >= 3);
        int cursorAt = order.indexOf("cursor:1");
        assertTrue(cursorAt >= 0, order.toString());
        assertTrue(cursorAt < order.indexOf("watch-epoch:1") && cursorAt < order.indexOf("epoch:1"),
                "cursor before epoch: " + order);
    }

    @Test
    @Tag("clause:W8-4a")
    void aLaggingWatchIsNotHeldToAnotherWatchsHighWaterAfterARestart(@TempDir Path dir) throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        // Planted durable state: another watch (or the subscribe plane) reached epoch 10 on shard 0, while this
        // watch had processed up to S=5 / epoch 5 when the process stopped.
        new FileEpochStore(dir).save(0, 10L);
        new FileEpochStore(dir).save("lagging", 0, 5L);
        new FileCursorStore(dir).save("lagging", WatchCursor.of(0, 5L));
        Stores stores = new Stores(new FileCursorStore(dir), new FileEpochStore(dir), dir);
        Outcome o = run(key, stores, WatchOptions.defaults().persistUnder("lagging"), false, (conn, wid) -> {
            created(key, conn, wid, 0);
            w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 5, 6, 6, KEY, "six")));
        }, "six");
        assertEquals(5L, o.create.cursor().components().get(0).s(), "resumed from its own cursor");
        assertFalse(o.closedByClient, "its genuine redelivery is not judged against another watch's epoch");
        assertEquals(List.of("six"), o.values());
        await("own high-water persisted", () -> new FileEpochStore(dir).load("lagging", 0) == 6L);
        assertEquals(10L, new FileEpochStore(dir).load(0), "the client-wide high-water never moves back");
    }

    @Test
    @Tag("clause:W8-4a")
    void aFromNowWatchCannotBeAnchoredOnADeltaBelowTheClientWideHighWater(@TempDir Path dir) throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        new FileEpochStore(dir).save(0, 10L);
        Stores stores = new Stores(new FileCursorStore(dir), new FileEpochStore(dir), dir);
        Outcome o = run(key, stores, WatchOptions.defaults(), false, (conn, wid) -> {
            created(key, conn, wid, 0);
            w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 3, 4, 4, KEY, "captured-old")));
        }, null);
        o.assertTerminalWithNoEvents();
    }

    @Test
    @Tag("clause:W8-4a")
    void aFullChainWatchRequiresAVerifierAndItsOwnConnection() throws Exception {
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(MockEdgeServer.Conn::parkUntilClosed);
             ConfigdEdgeClient trusting = ConfigdEdgeClient.open(ConfigdClientConfig.builder()
                     .endpoint("127.0.0.1", server.port()).allowPlaintext(true).trustUnverified()
                     .retryPolicy(fastRetry()).limits(longIdle()).build())) {
            assertThrows(IllegalStateException.class, () -> trusting.watch(fcv(), WatchOptions.defaults()));
        }
        KeyPair key = StreamFixtures.ed25519();
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(MockEdgeServer.Conn::parkUntilClosed);
             ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port(), key, inMemory()))) {
            Watch host = client.watch(WatchTarget.key(KEY), WatchOptions.defaults());
            assertThrows(IllegalStateException.class,
                    () -> client.watch(fcv(), WatchOptions.defaults().shareConnectionOf(host)));
            Watch fcvHost = client.watch(fcv(), WatchOptions.defaults());
            assertThrows(IllegalStateException.class,
                    () -> client.watch(WatchTarget.key(KEY), WatchOptions.defaults().shareConnectionOf(fcvHost)));
        }
    }

    @Test
    @Tag("clause:W8-4b")
    @Tag("clause:W5-4a")
    void aServerThatPredatesSignedBaseRejectsItAndTheWatchFailsLoudly() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        Outcome o = run(key, inMemory(), (conn, wid) -> {
            // what every pre-W8-4b server does with this WATCH_CREATE: its real validator, its shipped mask
            String reject = io.configd.distribution.fanout.PreW84bServer.reject(lastCreate);
            if (reject == null) {
                throw new AssertionError("an old server would have served this watch: " + lastCreate);
            }
            w(conn, new EdgeFrame.WatchCanceled(wid, ErrorCode.BAD_SUBSCRIBE, null, reject));
        });
        assertTrue((o.create.flags() & ~0x07) != 0, "the client did set a bit an old server does not know");
        assertInstanceOf(BadSubscribeException.class, o.terminal);
        assertEquals(0, o.events.size(), "never served without the protection it asked for");
        assertEquals(1, o.connections, "a BAD_SUBSCRIBE is not retried");
    }

    // ---------------------------------------------------------------------------------------------------

    /** The WATCH_CREATE the scripted edge just read (set before the script plays). */
    private static volatile EdgeFrame.WatchCreate lastCreate;

    @FunctionalInterface
    interface Script {
        void play(MockEdgeServer.Conn conn, long watchId) throws Exception;
    }

    private record Stores(CursorStore cursors, EpochStore epochs, Path dataDir) {
    }

    private static final class Outcome {
        EdgeFrame.WatchCreate create;
        List<WatchEvent> events;
        boolean closedByClient;
        Throwable terminal;
        WatchCursor cursor;
        int connections;

        void assertTerminalWithNoEvents() {
            assertTrue(closedByClient, "the client ends the connection");
            assertInstanceOf(ChainVerificationException.class, terminal);
            assertEquals(0, events.size(), "zero events from a hostile frame");
            assertEquals(1, connections, "a verification failure is terminal: no reconnect");
        }

        List<String> values() {
            return events.stream().flatMap(e -> e.changes().stream())
                    .map(c -> new String(c.value(), StandardCharsets.UTF_8)).toList();
        }

        long cursorS(int gid) {
            return cursor.components().stream().filter(c -> c.gid() == gid).mapToLong(WatchCursor.Component::s)
                    .findFirst().orElse(-1L);
        }
    }

    private static Stores inMemory() {
        return new Stores(new InMemoryCursorStore(), new InMemoryEpochStore(), null);
    }

    private static boolean withInitialSnapshot() {
        return true;
    }

    private static Outcome run(KeyPair key, Stores stores, Script script) throws Exception {
        return run(key, stores, WatchOptions.defaults(), false, script, null);
    }

    private static Outcome run(KeyPair key, Stores stores, Script script, String until) throws Exception {
        return run(key, stores, WatchOptions.defaults(), false, script, until);
    }

    private static Outcome run(KeyPair key, Stores stores, boolean initialSnapshot, Script script) throws Exception {
        return run(key, stores, WatchOptions.defaults(), initialSnapshot, script, null);
    }

    private static Outcome run(KeyPair key, Stores stores, boolean initialSnapshot, Script script, String until)
            throws Exception {
        return run(key, stores, WatchOptions.defaults(), initialSnapshot, script, until);
    }

    /**
     * Runs one full_chain_verify watch against a scripted hostile edge. Waits until a delivered value equals
     * {@code until}, or (when {@code until} is null) until the client ends the connection or 5 s pass.
     */
    private static Outcome run(KeyPair key, Stores stores, WatchOptions options, boolean initialSnapshot,
                               Script script, String until) throws Exception {
        CountDownLatch closed = new CountDownLatch(1);
        AtomicReference<EdgeFrame.WatchCreate> created = new AtomicReference<>();
        Outcome out = new Outcome();
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            EdgeFrame.WatchCreate create = (EdgeFrame.WatchCreate) conn.readFrame();
            created.set(create);
            lastCreate = create;
            script.play(conn, create.watchId());
            conn.parkUntilClosed();
            closed.countDown();
        }); ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port(), key, stores))) {
            WatchTarget target = initialSnapshot ? fcv().with(WatchTarget.Flag.WITH_INITIAL_SNAPSHOT) : fcv();
            Watch watch = client.watch(target, options);
            List<WatchEvent> got = collect(watch);
            long deadline = System.nanoTime() + Duration.ofSeconds(until == null ? 5 : 15).toNanos();
            while (System.nanoTime() < deadline && closed.getCount() > 0
                    && (until == null || got.stream().flatMap(e -> e.changes().stream())
                    .noneMatch(c -> new String(c.value(), StandardCharsets.UTF_8).equals(until)))) {
                Thread.sleep(5);
            }
            if (until != null && closed.getCount() > 0) {
                Thread.sleep(50); // let a late, wrongful terminal surface
            }
            if (closed.getCount() == 0) {
                try {
                    watch.terminalFuture().get(10, TimeUnit.SECONDS);
                } catch (ExecutionException e) {
                    out.terminal = e.getCause();
                }
            }
            out.create = created.get();
            out.events = List.copyOf(got);
            out.closedByClient = closed.getCount() == 0;
            out.cursor = watch.cursor();
            out.connections = server.connectionCount();
        }
        return out;
    }

    private static byte[] attestedBody(KeyPair signer, int attGid, long attTopo, long attSeq, long bodySeq,
                                       Map<String, String> entries) throws Exception {
        byte[] body = EdgeSnapshotCodec.serialize(StreamFixtures.snapshotOf(bodySeq, entries));
        byte[] payload = ChainAttestation.BaseAttestation.signingPayload(attGid, attTopo, attSeq, 0, 100L,
                ChainAttestation.sha256Prefix(body, body.length));
        Signature sig = Signature.getInstance("Ed25519");
        sig.initSign(signer.getPrivate());
        sig.update(payload);
        return EdgeSnapshotCodec.appendBaseAttestation(body,
                new ChainAttestation.BaseAttestation(attGid, attTopo, attSeq, 0, 100L, sig.sign()));
    }

    private static WatchTarget fcv() {
        return WatchTarget.key(KEY).with(WatchTarget.Flag.FULL_CHAIN_VERIFY);
    }

    private static void created(KeyPair key, MockEdgeServer.Conn conn, long wid, int... gids) throws Exception {
        created(key, conn, wid, EdgeFrame.Mode.TAIL, gids);
    }

    /** WATCH_CREATED for {@code gids}, then the coverage statement an honest server signs for them (W8-4d). */
    private static void created(KeyPair key, MockEdgeServer.Conn conn, long wid, EdgeFrame.Mode mode, int... gids)
            throws Exception {
        List<EdgeFrame.ShardMode> modes = new ArrayList<>();
        for (int g : gids) {
            modes.add(new EdgeFrame.ShardMode(g, 0, mode));
        }
        w(conn, new EdgeFrame.WatchCreated(wid, modes));
        w(conn, FullChainServerFrames.coverage(key, wid, gids));
    }

    private static void w(MockEdgeServer.Conn conn, EdgeFrame frame) throws IOException {
        conn.send(frame, EdgeFrameCodec.EDGE_WIRE_VERSION_V2);
    }

    private static List<WatchEvent> collect(Watch watch) {
        List<WatchEvent> got = new CopyOnWriteArrayList<>();
        watch.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                s.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(WatchEvent item) {
                got.add(item);
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onComplete() {
            }
        });
        return got;
    }

    private static ConfigdClientConfig config(int port, KeyPair key, Stores stores) {
        ConfigdClientConfig.Builder b = ConfigdClientConfig.builder().endpoint("127.0.0.1", port)
                .allowPlaintext(true).verifyWith(key.getPublic()).retryPolicy(fastRetry()).limits(longIdle())
                .cursorStore(stores.cursors()).epochStore(stores.epochs());
        return b.build();
    }

    private static RetryPolicy fastRetry() {
        return new RetryPolicy(Duration.ofMillis(5), Duration.ofMillis(50), 1);
    }

    private static HostileServerLimits longIdle() {
        HostileServerLimits d = HostileServerLimits.defaults();
        return new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks());
    }

    private static void await(String description, BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        fail("timed out awaiting: " + description);
    }
}
