package io.configd.client.edge;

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
import io.configd.store.ConfigDelta;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.Signature;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Red-team PoCs against full_chain_verify (RFC 02 W8-4a / W8-4b) from the position the mode claims to defend: a
 * relay / TLS-terminating intermediary WITHOUT the cluster key. Everything the relay sends is either unsigned
 * (WATCH_CREATED, WATCH_CANCELED, WATCH_PROGRESS) or a genuine statement it captured earlier - here produced
 * with the cluster key to stand in for "captured from an earlier connection of the relay's own".
 *
 * <p>The regression_ tests were EXPLOITs on aed32ba (the attack landed) and now assert the fix; held_ tests
 * assert a defence that held on the vulnerable build too.
 */
@Timeout(90)
class FullChainVerifyRelayPocTest {

    private static final String KEY = "/watched";

    // ======================================================================================================
    // FINDING 1 (fixed; an EXPLOIT on aed32ba): a captured old attested base bypassed the client-wide epoch floor
    // that rule 5 / rule 7 put on a fresh watch. The delta-anchoring arm (control) was rejected; the base arm was
    // accepted, and so was every captured delta after it, because a non-anchoring delta is held only to the
    // watch's OWN high-water. The base is now held to max(watch, client-wide) high-water (W8-4b).
    // ======================================================================================================

    @Test
    void regression_capturedOldBaseCannotStartAFreshWatchBelowTheClientWideFloor(@TempDir Path dir)
            throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        // The client has already seen shard 0 at signing epoch 10 (another watch / an earlier run).
        new FileEpochStore(dir).save(0, 10L);

        // Control arm: the floor DOES stop a captured old delta from anchoring a from-now watch.
        Outcome control = run(key, fileStores(dir), false, (conn, wid) -> {
            created(key, conn, wid, EdgeFrame.Mode.TAIL, 0);
            w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 3, 4, 4, KEY, "captured-old-delta")));
        }, null);
        assertTrue(control.closedByClient, "control: the floor rejects the anchoring delta");
        assertInstanceOf(ChainVerificationException.class, control.terminal);
        assertEquals(0, control.events.size());

        // Attack arm: the same captured history, but led by the captured attested base at seq 3 (unsolicited:
        // the client never asked for a snapshot). The base is genuine for (gid 0, seq 3), so it verifies.
        // Vulnerable build (aed32ba): all three values were delivered with no rejection.
        for (long attestedEpoch : new long[]{3L, 0L}) { // a genuine floor, and the "not retained" 0
            Outcome o = run(key, fileStores(dir), false, (conn, wid) -> {
                created(key, conn, wid, EdgeFrame.Mode.TAIL, 0);
                for (EdgeFrame f : StreamFixtures.attestedWatchSnapshotFrames(key, wid, 0, 3, attestedEpoch,
                        StreamFixtures.entries(KEY, "captured-old-base"), 64)) {
                    w(conn, f);
                }
                w(conn, StreamFixtures.notifyOf(
                        StreamFixtures.shardPut(key, 0, 3, 4, 4, KEY, "captured-old-delta-4"),
                        StreamFixtures.shardPut(key, 0, 4, 5, 5, KEY, "captured-old-delta-5")));
            }, null);
            assertEquals(List.of(), o.values(),
                    "signingEpoch " + attestedEpoch + ": no state below the client-wide floor 10 is delivered");
            assertEquals(10L, new FileEpochStore(dir).load(0), "the floor never moves back");
        }

        // Positive arm: a base at the floor (the shard's current state) still starts a fresh watch.
        Outcome current = run(key, fileStores(dir), false, (conn, wid) -> {
            created(key, conn, wid, EdgeFrame.Mode.TAIL, 0);
            for (EdgeFrame f : StreamFixtures.attestedWatchSnapshotFrames(key, wid, 0, 10, 10,
                    StreamFixtures.entries(KEY, "current-base"), 64)) {
                w(conn, f);
            }
            w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 10, 11, 11, KEY, "next")));
        }, "next");
        assertFalse(current.closedByClient);
        assertEquals(List.of("current-base", "next"), current.values());
    }

    // ======================================================================================================
    // FINDING 2 (fixed; an EXPLOIT on aed32ba): rollback of an established watch. The relay forges an unsigned
    // WATCH_CANCELED(GAP_UNRECOVERABLE); the driver re-bootstraps with cursor.clear() and from-now +
    // with_initial_snapshot; the relay then serves a captured OLDER attested base, which was applied because
    // "seq < cursor" compared against the cleared cursor (0) and no epoch floor was checked for a base. The
    // application saw v10 and then the older v3.
    // ======================================================================================================

    @Test
    void regression_forgedGapThenCapturedOldBaseCannotRollBackADeliveredValue() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        for (long staleEpoch : new long[]{3L, 0L}) {
            List<EdgeFrame.WatchCreate> creates = new CopyOnWriteArrayList<>();
            Outcome o = runMulti(key, inMemoryStores(), false, (conn, wid, index) -> {
                if (index == 1) {
                    created(key, conn, wid, EdgeFrame.Mode.TAIL, 0);
                    // a genuine, current chain: anchor at 9->10 (epoch 10)
                    w(conn, StreamFixtures.notifyOf(
                            StreamFixtures.shardPut(key, 0, 9, 10, 10, KEY, "v10-current")));
                    Thread.sleep(300);
                    // unsigned, forged by the relay
                    w(conn, new EdgeFrame.WatchCanceled(wid, ErrorCode.GAP_UNRECOVERABLE, null, "forged gap"));
                } else {
                    created(key, conn, wid, EdgeFrame.Mode.SNAPSHOT_FIRST, 0);
                    for (EdgeFrame f : StreamFixtures.attestedWatchSnapshotFrames(key, wid, 0, 3, staleEpoch,
                            StreamFixtures.entries(KEY, "v3-captured-old"), 64)) {
                        w(conn, f);
                    }
                }
            }, creates, null);
            assertTrue(creates.size() >= 2, "the forged gap forced a reconnect");
            assertTrue(creates.get(1).withInitialSnapshot(), "... and a from-scratch re-bootstrap");
            // Vulnerable build (aed32ba): [v10-current, v3-captured-old] and the cursor moved from 10 back to 3.
            assertEquals(List.of("v10-current"), o.values(), "epoch " + staleEpoch + ": no older value after v10");
            assertTrue(o.cursorS(0) != 3L, "the cursor never moves back to the stale base");
            for (EdgeFrame.WatchCreate c : creates.subList(1, creates.size())) {
                assertTrue(c.withInitialSnapshot(), "a refused base keeps re-bootstrapping, never resumes from it");
            }
        }

        // Positive arm: the genuine re-bootstrap (the current base, seq 10 / epoch 10) is still applied.
        Outcome healed = runMulti(key, inMemoryStores(), false, (conn, wid, index) -> {
            if (index == 1) {
                created(key, conn, wid, EdgeFrame.Mode.TAIL, 0);
                w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 9, 10, 10, KEY, "v10-current")));
                Thread.sleep(300);
                w(conn, new EdgeFrame.WatchCanceled(wid, ErrorCode.GAP_UNRECOVERABLE, null, "real gap"));
            } else {
                created(key, conn, wid, EdgeFrame.Mode.SNAPSHOT_FIRST, 0);
                for (EdgeFrame f : StreamFixtures.attestedWatchSnapshotFrames(key, wid, 0, 10, 10,
                        StreamFixtures.entries(KEY, "v10-base"), 64)) {
                    w(conn, f);
                }
                w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 10, 11, 11, KEY, "v11")));
            }
        }, new CopyOnWriteArrayList<>(), "v11");
        assertFalse(healed.closedByClient);
        assertEquals(List.of("v10-current", "v10-base", "v11"), healed.values());
    }

    /**
     * Attack on the fix: each watch has its own verifier, and the client-wide high-water was cached at first load.
     * Watch B, already running, would keep judging a re-bootstrap base against the floor it loaded, even after
     * watch A in the same process has raised and persisted it.
     */
    @Test
    void regression_aRunningWatchSeesTheClientWideFloorAnotherWatchRaised() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        InMemoryEpochStore shared = new InMemoryEpochStore();
        io.configd.client.edge.session.SignedChainVerifier a =
                io.configd.client.edge.session.SignedChainVerifier.verifying(key.getPublic(), shared);
        io.configd.client.edge.session.SignedChainVerifier b =
                io.configd.client.edge.session.SignedChainVerifier.verifying(key.getPublic(), shared);
        assertEquals(0L, b.baseFloor(0), "B loads the floor (and caches it)");
        a.advance(0, 10L);
        a.persistEpochs();
        assertEquals(10L, b.baseFloor(0), "B must not judge a base against the floor it cached earlier");
    }

    // ======================================================================================================
    // HELD probes
    // ======================================================================================================

    @Test
    void held_aRetryableRejectNeverMakesTheClientDropTheSignedSubModes() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        List<EdgeFrame.WatchCreate> creates = new CopyOnWriteArrayList<>();
        runMulti(key, inMemoryStores(), false, (conn, wid, index) -> {
            if (index == 1) {
                // An "old server" reply the client treats as retryable rather than BAD_SUBSCRIBE.
                w(conn, new EdgeFrame.WatchCanceled(wid, ErrorCode.GAP_UNRECOVERABLE, null, "old server?"));
            } else {
                created(key, conn, wid, EdgeFrame.Mode.TAIL, 0);
            }
        }, creates, null);
        assertTrue(creates.size() >= 2);
        for (EdgeFrame.WatchCreate c : creates) {
            assertTrue(c.fullChainVerify() && c.signedBase() && c.shardBound(), "bits on every attempt: " + c);
        }
    }

    @Test
    void held_trailerManipulations() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        Map<String, String> entries = StreamFixtures.entries(KEY, "base");
        byte[] plain = EdgeSnapshotCodec.serialize(StreamFixtures.snapshotOf(5, entries));
        byte[] genuine = attested(key, 0, 5, 5, plain);
        int trailerStart = plain.length;

        // (a) extra unknown TLV appended inside the trailer (payloadLen fixed up): skipped, base still applied.
        byte[] extra = withExtraTlv(genuine, trailerStart, 0x7777, "junk".getBytes(StandardCharsets.UTF_8));
        Outcome a = run(key, inMemoryStores(), true, base(key, 0, 5, extra), "base");
        assertFalse(a.closedByClient, "an unknown TLV is skipped");
        assertEquals(List.of("base"), a.values());

        // (b) stripped trailer, (c) legacy 8-byte raw-epoch trailer, (d) payloadLen off by one,
        // (e) a duplicate 0x0002, (f) a second entry spliced into the body before the trailer, (g) TLV length
        // overrun, (h) the trailer truncated by one byte.
        byte[] dup = withExtraTlv(genuine, trailerStart, ChainAttestation.BASE_ATTEST_TLV_TAG,
                java.util.Arrays.copyOfRange(genuine, trailerStart + 14, genuine.length));
        byte[] payloadOff = genuine.clone();
        ByteBuffer.wrap(payloadOff).putInt(trailerStart + 4, ByteBuffer.wrap(genuine).getInt(trailerStart + 4) + 1);
        byte[] overrun = genuine.clone();
        ByteBuffer.wrap(overrun).putInt(trailerStart + 10, 1000);
        byte[] legacy8 = ByteBuffer.allocate(plain.length + 8).put(plain).putLong(5).array();
        byte[] spliced = splicedBody(key, entries);
        Map<String, byte[]> cases = new java.util.LinkedHashMap<>();
        cases.put("stripped", plain);
        cases.put("legacy 8-byte", legacy8);
        cases.put("payloadLen+1", payloadOff);
        cases.put("duplicate 0x0002", dup);
        cases.put("spliced entry", spliced);
        cases.put("TLV length overrun", overrun);
        cases.put("truncated", java.util.Arrays.copyOf(genuine, genuine.length - 1));
        for (Map.Entry<String, byte[]> c : cases.entrySet()) {
            Outcome o = run(key, inMemoryStores(), true, base(key, 0, 5, c.getValue()), null);
            assertTrue(o.closedByClient, c.getKey());
            assertInstanceOf(ChainVerificationException.class, o.terminal, c.getKey());
            assertEquals(0, o.events.size(), c.getKey());
        }
    }

    @Test
    void held_attestationSplicedOntoAnotherGidsBody() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        byte[] plain = EdgeSnapshotCodec.serialize(StreamFixtures.snapshotOf(5, StreamFixtures.entries(KEY, "g1")));
        byte[] forG1 = attested(key, 1, 5, 5, plain);
        // shard 1's genuine attested body presented as shard 0's substream
        Outcome o = run(key, inMemoryStores(), true, (conn, wid) -> {
            created(key, conn, wid, EdgeFrame.Mode.SNAPSHOT_FIRST, 0, 1);
            for (EdgeFrame f : StreamFixtures.watchSnapshotFramesOf(wid, 0, 5, forG1, 64)) {
                w(conn, f);
            }
        }, null);
        assertTrue(o.closedByClient);
        assertInstanceOf(ChainVerificationException.class, o.terminal);
        assertEquals(0, o.events.size());
    }

    @Test
    void held_epochZeroLegacyAndMixedDeltas() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        // epoch 0, but genuinely shard-bound-signed
        Outcome zero = run(key, inMemoryStores(), false, (conn, wid) -> {
            created(key, conn, wid, EdgeFrame.Mode.TAIL, 0);
            w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 0, 1, 0, KEY, "epoch0")));
        }, null);
        assertTrue(zero.closedByClient);
        assertEquals(0, zero.events.size());

        // a valid shard-bound delta, then a leader-signed one in the same NOTIFY: the first is delivered, the
        // second ends the watch
        Outcome mixed = run(key, inMemoryStores(), false, (conn, wid) -> {
            created(key, conn, wid, EdgeFrame.Mode.TAIL, 0);
            CommitNotification bound = StreamFixtures.shardPut(key, 0, 0, 1, 1, KEY, "bound");
            ConfigDelta leader = StreamFixtures.signedPut(key, 1, 2, 2, KEY, "leader");
            w(conn, StreamFixtures.notifyOf(bound, new CommitNotification(2, 100L, leader)));
        }, null);
        assertTrue(mixed.closedByClient);
        assertEquals(List.of("bound"), mixed.values());

        // a leader-signed delta whose nonce the relay overwrote with a shard hint: no shard-bound signature
        Outcome hinted = run(key, inMemoryStores(), false, (conn, wid) -> {
            created(key, conn, wid, EdgeFrame.Mode.TAIL, 0);
            ConfigDelta leader = StreamFixtures.signedPut(key, 0, 1, 1, KEY, "leader");
            ConfigDelta rehinted = new ConfigDelta(leader.fromVersion(), leader.toVersion(), leader.mutations(),
                    leader.signature(), leader.epoch(), ChainAttestation.shardHintNonce(0));
            w(conn, StreamFixtures.notifyOf(new CommitNotification(1, 100L, rehinted)));
        }, null);
        assertTrue(hinted.closedByClient);
        assertEquals(0, hinted.events.size());
    }

    @Test
    void held_splitBatchesAndCrossGidReorderStayPerShardOrdered() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        Outcome o = run(key, inMemoryStores(), false, (conn, wid) -> {
            created(key, conn, wid, EdgeFrame.Mode.TAIL, 0, 1);
            CommitNotification a1 = StreamFixtures.shardPut(key, 0, 0, 1, 1, KEY, "a1");
            CommitNotification a2 = StreamFixtures.shardPut(key, 0, 1, 2, 2, KEY, "a2");
            CommitNotification b1 = StreamFixtures.shardPut(key, 1, 0, 1, 1, KEY, "b1");
            CommitNotification b2 = StreamFixtures.shardPut(key, 1, 1, 2, 2, KEY, "b2");
            // interleave across gids, split a batch, and re-merge
            w(conn, StreamFixtures.notifyOf(b1));
            w(conn, StreamFixtures.notifyOf(a1, b2));
            w(conn, StreamFixtures.notifyOf(a2));
        }, "a2");
        assertFalse(o.closedByClient);
        assertEquals(List.of("b1", "a1", "b2", "a2"), o.values());

        // within one gid, an out-of-order delta is terminal, never silently applied
        Outcome swapped = run(key, inMemoryStores(), false, (conn, wid) -> {
            created(key, conn, wid, EdgeFrame.Mode.TAIL, 0);
            w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 0, 1, 1, KEY, "a1")));
            w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 2, 3, 3, KEY, "a3"),
                    StreamFixtures.shardPut(key, 0, 1, 2, 2, KEY, "a2")));
        }, null);
        assertTrue(swapped.closedByClient);
        assertEquals(List.of("a1"), swapped.values());
    }

    @Test
    void held_watchCreatedThatOmitsAShardCannotHideIt() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        // the relay's WATCH_CREATED drops shard 1; shard 1's genuine delta is then refused, not misattributed
        Outcome o = run(key, inMemoryStores(), false, (conn, wid) -> {
            created(key, conn, wid, EdgeFrame.Mode.TAIL, 0);
            w(conn, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 1, 0, 1, 1, KEY, "s1")));
        }, null);
        assertTrue(o.closedByClient);
        assertEquals(0, o.events.size());
    }

    @Test
    void held_watchKeyCannotEscapeOrCollideInTheEpochDirectory(@TempDir Path dir) throws Exception {
        FileEpochStore store = new FileEpochStore(dir);
        List<String> keys = List.of("../../escape", "/abs/path", "a/b", "a\\b", "a-1", "a", "a-1-2", "\u0000nul",
                ".", "..", "x".repeat(120));
        long v = 1;
        for (String k : keys) {
            for (int gid : new int[]{0, 1, 2, -1}) {
                store.save(k, gid, v++);
            }
        }
        v = 1;
        for (String k : keys) {
            for (int gid : new int[]{0, 1, 2, -1}) {
                assertEquals(v++, store.load(k, gid), "no collision for " + k + "/" + gid);
            }
        }
        try (var s = Files.list(dir)) {
            List<Path> files = s.toList();
            for (Path p : files) {
                assertEquals(dir, p.getParent(), "stays in the data dir: " + p);
            }
        }
        try (var s = Files.walk(dir.getParent(), 1)) {
            assertTrue(s.noneMatch(p -> p.getFileName().toString().contains("escape")), "nothing outside dir");
        }
    }

    @Test
    void held_unreadableCursorReBootstrapsOnceAndDoesNotLoop(@TempDir Path dir) throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        new FileCursorStore(dir).save("p", io.configd.distribution.wire.WatchCursor.of(0, 7L));
        Path cursorFile;
        try (var s = Files.list(dir)) {
            cursorFile = s.filter(p -> p.getFileName().toString().startsWith("cursor-")).findFirst().orElseThrow();
        }
        byte[] bytes = Files.readAllBytes(cursorFile);
        bytes[bytes.length - 1] ^= 1; // CRC-invalid
        Files.write(cursorFile, bytes);
        List<EdgeFrame.WatchCreate> creates = new CopyOnWriteArrayList<>();
        Outcome o = runMulti(key, fileStores(dir), WatchOptions.defaults().persistUnder("p"), false,
                (conn, wid, index) -> {
                    created(key, conn, wid, EdgeFrame.Mode.SNAPSHOT_FIRST, 0);
                    for (EdgeFrame f : StreamFixtures.attestedWatchSnapshotFrames(key, wid, 0, 7, 7,
                            StreamFixtures.entries(KEY, "base"), 64)) {
                        w(conn, f);
                    }
                }, creates, "base");
        assertEquals(1, creates.size(), "one connection, no loop");
        assertTrue(creates.get(0).withInitialSnapshot(), "re-bootstrap with a signed base, not silent from-now");
        assertTrue(creates.get(0).cursor().components().isEmpty());
        assertEquals(List.of("base"), o.values());
        assertEquals(CursorStore.Status.PRESENT, new FileCursorStore(dir).loadChecked("p").status(),
                "the torn cursor was replaced by a readable one");
    }

    // ---------------------------------------------------------------------------------------------------

    @FunctionalInterface
    interface Script {
        void play(MockEdgeServer.Conn conn, long watchId) throws Exception;
    }

    @FunctionalInterface
    interface MultiScript {
        void play(MockEdgeServer.Conn conn, long watchId, int connectionIndex) throws Exception;
    }

    private record Stores(CursorStore cursors, EpochStore epochs) {
    }

    private static Stores inMemoryStores() {
        return new Stores(new InMemoryCursorStore(), new InMemoryEpochStore());
    }

    private static Stores fileStores(Path dir) {
        return new Stores(new FileCursorStore(dir), new FileEpochStore(dir));
    }

    static final class Outcome {
        List<WatchEvent> events;
        boolean closedByClient;
        Throwable terminal;
        io.configd.distribution.wire.WatchCursor cursor;

        List<String> values() {
            return events.stream().flatMap(e -> e.changes().stream())
                    .map(c -> new String(c.value(), StandardCharsets.UTF_8)).toList();
        }

        long cursorS(int gid) {
            return cursor.components().stream().filter(c -> c.gid() == gid)
                    .mapToLong(io.configd.distribution.wire.WatchCursor.Component::s).findFirst().orElse(-1L);
        }
    }

    private static Script base(KeyPair key, int gid, long seq, byte[] body) {
        return (conn, wid) -> {
            created(key, conn, wid, EdgeFrame.Mode.SNAPSHOT_FIRST, gid);
            for (EdgeFrame f : StreamFixtures.watchSnapshotFramesOf(wid, gid, seq, body, 64)) {
                w(conn, f);
            }
        };
    }

    private static Outcome run(KeyPair key, Stores stores, boolean initialSnapshot, Script script, String until)
            throws Exception {
        return runMulti(key, stores, WatchOptions.defaults(), initialSnapshot,
                (conn, wid, index) -> script.play(conn, wid), new CopyOnWriteArrayList<>(), until);
    }

    private static Outcome runMulti(KeyPair key, Stores stores, boolean initialSnapshot, MultiScript script,
                                    List<EdgeFrame.WatchCreate> creates, String until) throws Exception {
        return runMulti(key, stores, WatchOptions.defaults(), initialSnapshot, script, creates, until);
    }

    /**
     * Runs one full_chain_verify watch against a scripted relay; each connection gets its index. Waits until a
     * delivered value equals {@code until}, or (null) until the watch ends or 5 s pass.
     */
    private static Outcome runMulti(KeyPair key, Stores stores, WatchOptions options, boolean initialSnapshot,
                                    MultiScript script, List<EdgeFrame.WatchCreate> creates, String until)
            throws Exception {
        Outcome out = new Outcome();
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            EdgeFrame f;
            while ((f = conn.readFrame()) != null && !(f instanceof EdgeFrame.WatchCreate)) {
                // skip anything before the WATCH_CREATE
            }
            if (f == null) {
                return;
            }
            EdgeFrame.WatchCreate create = (EdgeFrame.WatchCreate) f;
            creates.add(create);
            script.play(conn, create.watchId(), conn.index);
            conn.parkUntilClosed();
        }); ConfigdEdgeClient client = ConfigdEdgeClient.open(ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", server.port()).allowPlaintext(true).verifyWith(key.getPublic())
                .retryPolicy(new RetryPolicy(Duration.ofMillis(5), Duration.ofMillis(50), 3)).limits(longIdle())
                .cursorStore(stores.cursors()).epochStore(stores.epochs()).build())) {
            WatchTarget target = WatchTarget.key(KEY).with(WatchTarget.Flag.FULL_CHAIN_VERIFY);
            if (initialSnapshot) {
                target = target.with(WatchTarget.Flag.WITH_INITIAL_SNAPSHOT);
            }
            Watch watch = client.watch(target, options);
            List<WatchEvent> got = collect(watch);
            long deadline = System.nanoTime() + Duration.ofSeconds(until == null ? 5 : 20).toNanos();
            while (System.nanoTime() < deadline && !watch.terminalFuture().isDone()
                    && (until == null || got.stream().flatMap(e -> e.changes().stream())
                    .noneMatch(c -> new String(c.value(), StandardCharsets.UTF_8).equals(until)))) {
                Thread.sleep(5);
            }
            Thread.sleep(100); // let a late, wrongful terminal surface
            if (watch.terminalFuture().isDone()) {
                out.closedByClient = true;
                try {
                    watch.terminalFuture().get(1, TimeUnit.SECONDS);
                } catch (ExecutionException e) {
                    out.terminal = e.getCause();
                } catch (TimeoutException ignored) {
                    // not reached: isDone()
                }
            }
            out.events = List.copyOf(got);
            out.cursor = watch.cursor();
        }
        return out;
    }

    private static byte[] attested(KeyPair signer, int gid, long seq, long signingEpoch, byte[] body)
            throws Exception {
        byte[] payload = ChainAttestation.BaseAttestation.signingPayload(gid, 1L, seq, signingEpoch, 100L,
                ChainAttestation.sha256Prefix(body, body.length));
        Signature sig = Signature.getInstance("Ed25519");
        sig.initSign(signer.getPrivate());
        sig.update(payload);
        return EdgeSnapshotCodec.appendBaseAttestation(body,
                new ChainAttestation.BaseAttestation(gid, 1L, seq, signingEpoch, 100L, sig.sign()));
    }

    /** Adds one TLV at the end of the trailer of {@code attestedBody} and fixes up payloadLen. */
    private static byte[] withExtraTlv(byte[] attestedBody, int trailerStart, int tag, byte[] value) {
        ByteBuffer out = ByteBuffer.allocate(attestedBody.length + 6 + value.length);
        out.put(attestedBody);
        out.putShort((short) tag).putInt(value.length).put(value);
        byte[] b = out.array();
        int payloadLen = ByteBuffer.wrap(attestedBody).getInt(trailerStart + 4);
        ByteBuffer.wrap(b).putInt(trailerStart + 4, payloadLen + 6 + value.length);
        return b;
    }

    /** A genuine attestation over {KEY=base}, re-framed so the body carries an extra entry ahead of the trailer. */
    private static byte[] splicedBody(KeyPair key, Map<String, String> entries) throws Exception {
        byte[] plain = EdgeSnapshotCodec.serialize(StreamFixtures.snapshotOf(5, entries));
        byte[] genuine = attested(key, 0, 5, 5, plain);
        Map<String, String> more = new java.util.LinkedHashMap<>(entries);
        more.put("/injected", "evil");
        byte[] bigger = EdgeSnapshotCodec.serialize(StreamFixtures.snapshotOf(5, more));
        byte[] trailer = java.util.Arrays.copyOfRange(genuine, plain.length, genuine.length);
        return ByteBuffer.allocate(bigger.length + trailer.length).put(bigger).put(trailer).array();
    }

    /** WATCH_CREATED for {@code gids}, then the coverage statement an honest server signs for them (W8-4d). */
    private static void created(KeyPair key, MockEdgeServer.Conn conn, long wid, EdgeFrame.Mode mode, int... gids)
            throws Exception {
        List<EdgeFrame.ShardMode> modes = new ArrayList<>();
        for (int g : gids) {
            modes.add(new EdgeFrame.ShardMode(g, 0, mode));
        }
        w(conn, new EdgeFrame.WatchCreated(wid, modes));
        w(conn, StreamFixtures.coverage(key, wid, gids));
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

    private static HostileServerLimits longIdle() {
        HostileServerLimits d = HostileServerLimits.defaults();
        return new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks());
    }
}
