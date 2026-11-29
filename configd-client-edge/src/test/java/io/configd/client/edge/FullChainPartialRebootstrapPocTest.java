package io.configd.client.edge;

import io.configd.client.ConfigdClientConfig;
import io.configd.client.CursorStore;
import io.configd.client.FileCursorStore;
import io.configd.client.FileEpochStore;
import io.configd.client.HostileServerLimits;
import io.configd.client.RetryPolicy;
import io.configd.distribution.wire.ChainAttestation;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.EdgeSnapshotCodec;
import io.configd.distribution.wire.ErrorCode;
import io.configd.distribution.wire.WatchCursor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.Signature;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Red-team PoC (RFC 02 W8-4a rules 5, 9 and 10, plus W6-1), in the window between a forced re-bootstrap and the
 * last base it asked for.
 *
 * <p>A forced re-bootstrap clears the cursor and keeps {@code floor[gid]} only in memory. When a base for one
 * shard is accepted, the whole cursor vector is persisted, and every shard still waiting for its base is written
 * as {@code S = 0}. A persisted {@code 0} reads back as a <em>from-now</em> component. If the process restarts or
 * the app reopens the watch before the remaining bases arrive, the floor is gone. That shard is then resumed
 * from-now without {@code with_initial_snapshot} and is anchored at the next signed progress statement's
 * {@code latestSeq}. Every commit between its old position and "now" is skipped silently: no event, no error.
 *
 * <p>Position: a keyless relay forges the unsigned {@code WATCH_CANCELED(GAP_UNRECOVERABLE)}. It forwards one
 * shard's genuine base and withholds the other until the client restarts. An honest multi-shard gap followed
 * by a crash or redeploy reaches the same persisted state. Signed statements are produced with the cluster key,
 * standing in for "genuine, forwarded by the relay".
 */
@Timeout(120)
class FullChainPartialRebootstrapPocTest {

    private static final String KEY = "/watched";
    private static final String PKEY = "p";

    @Test
    void regression_aShardStillAwaitingItsBaseIsNeverPersistedAsFromNow(@TempDir Path dir) throws Exception {
        KeyPair key = StreamFixtures.ed25519();

        // Boot 1: both shards anchored (0 -> 5, 1 -> 7); a forged GAP; only shard 0's base is forwarded.
        List<EdgeFrame.WatchCreate> creates1 = new CopyOnWriteArrayList<>();
        runBoot(key, dir, creates1, (conn, wid, index) -> {
            if (index == 1) {
                created(key, conn, wid, EdgeFrame.Mode.TAIL, 0, 1);
                progress(conn, key, wid, 0, 5, 5);
                progress(conn, key, wid, 1, 7, 7);
                Thread.sleep(150);
                w(conn, new EdgeFrame.WatchCanceled(wid, ErrorCode.GAP_UNRECOVERABLE, null, "forged gap"));
                return;
            }
            created(key, conn, wid, EdgeFrame.Mode.SNAPSHOT_FIRST, 0, 1);
            for (EdgeFrame f : attestedBase(key, wid, 0, 6, 6, Map.of(KEY, "base-6"))) {
                w(conn, f);
            }
            // shard 1's base is withheld
        }, w -> w.cursor().components().stream().anyMatch(c -> c.gid() == 0 && c.s() == 6));
        assertEquals(2, creates1.size(), "boot 1 re-bootstrapped once");

        long persistedShard1 = s(new FileCursorStore(dir).loadChecked(PKEY).cursor(), 1);

        // Boot 2 (restart): the relay forwards only a genuine signed progress for shard 1 at latestSeq 20.
        List<EdgeFrame.WatchCreate> creates2 = new CopyOnWriteArrayList<>();
        Boot b2 = runBoot(key, dir, creates2, (conn, wid, index) -> {
            created(key, conn, wid, EdgeFrame.Mode.TAIL, 0, 1);
            progress(conn, key, wid, 1, 20, 20);
        }, w -> w.terminalFuture().isDone()
                || w.cursor().components().stream().anyMatch(c -> c.gid() == 1 && c.s() == 20));
        EdgeFrame.WatchCreate create = creates2.get(0);
        boolean askedForBase = (create.flags() & EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT) != 0;
        long resumedAt = s(create.cursor(), 1);
        assertTrue(askedForBase || resumedAt >= 7,
                "after a restart, shard 1 resumes from its pre-re-bootstrap position (7) or asks for a base; it was "
                        + "resumed at " + resumedAt + " without a base, then anchored at " + s(b2.cursor, 1)
                        + " (terminal: " + b2.terminal + ")");
        assertFalse(s(b2.cursor, 1) == 20 && !askedForBase,
                "shard 1 was silently anchored at 20, skipping 8..20 with no event and no error");
        assertNotEquals(0L, persistedShard1,
                "shard 1 is still waiting for its base: its persisted position must not read back as from-now (0)");
    }

    /**
     * The in-process variant: the connection drops while shard 1's base is still pending. The reconnect resumed
     * with {@code cursor[1] = 0} and without {@code with_initial_snapshot}. No delta and no anchoring progress may be
     * accepted for shard 1 there (its floor is pending), so even an honest server could never bring it back. The
     * shard went stale, or a delta ended the watch as a verification failure.
     */
    @Test
    void regression_aReconnectWithABasePendingAsksForTheBaseAgain(@TempDir Path dir) throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        List<EdgeFrame.WatchCreate> creates = new CopyOnWriteArrayList<>();
        runBoot(key, dir, creates, (conn, wid, index) -> {
            if (index == 1) {
                created(key, conn, wid, EdgeFrame.Mode.TAIL, 0, 1);
                progress(conn, key, wid, 0, 5, 5);
                progress(conn, key, wid, 1, 7, 7);
                Thread.sleep(150);
                w(conn, new EdgeFrame.WatchCanceled(wid, ErrorCode.GAP_UNRECOVERABLE, null, "forged gap"));
                return;
            }
            if (index == 2) {
                created(key, conn, wid, EdgeFrame.Mode.SNAPSHOT_FIRST, 0, 1);
                for (EdgeFrame f : attestedBase(key, wid, 0, 6, 6, Map.of(KEY, "base-6"))) {
                    w(conn, f);
                }
                Thread.sleep(150);
                conn.close(); // the transport drops before shard 1's base
                return;
            }
            created(key, conn, wid, EdgeFrame.Mode.SNAPSHOT_FIRST, 0, 1);
        }, w -> creates.size() >= 3);
        assertTrue(creates.size() >= 3, "the client reconnected after the drop");
        EdgeFrame.WatchCreate third = creates.get(2);
        assertTrue((third.flags() & EdgeFrame.WATCH_FLAG_WITH_INITIAL_SNAPSHOT) != 0,
                "a reconnect while shard 1's base is pending asks for the base again; it sent cursor "
                        + third.cursor() + " without with_initial_snapshot");
    }

    // --- harness ---------------------------------------------------------------------------------------------

    @FunctionalInterface
    private interface Script {
        void play(MockEdgeServer.Conn conn, long watchId, int index) throws Exception;
    }

    private record Boot(WatchCursor cursor, Throwable terminal) {
    }

    private static Boot runBoot(KeyPair key, Path dir, List<EdgeFrame.WatchCreate> creates, Script script,
                                java.util.function.Predicate<Watch> done) throws Exception {
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            EdgeFrame f;
            while ((f = conn.readFrame()) != null && !(f instanceof EdgeFrame.WatchCreate)) {
                // skip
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
                .retryPolicy(new RetryPolicy(Duration.ofMillis(5), Duration.ofMillis(50), 3))
                .fullChainMaxStaleness(Duration.ofSeconds(30)).limits(longIdle())
                .cursorStore(new FileCursorStore(dir)).epochStore(new FileEpochStore(dir)).build())) {
            Watch watch = client.watch(WatchTarget.key(KEY).with(WatchTarget.Flag.FULL_CHAIN_VERIFY),
                    WatchOptions.defaults().persistUnder(PKEY));
            watch.subscribe(new Flow.Subscriber<>() {
                public void onSubscribe(Flow.Subscription s) {
                    s.request(Long.MAX_VALUE);
                }

                public void onNext(WatchEvent item) {
                }

                public void onError(Throwable t) {
                }

                public void onComplete() {
                }
            });
            await(() -> done.test(watch));
            Throwable terminal = null;
            if (watch.terminalFuture().isCompletedExceptionally()) {
                try {
                    watch.terminalFuture().join();
                } catch (java.util.concurrent.CompletionException e) {
                    terminal = e.getCause();
                }
            }
            return new Boot(watch.cursor(), terminal);
        }
    }

    private static void progress(MockEdgeServer.Conn conn, KeyPair key, long wid, int gid, long latestSeq,
                                 long signingEpoch) throws Exception {
        long now = System.currentTimeMillis();
        byte[] payload = ChainAttestation.SignedProgress.signingPayload(gid, WatchCursor.INITIAL_TOPOLOGY_EPOCH,
                latestSeq, signingEpoch, now, wid);
        ChainAttestation.SignedProgress p = new ChainAttestation.SignedProgress(latestSeq, signingEpoch, now,
                sign(key, payload));
        w(conn, new EdgeFrame.WatchSnapshotChunk(wid, gid, ChainAttestation.PROGRESS_CHUNK_INDEX, p.encodeValue()));
    }

    private static List<EdgeFrame> attestedBase(KeyPair key, long wid, int gid, long seq, long signingEpoch,
                                                Map<String, String> entries) throws Exception {
        byte[] body = EdgeSnapshotCodec.serialize(StreamFixtures.snapshotOf(seq, entries));
        byte[] payload = ChainAttestation.BaseAttestation.signingPayload(gid, WatchCursor.INITIAL_TOPOLOGY_EPOCH,
                seq, signingEpoch, 100L, ChainAttestation.sha256Prefix(body, body.length));
        byte[] attested = EdgeSnapshotCodec.appendBaseAttestation(body, new ChainAttestation.BaseAttestation(gid,
                WatchCursor.INITIAL_TOPOLOGY_EPOCH, seq, signingEpoch, 100L, sign(key, payload)));
        return StreamFixtures.watchSnapshotFramesOf(wid, gid, seq, attested, 64);
    }

    private static byte[] sign(KeyPair key, byte[] payload) throws Exception {
        Signature sig = Signature.getInstance("Ed25519");
        sig.initSign(key.getPrivate());
        sig.update(payload);
        return sig.sign();
    }

    private static long s(WatchCursor c, int gid) {
        return c.components().stream().filter(x -> x.gid() == gid).mapToLong(WatchCursor.Component::s)
                .findFirst().orElse(-1L);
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

    private static void w(MockEdgeServer.Conn conn, EdgeFrame frame) throws Exception {
        conn.send(frame, EdgeFrameCodec.EDGE_WIRE_VERSION_V2);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
        while (System.nanoTime() < deadline && !condition.getAsBoolean()) {
            Thread.sleep(10);
        }
        Thread.sleep(150); // let a late frame or terminal land
    }

    private static HostileServerLimits longIdle() {
        HostileServerLimits d = HostileServerLimits.defaults();
        return new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks());
    }

    @SuppressWarnings("unused")
    private static String str(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }

    @SuppressWarnings("unused")
    private static CursorStore.Status status(Path dir) {
        return new FileCursorStore(dir).loadChecked(PKEY).status();
    }
}
