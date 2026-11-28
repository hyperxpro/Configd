package io.configd.client.edge;

import io.configd.client.ConfigdClientConfig;
import io.configd.client.FileCursorStore;
import io.configd.client.FileEpochStore;
import io.configd.client.HostileServerLimits;
import io.configd.client.RetryPolicy;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.WatchCursor;
import io.configd.store.ConfigDelta;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * PoC for the client-side persistence paths (FileEpochStore / FileCursorStore) written without fsync.
 *
 * <p>The crash itself cannot be produced in-process. Each test plants the on-disk state that an
 * un-fsynced temp+rename can leave after power loss: the previous file contents (the rename never
 * became durable) or a zero-length target (data blocks never allocated before the rename committed).
 * Each test then restarts the client against a hostile edge and observes what the driver does. Every
 * vulnerable arm is paired with an intact-file control arm that must behave differently.
 */
@Timeout(60)
class ClientPersistenceCrashPocTest {

    private static final String KEY = "/watched";

    /**
     * full_chain_verify (the untrusted-edge mode, W8-4): the epoch high-water is the ONLY replay guard on
     * this path, because handleFullChainNotify has no (gid,S) dedup and no version-contiguity check. A
     * rolled-back or zero-length epoch.lock lets the edge replay an older leader-signed delta after restart,
     * and the application sees "old" after it saw "new".
     */
    @Test
    void lostEpochLockLetsUntrustedEdgeReplayOlderSignedDeltaAfterRestart(@TempDir Path dir) throws Exception {
        KeyPair leader = StreamFixtures.ed25519();
        ConfigDelta d1 = StreamFixtures.signedPut(leader, 0, 1, 1, KEY, "old");
        ConfigDelta d2 = StreamFixtures.signedPut(leader, 1, 2, 2, KEY, "mid");
        ConfigDelta d3 = StreamFixtures.signedPut(leader, 2, 3, 3, KEY, "new");

        // Boot 1: the genuine stream, epochs 1, 2, 3.
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            long wid = ((EdgeFrame.WatchCreate) conn.readFrame()).watchId();
            w(conn, new EdgeFrame.WatchCreated(wid, List.of(new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL))));
            w(conn, StreamFixtures.notify(1, 100, d1));
            w(conn, StreamFixtures.notify(2, 100, d2));
            w(conn, StreamFixtures.notify(3, 100, d3));
            conn.parkUntilClosed();
        }); ConfigdEdgeClient client = ConfigdEdgeClient.open(verifyingConfig(server.port(), leader, dir))) {
            List<WatchEvent> got = collect(fullChainWatch(client));
            await("all genuine events", () -> got.size() == 3);
            assertEquals("new", value(got.get(2)));
        }
        assertEquals(3L, new FileEpochStore(dir).load(), "boot 1 persisted the high-water");
        Path lock = dir.resolve(FileEpochStore.EPOCH_LOCK_FILENAME);
        byte[] intact = Files.readAllBytes(lock);

        // Control arm: intact epoch.lock => the replayed epoch-2 delta is rejected, nothing is emitted.
        Replay control = replayAfterRestart(dir, leader, d2);
        assertTrue(control.connectionClosedByClient, "control: the client fails the connection on replay");
        assertEquals(0, control.events.size(), "control: replay rejected by the persisted high-water");

        // Vulnerable arm A: the last two renames were not durable; the epoch-1 content survived. (A rollback of
        // ONE save only re-admits the latest delta, a duplicate; a regression needs the window to span >= 2.)
        new FileEpochStore(dir).save(1L);
        Replay rolledBack = replayAfterRestart(dir, leader, d2);
        assertEquals(1, rolledBack.events.size(), "rolled-back epoch.lock: replay accepted");
        assertEquals("mid", value(rolledBack.events.get(0)), "the application now sees an OLDER value");

        // Vulnerable arm B: zero-length target after power loss => load() demotes to 0 (fail-open).
        Files.write(lock, new byte[0]);
        assertEquals(0L, new FileEpochStore(dir).load());
        Replay torn = replayAfterRestart(dir, leader, d1);
        assertEquals(1, torn.events.size(), "torn epoch.lock: replay accepted");
        assertEquals("old", value(torn.events.get(0)));

        Files.write(lock, intact); // sanity: restoring the bytes restores the rejection
        assertEquals(0, replayAfterRestart(dir, leader, d1).events.size());
        assertEquals(0, replayAfterRestart(dir, leader, d2).events.size());
    }

    /**
     * A present-but-unreadable cursor file is treated as absent, and the persisted watch silently restarts
     * FROM-NOW (W3-4: "deliver only mutations after the current S") without WITH_INITIAL_SNAPSHOT. Every
     * change committed between the last durable cursor and the restart is skipped with no signal to the app.
     */
    @Test
    void corruptCursorFileSilentlyDowngradesPersistedWatchToFromNow(@TempDir Path dir) throws Exception {
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            long wid = ((EdgeFrame.WatchCreate) conn.readFrame()).watchId();
            w(conn, new EdgeFrame.WatchCreated(wid, List.of(new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL))));
            w(conn, new EdgeFrame.WatchEvent(wid, 0, 1, 100L,
                    List.of(EdgeFrame.WatchChange.put(KEY, "v1".getBytes(StandardCharsets.UTF_8)))));
            w(conn, new EdgeFrame.WatchEvent(wid, 0, 2, 100L,
                    List.of(EdgeFrame.WatchChange.put(KEY, "v2".getBytes(StandardCharsets.UTF_8)))));
            conn.parkUntilClosed();
        }); ConfigdEdgeClient client = ConfigdEdgeClient.open(trustedConfig(server.port(), dir))) {
            Watch watch = client.watch(WatchTarget.key(KEY), WatchOptions.defaults().persistUnder("w"));
            List<WatchEvent> got = collect(watch);
            await("two events", () -> got.size() == 2);
            await("cursor (0,2) persisted", () -> persistedS(dir) == 2L);
        }

        // Control arm: intact cursor file => resume at (0,2).
        EdgeFrame.WatchCreate resumed = watchCreateAfterRestart(dir);
        assertEquals(2L, componentS(resumed.cursor(), 0), "control: resumes from the persisted cursor");

        // Vulnerable arm: the zero-length target an un-fsynced rename can leave behind.
        Path file = dir.resolve("cursor-" + Base64.getUrlEncoder().withoutPadding()
                .encodeToString("w".getBytes(StandardCharsets.UTF_8)) + ".dat");
        assertTrue(Files.exists(file));
        Files.write(file, new byte[0]);
        EdgeFrame.WatchCreate afterCrash = watchCreateAfterRestart(dir);
        assertTrue(afterCrash.cursor().components().isEmpty(), "corrupt cursor => from-now (count == 0)");
        assertFalse(afterCrash.withInitialSnapshot(), "and no re-hydrate snapshot is requested: a silent gap");
    }

    /**
     * Bounds the epoch finding: in full_chain_verify mode an untrusted edge does not need a crash at all. It
     * can push UNSOLICITED, unsigned WATCH_SNAPSHOT_* frames carrying a forged value, and the driver emits it.
     */
    @Test
    void fullChainWatchAcceptsUnsolicitedUnsignedSnapshotFromUntrustedEdge(@TempDir Path dir) throws Exception {
        KeyPair leader = StreamFixtures.ed25519();
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            EdgeFrame.WatchCreate create = (EdgeFrame.WatchCreate) conn.readFrame();
            if (create.withInitialSnapshot()) {
                throw new IllegalStateException("the client asked for a snapshot; the PoC needs it unsolicited");
            }
            long wid = create.watchId();
            w(conn, new EdgeFrame.WatchCreated(wid, List.of(new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL))));
            for (EdgeFrame f : StreamFixtures.watchSnapshotFrames(wid, 0, 99, StreamFixtures.entries(KEY, "forged"),
                    64)) {
                w(conn, f);
            }
            conn.parkUntilClosed();
        }); ConfigdEdgeClient client = ConfigdEdgeClient.open(verifyingConfig(server.port(), leader, dir))) {
            List<WatchEvent> got = collect(fullChainWatch(client));
            await("forged snapshot value delivered", () -> !got.isEmpty());
            assertEquals("forged", value(got.get(0)), "an unsigned value reached a full_chain_verify watch");
        }
    }

    // ---------------------------------------------------------------------------------------------------

    private record Replay(List<WatchEvent> events, boolean connectionClosedByClient) {
    }

    private static Replay replayAfterRestart(Path dir, KeyPair leader, ConfigDelta replayed) throws Exception {
        CountDownLatch closed = new CountDownLatch(1);
        CountDownLatch sent = new CountDownLatch(1);
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            long wid = ((EdgeFrame.WatchCreate) conn.readFrame()).watchId();
            w(conn, new EdgeFrame.WatchCreated(wid, List.of(new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL))));
            w(conn, StreamFixtures.notify(1, 100, replayed)); // the captured, genuinely-signed epoch-1 delta
            sent.countDown();
            conn.parkUntilClosed();
            closed.countDown();
        }); ConfigdEdgeClient client = ConfigdEdgeClient.open(verifyingConfig(server.port(), leader, dir))) {
            List<WatchEvent> got = collect(fullChainWatch(client));
            assertTrue(sent.await(15, TimeUnit.SECONDS), "replay sent");
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (System.nanoTime() < deadline && got.isEmpty() && closed.getCount() > 0) {
                Thread.sleep(5);
            }
            return new Replay(List.copyOf(got), closed.getCount() == 0);
        }
    }

    private static EdgeFrame.WatchCreate watchCreateAfterRestart(Path dir) throws Exception {
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            long wid = ((EdgeFrame.WatchCreate) conn.readFrame()).watchId();
            w(conn, new EdgeFrame.WatchCreated(wid, List.of(new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL))));
            conn.parkUntilClosed();
        }); ConfigdEdgeClient client = ConfigdEdgeClient.open(trustedConfig(server.port(), dir))) {
            Watch watch = client.watch(WatchTarget.key(KEY), WatchOptions.defaults().persistUnder("w"));
            watch.awaitCreated(Duration.ofSeconds(10));
            EdgeFrame.WatchCreate create = server.received().stream()
                    .filter(f -> f instanceof EdgeFrame.WatchCreate).map(f -> (EdgeFrame.WatchCreate) f)
                    .findFirst().orElse(null);
            assertNotNull(create);
            return create;
        }
    }

    private static Watch fullChainWatch(ConfigdEdgeClient client) {
        return client.watch(WatchTarget.key(KEY).with(WatchTarget.Flag.FULL_CHAIN_VERIFY),
                WatchOptions.defaults().persistUnder("fc"));
    }

    private static long persistedS(Path dir) {
        return new FileCursorStore(dir).load("w").map(c -> componentS(c, 0)).orElse(-1L);
    }

    private static String value(WatchEvent e) {
        return new String(e.changes().get(0).value(), StandardCharsets.UTF_8);
    }

    private static long componentS(WatchCursor cursor, int gid) {
        return cursor.components().stream().filter(c -> c.gid() == gid).mapToLong(WatchCursor.Component::s)
                .findFirst().orElse(-1L);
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

    private static ConfigdClientConfig verifyingConfig(int port, KeyPair leader, Path dir) {
        return ConfigdClientConfig.builder().endpoint("127.0.0.1", port).allowPlaintext(true)
                .verifyWith(leader.getPublic()).dataDir(dir).retryPolicy(fastRetry()).limits(longIdle()).build();
    }

    private static ConfigdClientConfig trustedConfig(int port, Path dir) {
        return ConfigdClientConfig.builder().endpoint("127.0.0.1", port).allowPlaintext(true)
                .trustUnverified().dataDir(dir).retryPolicy(fastRetry()).limits(longIdle()).build();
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
