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
import io.configd.client.StaleStreamException;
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
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.Signature;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Driver conformance for the second round of full_chain_verify obligations (RFC 02 W8-4a rules 5-10, W8-4b base
 * floors and trailer rules, W8-4c signed progress) against a scripted untrusted edge without the cluster key.
 */
@Timeout(120)
class ClauseFullChainFreshnessTest {

    private static final String KEY = "/watched";
    /**
     * A base refused below a floor is retried and never counts toward giving up (W3-4a, W8-4b), so a relay that keeps
     * offering one is ended by the staleness bound: short here, so the run sees it.
     */
    private static final Duration REFUSAL_STALENESS = Duration.ofSeconds(5);

    @FunctionalInterface
    interface Script {
        /** {@code index} is the connection number (0 = first); a script may serve reconnects differently. */
        void play(MockEdgeServer.Conn conn, EdgeFrame.WatchCreate create, int index) throws Exception;
    }

    // ---- W8-4c: signed progress is the only freshness ---------------------------------------------------------

    @Test
    @Tag("clause:W8-4c")
    void verifiedProgressKeepsAnIdleWatchFreshAndItsAbsenceEndsTheWatchStale() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        AtomicReference<Long> stopAt = new AtomicReference<>(System.currentTimeMillis() + 1_500);
        Outcome o = run(key, Duration.ofMillis(400), false, (c, create, i) -> {
            tail(key, c, create.watchId());
            long seqNow = System.currentTimeMillis();
            while (System.currentTimeMillis() < stopAt.get()) {
                w(c, progress(key, create.watchId(), 0, 0, 0, seqNow = Math.max(seqNow + 1,
                        System.currentTimeMillis())));
                Thread.sleep(100);
            }
            // then silence: no frame at all, the timer must still catch it
        }, 6_000);
        assertInstanceOf(StaleStreamException.class, o.terminal, "silence past the bound ends the watch");
        assertTrue(o.endedAtMillis >= stopAt.get(), "but not while verified progress kept arriving");
        assertEquals(1, o.connections, "a stale stream is terminal, not retried");
    }

    @Test
    @Tag("clause:W8-4c")
    void aWatchThatNeverReceivesProgressFailsClosedWithZeroEvents() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        Outcome o = run(key, Duration.ofMillis(300), false, (c, create, i) -> {
            tail(key, c, create.watchId());
            w(c, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 0, 1, 1, KEY, "v1")));
        }, 5_000);
        assertInstanceOf(StaleStreamException.class, o.terminal);
        assertEquals(List.of("v1"), o.values(), "a verified delta is delivered, but freshness is never assumed");
    }

    @Test
    @Tag("clause:W8-4c")
    void withheldDeltasBehindProgressNeverCountAsFresh() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        Outcome o = run(key, Duration.ofMillis(400), false, (c, create, i) -> {
            tail(key, c, create.watchId());
            w(c, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 0, 1, 1, KEY, "v1")));
            long t = System.currentTimeMillis();
            for (int n = 0; n < 30; n++) {
                // the node signs that it sent up to 3, but the relay withholds 2 and 3
                w(c, progress(key, create.watchId(), 0, 3, 3, t + n));
                Thread.sleep(50);
            }
        }, 6_000);
        assertInstanceOf(StaleStreamException.class, o.terminal, "behind a signed latestSeq is never fresh");
    }

    @Test
    @Tag("clause:W8-4c")
    void progressRecordedForAnotherWatchRegressedOrReplayedIsTerminal() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        Outcome foreign = run(key, null, false, (c, create, i) -> {
            tail(key, c, create.watchId());
            w(c, progress(key, create.watchId() + 1, 0, 0, 0, System.currentTimeMillis())); // another nonce
        }, 5_000);
        assertInstanceOf(ChainVerificationException.class, foreign.terminal, "recorded for another watch");

        Outcome regressed = run(key, null, false, (c, create, i) -> {
            tail(key, c, create.watchId());
            long t = System.currentTimeMillis();
            w(c, progress(key, create.watchId(), 0, 5, 5, t));
            w(c, progress(key, create.watchId(), 0, 4, 4, t + 1));
        }, 5_000);
        assertInstanceOf(ChainVerificationException.class, regressed.terminal, "latestSeq went backwards");

        Outcome replayed = run(key, null, false, (c, create, i) -> {
            tail(key, c, create.watchId());
            long t = System.currentTimeMillis();
            EdgeFrame.WatchSnapshotChunk same = progress(key, create.watchId(), 0, 2, 2, t);
            w(c, same);
            w(c, same);
        }, 5_000);
        assertInstanceOf(ChainVerificationException.class, replayed.terminal, "serverNowMillis did not advance");
    }

    @Test
    @Tag("clause:W8-4c")
    @Tag("clause:W8-4a")
    void signedProgressAnchorsAFromNowShardAndWatchCreatedLatestSeqNeverMovesTheCursor() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        Outcome o = run(key, null, false, (c, create, i) -> {
            // an unsigned latest_seq of 50: honouring it would make every delta below 50 look redelivered
            w(c, new EdgeFrame.WatchCreated(create.watchId(),
                    List.of(new EdgeFrame.ShardMode(0, 50, EdgeFrame.Mode.TAIL))));
            w(c, FullChainServerFrames.coverage(key, create.watchId(), 0));
            w(c, progress(key, create.watchId(), 0, 7, 7, System.currentTimeMillis()));
            w(c, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 7, 8, 8, KEY, "eight")));
        }, "eight");
        assertEquals(List.of("eight"), o.values());
        assertEquals(8L, o.cursorS, "anchored at the signed latestSeq 7, advanced by the signed toVersion");

        Outcome before = run(key, null, false, (c, create, i) -> {
            tail(key, c, create.watchId());
            w(c, progress(key, create.watchId(), 0, 7, 7, System.currentTimeMillis()));
            w(c, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 3, 4, 4, KEY, "older")));
        }, 5_000);
        assertEquals(0, before.events.size(), "a delta below the signed now is a redelivery, dropped");
        assertFalse(before.closedByClient);
    }

    // ---- W8-4a rule 10 + W8-4b floors: a forced re-bootstrap never rolls the watch back -----------------------

    @Test
    @Tag("clause:W8-4a")
    @Tag("clause:W8-4b")
    void aForgedGapFollowedByAnOlderGenuineBaseIsNeverApplied() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        Outcome o = run(key, REFUSAL_STALENESS, false, (c, create, i) -> {
            if (i == 0) {
                tail(key, c, create.watchId());
                for (int s = 1; s <= 5; s++) {
                    w(c, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, s - 1, s, s, KEY, "v" + s)));
                }
                // unsigned, so a relay can forge it: it forces a re-bootstrap that clears the cursor
                w(c, new EdgeFrame.WatchCanceled(create.watchId(), ErrorCode.GAP_UNRECOVERABLE, null, "forged"));
                return;
            }
            if (!create.withInitialSnapshot() || !create.signedBase()) {
                throw new IllegalStateException("the re-bootstrap must request a signed base");
            }
            w(c, new EdgeFrame.WatchCreated(create.watchId(),
                    List.of(new EdgeFrame.ShardMode(0, 3, EdgeFrame.Mode.SNAPSHOT_FIRST))));
            w(c, FullChainServerFrames.coverage(key, create.watchId(), 0));
            for (EdgeFrame f : StreamFixtures.attestedWatchSnapshotFrames(key, create.watchId(), 0, 3, 3,
                    StreamFixtures.entries(KEY, "v3-captured-old"), 32)) {
                w(c, f);
            }
        }, 15_000);
        assertEquals(List.of("v1", "v2", "v3", "v4", "v5"), o.values(), "the captured older base is never applied");
        assertInstanceOf(StaleStreamException.class, o.terminal, "not a verification failure (an honest lagging "
                + "node sends one), and not the reconnect budget: the staleness bound ends the watch");
        assertTrue(o.connections >= 2);
    }

    @Test
    @Tag("clause:W8-4b")
    void aBaseAttestingAnEpochBelowTheHighWaterIsNeverApplied() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        for (long attestedEpoch : new long[]{0L, 4L}) {
            Outcome o = run(key, REFUSAL_STALENESS, false, (c, create, i) -> {
                if (i == 0) {
                    tail(key, c, create.watchId());
                    w(c, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 0, 5, 5, KEY, "v5")));
                    w(c, new EdgeFrame.WatchCanceled(create.watchId(), ErrorCode.STALE_TOPOLOGY, null, "forged"));
                    return;
                }
                w(c, new EdgeFrame.WatchCreated(create.watchId(),
                        List.of(new EdgeFrame.ShardMode(0, 9, EdgeFrame.Mode.SNAPSHOT_FIRST))));
                w(c, FullChainServerFrames.coverage(key, create.watchId(), 0));
                // a later position, but an epoch below what the client already holds: not current
                for (EdgeFrame f : StreamFixtures.attestedWatchSnapshotFrames(key, create.watchId(), 0, 9,
                        attestedEpoch, StreamFixtures.entries(KEY, "suspect"), 32)) {
                    w(c, f);
                }
            }, 15_000);
            assertEquals(List.of("v5"), o.values(), "attested epoch " + attestedEpoch);
            assertInstanceOf(StaleStreamException.class, o.terminal, "the staleness bound, not the reconnect budget");
        }
    }

    @Test
    @Tag("clause:W8-4a")
    void afterAForcedRebootstrapNoDeltaIsAcceptedBeforeTheBase() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        Outcome o = run(key, null, false, (c, create, i) -> {
            if (i == 0) {
                tail(key, c, create.watchId());
                w(c, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 0, 1, 1, KEY, "v1")));
                w(c, new EdgeFrame.WatchCanceled(create.watchId(), ErrorCode.GAP_UNRECOVERABLE, null, "forged"));
                return;
            }
            tail(key, c, create.watchId());
            w(c, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 0, 1, 1, KEY, "replayed-v1")));
        }, 15_000);
        assertEquals(List.of("v1"), o.values());
        assertInstanceOf(ChainVerificationException.class, o.terminal);
    }

    @Test
    @Tag("clause:W8-4b")
    void anOlderBaseOnALivePositionIsDiscardedAndAGoodOneRaisesTheEpochFloor() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        Outcome o = run(key, null, true, (c, create, i) -> {
            w(c, new EdgeFrame.WatchCreated(create.watchId(),
                    List.of(new EdgeFrame.ShardMode(0, 6, EdgeFrame.Mode.SNAPSHOT_FIRST))));
            w(c, FullChainServerFrames.coverage(key, create.watchId(), 0));
            for (EdgeFrame f : StreamFixtures.attestedWatchSnapshotFrames(key, create.watchId(), 0, 6, 6,
                    StreamFixtures.entries(KEY, "base6"), 32)) {
                w(c, f);
            }
            for (EdgeFrame f : StreamFixtures.attestedWatchSnapshotFrames(key, create.watchId(), 0, 4, 4,
                    StreamFixtures.entries(KEY, "older4"), 32)) {
                w(c, f); // a genuine but older base on a live position: discarded
            }
            w(c, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 6, 7, 6, KEY, "epoch-at-floor")));
        }, 8_000);
        assertEquals(List.of("base6"), o.values(), "older base discarded, delta at the raised floor refused");
        assertInstanceOf(ChainVerificationException.class, o.terminal);
    }

    // ---- W8-4b trailer rules ----------------------------------------------------------------------------------

    @Test
    @Tag("clause:W8-4b")
    void aDuplicatedAttestationTagOrTheLegacyEpochTrailerIsTerminal() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        byte[] body = EdgeSnapshotCodec.serialize(StreamFixtures.snapshotOf(5, StreamFixtures.entries(KEY, "b")));
        byte[] genuine = attestedValue(key, body, 5);
        byte[] duplicated = ByteBuffer.allocate(body.length + 8 + 212).put(body)
                .putInt(EdgeSnapshotCodec.SNAPSHOT_TRAILER_MAGIC).putInt(212)
                .putShort((short) 2).putInt(100).put(genuine).putShort((short) 2).putInt(100).put(genuine).array();
        byte[] legacy = ByteBuffer.allocate(body.length + 8).put(body).putLong(5).array();
        for (byte[] shaped : List.of(duplicated, legacy)) {
            Outcome o = run(key, null, true, (c, create, i) -> {
                w(c, new EdgeFrame.WatchCreated(create.watchId(),
                        List.of(new EdgeFrame.ShardMode(0, 5, EdgeFrame.Mode.SNAPSHOT_FIRST))));
                w(c, FullChainServerFrames.coverage(key, create.watchId(), 0));
                for (EdgeFrame f : StreamFixtures.watchSnapshotFramesOf(create.watchId(), 0, 5, shaped, 64)) {
                    w(c, f);
                }
            }, 5_000);
            assertInstanceOf(ChainVerificationException.class, o.terminal);
            assertEquals(0, o.events.size());
        }
    }

    // ---- W8-4a rule 5 (epoch > 0) and rule 9 (an unreadable epoch file fails closed) --------------------------

    @Test
    @Tag("clause:W8-4a")
    void aShardBoundDeltaWithEpochZeroIsTerminal() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        Outcome o = run(key, null, false, (c, create, i) -> {
            tail(key, c, create.watchId());
            w(c, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 0, 1, 0, KEY, "epoch-zero")));
        }, 5_000);
        assertInstanceOf(ChainVerificationException.class, o.terminal);
        assertEquals(0, o.events.size());
    }

    @Test
    @Tag("clause:W8-4a")
    void aDamagedEpochFileFailsClosedInsteadOfReadingAsZero(@TempDir Path dir) throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        new FileCursorStore(dir).save("p", WatchCursor.of(0, 3L));
        new FileEpochStore(dir).save("p", 0, 3L);
        Files.write(dir.resolve(FileEpochStore.fileNameFor("p", 0)), new byte[]{1, 2, 3}); // torn
        Outcome o = run(key, null, false, new FileCursorStore(dir), new FileEpochStore(dir), "p",
                (c, create, i) -> {
                    tail(key, c, create.watchId());
                    w(c, StreamFixtures.notifyOf(StreamFixtures.shardPut(key, 0, 3, 4, 1, KEY, "replay-epoch-1")));
                }, 5_000);
        assertInstanceOf(ChainVerificationException.class, o.terminal, "never judged against a high-water of 0");
        assertEquals(0, o.events.size());

        Files.write(dir.resolve(FileEpochStore.EPOCH_LOCK_FILENAME), new byte[0]);
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(MockEdgeServer.Conn::parkUntilClosed);
             ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port(), key, null,
                     new FileCursorStore(dir), new FileEpochStore(dir)))) {
            assertThrows(IllegalStateException.class, () -> client.watch(fcv(false), WatchOptions.defaults()),
                    "a torn client-wide epoch.lock refuses the watch outright");
        }
    }

    @Test
    @Tag("clause:W8-4a")
    void anUnreadablePersistedCursorForcesASignedRebootstrapNeverASilentFromNow(@TempDir Path dir)
            throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        new FileCursorStore(dir).save("p", WatchCursor.of(0, 9L));
        try (var files = Files.list(dir)) {
            for (Path f : files.filter(p -> p.getFileName().toString().startsWith("cursor-")).toList()) {
                Files.write(f, new byte[0]); // the zero-length target a lost rename could leave
            }
        }
        AtomicReference<EdgeFrame.WatchCreate> seen = new AtomicReference<>();
        Outcome o = run(key, null, false, new FileCursorStore(dir), new FileEpochStore(dir), "p",
                (c, create, i) -> {
                    seen.set(create);
                    tail(key, c, create.watchId());
                }, 1_000);
        assertTrue(seen.get().withInitialSnapshot() && seen.get().signedBase(), "re-bootstrap with a signed base");
        assertTrue(seen.get().cursor().components().isEmpty());
        assertEquals(0, o.events.size());
    }

    // ---------------------------------------------------------------------------------------------------

    private static final class Outcome {
        final List<WatchEvent> events = new ArrayList<>();
        Throwable terminal;
        boolean closedByClient;
        int connections;
        long cursorS;
        long endedAtMillis;

        List<String> values() {
            return events.stream().flatMap(e -> e.changes().stream())
                    .map(c -> new String(c.value(), StandardCharsets.UTF_8)).toList();
        }
    }

    private static Outcome run(KeyPair key, Duration maxStaleness, boolean initialSnapshot, Script script,
                               long waitMillis) throws Exception {
        return run(key, maxStaleness, initialSnapshot, new InMemoryCursorStore(), new InMemoryEpochStore(), null,
                script, waitMillis, null);
    }

    private static Outcome run(KeyPair key, Duration maxStaleness, boolean initialSnapshot, Script script,
                               String until) throws Exception {
        return run(key, maxStaleness, initialSnapshot, new InMemoryCursorStore(), new InMemoryEpochStore(), null,
                script, 15_000, until);
    }

    private static Outcome run(KeyPair key, Duration maxStaleness, boolean initialSnapshot, CursorStore cursors,
                               EpochStore epochs, String persistKey, Script script, long waitMillis)
            throws Exception {
        return run(key, maxStaleness, initialSnapshot, cursors, epochs, persistKey, script, waitMillis, null);
    }

    /** Runs one watch until it ends, a value equals {@code until}, or {@code waitMillis} pass. */
    private static Outcome run(KeyPair key, Duration maxStaleness, boolean initialSnapshot, CursorStore cursors,
                               EpochStore epochs, String persistKey, Script script, long waitMillis, String until)
            throws Exception {
        Outcome o = new Outcome();
        java.util.concurrent.atomic.AtomicInteger index = new java.util.concurrent.atomic.AtomicInteger();
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            int i = index.getAndIncrement();
            EdgeFrame.WatchCreate create = (EdgeFrame.WatchCreate) conn.readFrame();
            script.play(conn, create, i);
            conn.parkUntilClosed();
        }); ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port(), key, maxStaleness, cursors,
                epochs))) {
            WatchOptions options = persistKey == null ? WatchOptions.defaults()
                    : WatchOptions.defaults().persistUnder(persistKey);
            Watch watch = client.watch(fcv(initialSnapshot), options);
            List<WatchEvent> got = collect(watch);
            long deadline = System.currentTimeMillis() + waitMillis;
            while (System.currentTimeMillis() < deadline && !watch.terminalFuture().isDone()
                    && (until == null || got.stream().flatMap(e -> e.changes().stream())
                    .noneMatch(c -> until.equals(new String(c.value(), StandardCharsets.UTF_8))))) {
                Thread.sleep(5);
            }
            o.endedAtMillis = System.currentTimeMillis();
            if (watch.terminalFuture().isDone()) {
                try {
                    watch.terminalFuture().get(1, TimeUnit.SECONDS);
                } catch (ExecutionException e) {
                    o.terminal = e.getCause();
                }
                o.closedByClient = true;
            }
            o.events.addAll(got);
            o.connections = server.connectionCount();
            // The watch advances its cursor only after onNext returns, so the last delivered event may not be in it
            // yet: wait for it, briefly, rather than read a cursor one event behind.
            long lastS = got.stream().filter(e -> e.gid() == 0).mapToLong(WatchEvent::s).max().orElse(-1L);
            long cursorDeadline = System.currentTimeMillis() + 2_000;
            while (!o.closedByClient && System.currentTimeMillis() < cursorDeadline
                    && watch.cursor().components().stream().filter(c -> c.gid() == 0)
                    .mapToLong(WatchCursor.Component::s).findFirst().orElse(-1L) < lastS) {
                Thread.sleep(5);
            }
            o.cursorS = watch.cursor().components().stream().filter(c -> c.gid() == 0)
                    .mapToLong(WatchCursor.Component::s).findFirst().orElse(-1L);
        }
        return o;
    }

    private static WatchTarget fcv(boolean initialSnapshot) {
        WatchTarget t = WatchTarget.key(KEY).with(WatchTarget.Flag.FULL_CHAIN_VERIFY);
        return initialSnapshot ? t.with(WatchTarget.Flag.WITH_INITIAL_SNAPSHOT) : t;
    }

    /** A signed progress statement bound to {@code nonce} (the watch_id), topology epoch 1. */
    static EdgeFrame.WatchSnapshotChunk progress(KeyPair key, long nonce, int gid, long latestSeq, long epoch,
                                                 long serverNow) throws Exception {
        Signature sig = Signature.getInstance("Ed25519");
        sig.initSign(key.getPrivate());
        sig.update(ChainAttestation.SignedProgress.signingPayload(gid, 1L, latestSeq, epoch, serverNow, nonce));
        return new EdgeFrame.WatchSnapshotChunk(nonce, gid, ChainAttestation.PROGRESS_CHUNK_INDEX,
                new ChainAttestation.SignedProgress(latestSeq, epoch, serverNow, sig.sign()).encodeValue());
    }

    private static byte[] attestedValue(KeyPair key, byte[] body, long seq) throws Exception {
        byte[] payload = ChainAttestation.BaseAttestation.signingPayload(0, 1L, seq, seq, 100L,
                ChainAttestation.sha256Prefix(body, body.length));
        Signature sig = Signature.getInstance("Ed25519");
        sig.initSign(key.getPrivate());
        sig.update(payload);
        return new ChainAttestation.BaseAttestation(0, 1L, seq, seq, 100L, sig.sign()).encodeValue();
    }

    private static void tail(KeyPair key, MockEdgeServer.Conn conn, long wid) throws Exception {
        w(conn, new EdgeFrame.WatchCreated(wid, List.of(new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL))));
        w(conn, FullChainServerFrames.coverage(key, wid, 0));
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

    private static ConfigdClientConfig config(int port, KeyPair key, Duration maxStaleness, CursorStore cursors,
                                              EpochStore epochs) {
        ConfigdClientConfig.Builder b = ConfigdClientConfig.builder().endpoint("127.0.0.1", port)
                .allowPlaintext(true).verifyWith(key.getPublic())
                .retryPolicy(new RetryPolicy(Duration.ofMillis(5), Duration.ofMillis(50), 2))
                .limits(longIdle()).cursorStore(cursors).epochStore(epochs);
        if (maxStaleness != null) {
            b.fullChainMaxStaleness(maxStaleness);
        }
        return b.build();
    }

    private static HostileServerLimits longIdle() {
        HostileServerLimits d = HostileServerLimits.defaults();
        return new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks());
    }
}
