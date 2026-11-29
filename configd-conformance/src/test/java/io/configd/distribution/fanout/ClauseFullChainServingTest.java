package io.configd.distribution.fanout;

import io.configd.common.Clock;
import io.configd.distribution.CommitNotification;
import io.configd.distribution.CommitNotificationSource;
import io.configd.distribution.FanOutBuffer;
import io.configd.distribution.ReplaySource;
import io.configd.distribution.wire.ChainAttestation;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeSnapshotCodec;
import io.configd.distribution.wire.ErrorCode;
import io.configd.distribution.wire.WatchCursor;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigMutation;
import io.configd.store.ConfigSigner;
import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import io.configd.store.VersionedValue;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Server conformance for full_chain_verify (RFC 02 W5-4a, W8-4a rule 2, W8-4b, W8-4c), driven through the real
 * {@link FanOutConnectionDriver} on its deterministic session seams (no threads, no I/O): which WATCH_CREATEs a
 * serving node refuses, that a full_chain_verify connection carries nothing else, that every catch-up snapshot
 * (initial, gap, demotion) is attested, and that signed progress is emitted per covered shard and bound to the
 * watch_id. The old-server reject is checked against the real pre-W8-4b mask through the real validator.
 */
class ClauseFullChainServingTest {

    private static final int ALL = EdgeFrame.WATCH_FLAG_FULL_CHAIN_VERIFY | EdgeFrame.WATCH_FLAG_SIGNED_BASE
            | EdgeFrame.WATCH_FLAG_SHARD_BOUND | EdgeFrame.WATCH_FLAG_SIGNED_PROGRESS;
    private static final WatchAuthorizer ROOT = (p, r, t) -> true;

    private final ConfigSigner key = signer();
    private final Recorder out = new Recorder();
    private long now = 10_000L;
    private FanOutBuffer[] buffers;
    private ConfigSnapshot[] snaps;
    private FanOutConnectionDriver driver;

    // ---- W5-4a: what a serving node refuses ------------------------------------------------------------------

    @Test
    @Tag("clause:W5-4a")
    void theServerRefusesEveryIncompleteOrMisplacedSubModeCombination() {
        Map<String, Integer> refused = new LinkedHashMap<>();
        refused.put("bit3 without bit0", EdgeFrame.WATCH_FLAG_SIGNED_BASE);
        refused.put("bit4 without bit0", EdgeFrame.WATCH_FLAG_SHARD_BOUND);
        refused.put("bit5 without bit0", EdgeFrame.WATCH_FLAG_SIGNED_PROGRESS);
        refused.put("bit0 + bit2 without bit3", ALL & ~EdgeFrame.WATCH_FLAG_SIGNED_BASE
                | EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT);
        refused.put("bit0 alone (the legacy mode)", EdgeFrame.WATCH_FLAG_FULL_CHAIN_VERIFY);
        refused.put("bit0 without bit3", ALL & ~EdgeFrame.WATCH_FLAG_SIGNED_BASE);
        refused.put("bit0 without bit5", ALL & ~EdgeFrame.WATCH_FLAG_SIGNED_PROGRESS);
        refused.put("an undefined bit (bit6)", ALL | 0x40);
        for (Map.Entry<String, Integer> e : refused.entrySet()) {
            setup(1, key);
            create(1, e.getValue());
            assertRefused(1, e.getKey());
        }
        setup(1, null);
        create(1, ALL);
        assertRefused(1, "a node without the signing key");
        setup(1, key);
        create(1, ALL);
        assertEquals(1, out.ofType(EdgeFrame.WatchCreated.class).size(), "the complete request is served");
    }

    @Test
    @Tag("clause:W5-4a")
    void overSeveralShardsShardBoundIsMandatory() {
        setup(3, key);
        create(1, ALL & ~EdgeFrame.WATCH_FLAG_SHARD_BOUND);
        assertRefused(1, "N>1 without bit4: a verbatim NOTIFY names no shard");
        setup(3, key);
        create(1, ALL);
        assertEquals(3, out.ofType(EdgeFrame.WatchCreated.class).get(0).shards().size(), "match-all: every shard");
    }

    @Test
    @Tag("clause:W5-4a")
    @Tag("clause:W8-4b")
    void aPreW84bServerRejectsTheNewBitsThroughItsRealMask() {
        assertEquals(0x07, WatchTargetValidator.V1_KNOWN_FLAGS_MASK, "the mask every earlier server shipped");
        for (int bit : new int[]{EdgeFrame.WATCH_FLAG_SIGNED_BASE, EdgeFrame.WATCH_FLAG_SHARD_BOUND,
                EdgeFrame.WATCH_FLAG_SIGNED_PROGRESS}) {
            assertNotNull(WatchTargetValidator.validate(0, EdgeFrame.WATCH_TARGET_FULL, new byte[0],
                    EdgeFrame.WATCH_FLAG_FULL_CHAIN_VERIFY | bit, WatchTargetValidator.V1_KNOWN_FLAGS_MASK),
                    "an old server answers BAD_SUBSCRIBE to bit 0x" + Integer.toHexString(bit));
        }
        assertNull(WatchTargetValidator.validate(0, EdgeFrame.WATCH_TARGET_FULL, new byte[0],
                EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT, WatchTargetValidator.V1_KNOWN_FLAGS_MASK),
                "and still serves the requests it always served");
    }

    // ---- W8-4a rule 2: a full_chain_verify connection carries nothing else ------------------------------------

    @Test
    @Tag("clause:W8-4a")
    void aFullChainVerifyWatchNeverSharesItsConnection() {
        setup(1, key);
        driver.onInboundFrame(new EdgeFrame.WatchCreate(1, 0, EdgeFrame.WATCH_TARGET_FULL, new byte[0],
                WatchCursor.fromNow(), 0));
        driver.drainInboundCommands();
        create(2, ALL);
        assertRefused(2, "fcv on a connection that already carries a watch");

        setup(1, key);
        create(1, ALL);
        create(2, ALL);
        driver.onInboundFrame(new EdgeFrame.WatchCreate(3, 0, EdgeFrame.WATCH_TARGET_FULL, new byte[0],
                WatchCursor.fromNow(), 0));
        driver.drainInboundCommands();
        assertRefused(2, "a second fcv watch");
        assertRefused(3, "a trusted-edge watch after an fcv one");
        assertEquals(1, out.ofType(EdgeFrame.WatchCreated.class).size());
    }

    @Test
    @Tag("clause:W8-4a")
    @Tag("clause:W5-2")
    void everyForwardedDeltaIsVerifiedThenBoundToItsShardAndAForgedOneIsNeverForwarded() throws Exception {
        setup(2, key);
        create(1, ALL);
        buffers[1].publish(leaderSigned(key, 1, "/x", "v"));
        sweep();
        List<CommitNotification> sent = notified();
        assertEquals(1, sent.size());
        assertTrue(out.ofType(EdgeFrame.WatchEvent.class).isEmpty(), "never an unsigned WATCH_EVENT");
        CommitNotification cn = sent.get(0);
        assertEquals(1, ChainAttestation.shardHintGid(cn.delta().nonce()));
        assertTrue(key.verify(ChainAttestation.shardBoundPayload(1, WatchCursor.INITIAL_TOPOLOGY_EPOCH,
                cn.commitTimestampMillis(), cn.delta()), cn.delta().signature()));

        setup(1, key);
        create(1, ALL);
        buffers[0].publish(leaderSigned(signer(), 1, "/x", "forged")); // a key that is not the cluster's
        sweep();
        assertTrue(notified().isEmpty(), "a delta whose leader signature fails is never re-signed");
        List<EdgeFrame.WatchCanceled> canceled = out.ofType(EdgeFrame.WatchCanceled.class);
        assertFalse(canceled.isEmpty(), "the watch is ended loudly");
        // RFC 02 W8-4a / 07 E3-1: the chain cannot be served verifiably from the cursor, so the reason is a gap the
        // driver re-bootstraps from - not SERVER_SHUTDOWN, which on WATCH_CANCELED is the cancel-ack (07 E3-3).
        assertEquals(ErrorCode.GAP_UNRECOVERABLE, canceled.get(0).code());
        assertEquals(ErrorCode.GAP_UNRECOVERABLE, out.closedWith, "and the connection closes with the same reason");
    }

    // ---- W8-4b: every catch-up snapshot is attested ----------------------------------------------------------

    @Test
    @Tag("clause:W8-4b")
    void theInitialTheGapAndTheDemotionSnapshotAreEachAttested() throws Exception {
        // initial
        setup(1, key);
        publishAndSnapshot(0, 3);
        create(1, ALL | EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT);
        sweep();
        sweep();
        assertAttestedBase(0, 3);

        // gap: the cursor falls behind the ring and the shard re-snapshots
        setup(1, key, 4);
        create(1, ALL);
        publishAndSnapshot(0, 12); // 12 commits into a 4-slot ring before the first sweep
        sweep();
        sweep();
        sweep();
        assertAttestedBase(0, 12);

        // demotion: the transport refuses, the core demotes, then catches up by snapshot
        setup(1, key);
        create(1, ALL);
        out.refuse = true;
        publishAndSnapshot(0, 2);
        sweep();
        out.refuse = false;
        for (int i = 0; i < 4; i++) {
            sweep();
        }
        assertTrue(out.ofType(EdgeFrame.ErrorClose.class).stream()
                .anyMatch(e -> e.code() == ErrorCode.DEMOTED_TO_CATCHUP), "the demotion notice");
        assertAttestedBase(0, 2);
    }

    // ---- W8-4c: signed progress ------------------------------------------------------------------------------

    @Test
    @Tag("clause:W8-4c")
    void signedProgressCoversEveryShardIdleOrNotIsBoundToTheWatchIdAndNeverClaimsUnsentCommits() throws Exception {
        setup(2, key);
        driver.withSignedProgressIntervalMs(500);
        buffers[0].publish(leaderSigned(key, 1, "/a", "1"));
        long nonce = 0x6E6F6E6365L;
        create(nonce, ALL);
        sweep(); // round 1 at t=10000
        buffers[0].publish(leaderSigned(key, 2, "/b", "2"));
        now += 600;
        sweep(); // the delta at 2 goes out, then round 2
        List<EdgeFrame.WatchSnapshotChunk> progress = new ArrayList<>();
        for (EdgeFrame.WatchSnapshotChunk c : out.ofType(EdgeFrame.WatchSnapshotChunk.class)) {
            if (c.index() == ChainAttestation.PROGRESS_CHUNK_INDEX) {
                progress.add(c);
            }
        }
        assertEquals(4, progress.size(), "two rounds x two covered shards");
        for (EdgeFrame.WatchSnapshotChunk c : progress) {
            ChainAttestation.SignedProgress p = ChainAttestation.SignedProgress.decodeValue(c.bytes());
            assertEquals(nonce, c.watchId());
            assertTrue(key.verify(ChainAttestation.SignedProgress.signingPayload(c.gid(),
                    WatchCursor.INITIAL_TOPOLOGY_EPOCH, p.latestSeq(), p.signingEpoch(), p.serverNowMillis(),
                    nonce), p.signature()));
            assertFalse(key.verify(ChainAttestation.SignedProgress.signingPayload(c.gid(),
                    WatchCursor.INITIAL_TOPOLOGY_EPOCH, p.latestSeq(), p.signingEpoch(), p.serverNowMillis(),
                    nonce + 1), p.signature()), "useless to any other watch");
        }
        assertEquals(2L, ChainAttestation.SignedProgress.decodeValue(progress.get(2).bytes()).latestSeq());
        int deltaAt = out.frames.indexOf(out.ofType(EdgeFrame.Notify.class).get(0));
        assertTrue(deltaAt < out.frames.indexOf(progress.get(2)), "the delta precedes the statement claiming it");
    }

    // ---- W8-4d: signed coverage ------------------------------------------------------------------------------

    @Test
    @Tag("clause:W8-4d")
    void theCoverageStatementFollowsWatchCreatedNamesEveryShardAndIsBoundToTheWatchId() throws Exception {
        setup(3, key);
        long nonce = 0x636F766572L;
        create(nonce, ALL);
        sweep();
        EdgeFrame.WatchCreated created = out.ofType(EdgeFrame.WatchCreated.class).get(0);
        int at = out.frames.indexOf(created);
        EdgeFrame next = out.frames.get(at + 1);
        EdgeFrame.WatchSnapshotChunk c = assertInstanceOf(EdgeFrame.WatchSnapshotChunk.class, next,
                "the statement is the very next frame after WATCH_CREATED");
        assertEquals(ChainAttestation.COVERAGE_CHUNK_INDEX, c.index());
        assertEquals(ChainAttestation.COVERAGE_CHUNK_GID, c.gid());
        assertEquals(nonce, c.watchId());
        ChainAttestation.SignedCoverage cov = ChainAttestation.SignedCoverage.decodeValue(c.bytes());
        assertArrayEquals(new int[]{0, 1, 2}, cov.gids(), "a full_chain_verify watch covers every shard");
        assertEquals(List.of(0, 1, 2), created.shards().stream().map(EdgeFrame.ShardMode::gid).toList(),
                "WATCH_CREATED lists exactly the signed set");
        assertTrue(key.verify(ChainAttestation.SignedCoverage.signingPayload(WatchCursor.INITIAL_TOPOLOGY_EPOCH,
                cov.gids(), nonce), cov.signature()));
        assertFalse(key.verify(ChainAttestation.SignedCoverage.signingPayload(WatchCursor.INITIAL_TOPOLOGY_EPOCH,
                cov.gids(), nonce + 1), cov.signature()), "useless to any other watch");
        assertEquals(1, out.ofType(EdgeFrame.WatchSnapshotChunk.class).stream()
                .filter(x -> x.index() == ChainAttestation.COVERAGE_CHUNK_INDEX).count(), "exactly one per watch");
    }

    @Test
    @Tag("clause:W8-4d")
    void aTrustedEdgeWatchNeverReceivesACoverageStatement() {
        setup(2, key);
        create(7L, 0);
        sweep();
        assertEquals(1, out.ofType(EdgeFrame.WatchCreated.class).size());
        assertTrue(out.ofType(EdgeFrame.WatchSnapshotChunk.class).stream()
                .noneMatch(x -> x.index() == ChainAttestation.COVERAGE_CHUNK_INDEX), "C3a: only bit5 connections");
    }

    // ---------------------------------------------------------------------------------------------------

    private void setup(int shards, ConfigSigner signer) {
        setup(shards, signer, 64);
    }

    private void setup(int shards, ConfigSigner signer, int ringSlots) {
        out.frames.clear();
        out.refuse = false;
        buffers = new FanOutBuffer[shards];
        snaps = new ConfigSnapshot[shards];
        Map<Integer, CommitNotificationSource> sources = new LinkedHashMap<>();
        Map<Integer, ReplaySource> replays = new LinkedHashMap<>();
        int[] gids = new int[shards];
        for (int g = 0; g < shards; g++) {
            int gid = g;
            buffers[g] = new FanOutBuffer(ringSlots);
            snaps[g] = new ConfigSnapshot(HamtMap.empty(), 0L, 0L);
            sources.put(g, buffers[g]);
            replays.put(g, () -> new ReplaySource.Replay(snaps[gid], snaps[gid].version(), snaps[gid].version()));
            gids[g] = g;
        }
        Clock clock = new Clock() {
            @Override
            public long currentTimeMillis() {
                return now;
            }

            @Override
            public long nanoTime() {
                return now * 1_000_000L;
            }
        };
        driver = new FanOutConnectionDriver(sources, replays, gids, t -> gids.clone(),
                WatchCursor.INITIAL_TOPOLOGY_EPOCH, out, FanOutConfig.defaults(), FanOutSessionMetrics.NOOP, clock,
                new SlowConsumerGovernor(SlowConsumerPolicyConfig.defaults(), FanOutSessionMetrics.NOOP), "edge-1",
                (c, m) -> { }, ROOT).withChainSigner(signer);
    }

    private void create(long watchId, int flags) {
        driver.onInboundFrame(new EdgeFrame.WatchCreate(watchId, 0, EdgeFrame.WATCH_TARGET_KEY,
                "/k".getBytes(StandardCharsets.UTF_8), WatchCursor.fromNow(), flags));
        driver.drainInboundCommands();
    }

    private void sweep() {
        driver.drainInboundCommands();
        driver.sweep(now);
    }

    private void assertRefused(long watchId, String why) {
        assertTrue(out.ofType(EdgeFrame.WatchCanceled.class).stream()
                .anyMatch(c -> c.watchId() == watchId && c.code() == ErrorCode.BAD_SUBSCRIBE), why);
    }

    private List<CommitNotification> notified() {
        List<CommitNotification> all = new ArrayList<>();
        out.ofType(EdgeFrame.Notify.class).forEach(n -> all.addAll(n.notifications()));
        return all;
    }

    /** Publishes leader-signed commits 1..upTo on shard g (epoch = seq) and sets the shard's state to seq upTo. */
    private void publishAndSnapshot(int g, long upTo) throws Exception {
        HamtMap<String, VersionedValue> data = HamtMap.empty();
        for (long s = 1; s <= upTo; s++) {
            buffers[g].publish(leaderSigned(key, s, "/k" + s, "v" + s));
            data = data.put("/k" + s, new VersionedValue(("v" + s).getBytes(StandardCharsets.UTF_8), s, 0L));
        }
        snaps[g] = new ConfigSnapshot(data, upTo, 77L);
    }

    private void assertAttestedBase(int gid, long seq) throws Exception {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (EdgeFrame.WatchSnapshotChunk c : out.ofType(EdgeFrame.WatchSnapshotChunk.class)) {
            if (c.gid() == gid && c.index() < ChainAttestation.COVERAGE_CHUNK_INDEX) { // transfer chunks only
                body.write(c.bytes());
            }
        }
        byte[] bytes = body.toByteArray();
        assertTrue(bytes.length > 0, "a catch-up snapshot was sent for shard " + gid);
        EdgeSnapshotCodec.Parsed parsed = EdgeSnapshotCodec.deserializeWithTrailer(bytes);
        assertEquals(EdgeSnapshotCodec.TrailerForm.TLV, parsed.form());
        ChainAttestation.BaseAttestation a = parsed.baseAttestation();
        assertNotNull(a, "attested");
        assertEquals(gid, a.gid());
        assertEquals(seq, a.snapshotSeq());
        assertEquals(seq, a.signingEpoch(), "the exact epoch at the base, from the state machine");
        assertTrue(key.verify(a.signingPayload(ChainAttestation.sha256Prefix(bytes, parsed.trailerStart())),
                a.signature()));
    }

    private static CommitNotification leaderSigned(ConfigSigner k, long seq, String key, String val)
            throws Exception {
        List<ConfigMutation> m = List.of(new ConfigMutation.Put(key, val.getBytes(StandardCharsets.UTF_8)));
        byte[] nonce = ByteBuffer.allocate(8).putLong(seq).array();
        ConfigDelta unsigned = new ConfigDelta(seq - 1, seq, m, null, seq, nonce);
        return new CommitNotification(seq, 1_000L + seq,
                new ConfigDelta(seq - 1, seq, m, k.sign(unsigned.signingPayload()), seq, nonce));
    }

    private static ConfigSigner signer() {
        try {
            return new ConfigSigner(KeyPairGenerator.getInstance("Ed25519").generateKeyPair());
        } catch (java.security.GeneralSecurityException e) {
            throw new AssertionError(e);
        }
    }

    private static final class Recorder implements TransportSink {
        final List<EdgeFrame> frames = new ArrayList<>();
        boolean refuse;
        ErrorCode closedWith;

        @Override
        public boolean offer(EdgeFrame frame) {
            if (refuse && frame instanceof EdgeFrame.Notify) {
                return false;
            }
            frames.add(frame);
            return true;
        }

        @Override
        public void close(ErrorCode code, String message) {
            closedWith = code;
        }

        <T extends EdgeFrame> List<T> ofType(Class<T> type) {
            List<T> r = new ArrayList<>();
            for (EdgeFrame f : frames) {
                if (type.isInstance(f)) {
                    r.add(type.cast(f));
                }
            }
            return r;
        }
    }
}
