package io.configd.client.edge;

import io.configd.client.ChainVerificationException;
import io.configd.client.ConfigdClientConfig;
import io.configd.client.FileCursorStore;
import io.configd.client.FileEpochStore;
import io.configd.client.HostileServerLimits;
import io.configd.client.RetryPolicy;
import io.configd.distribution.CommitNotification;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.WatchCursor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.zip.CRC32C;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Regression suite for the client-side persistence paths (FileEpochStore / FileCursorStore) and the
 * full_chain_verify watch against an untrusted edge. Each test started life as a PoC that asserted the
 * vulnerable behaviour; the assertions are now inverted and pin the fix.
 *
 * <p>The crash itself cannot be produced in-process. Each test plants the on-disk state an un-fsynced
 * temp+rename could leave after power loss (the previous file contents, or a zero-length target), restarts the
 * client against a hostile edge, and observes the driver. The stores now write durably, so these states should
 * not arise; the tests prove the driver stays safe even if they do.
 */
@Timeout(60)
class ClientPersistenceCrashPocTest {

    private static final String KEY = "/watched";

    /**
     * A rolled-back or zero-length epoch.lock no longer lets an untrusted edge replay an older signed delta after a
     * restart: the persisted cursor drops the replay as a redelivery (W8-4a rule 5) before any epoch check, and the
     * genuine continuation still flows. Losing BOTH sidecars forces a signed re-bootstrap, and a replayed delta
     * offered in place of the requested base is rejected terminally.
     */
    @Test
    void lostEpochLockNoLongerLetsUntrustedEdgeReplayOlderSignedDeltaAfterRestart(@TempDir Path dir)
            throws Exception {
        KeyPair leader = StreamFixtures.ed25519();
        CommitNotification d1 = StreamFixtures.shardPut(leader, 0, 0, 1, 1, KEY, "old");
        CommitNotification d2 = StreamFixtures.shardPut(leader, 0, 1, 2, 2, KEY, "mid");
        CommitNotification d3 = StreamFixtures.shardPut(leader, 0, 2, 3, 3, KEY, "new");
        CommitNotification d4 = StreamFixtures.shardPut(leader, 0, 3, 4, 4, KEY, "newer");
        CommitNotification d5 = StreamFixtures.shardPut(leader, 0, 4, 5, 5, KEY, "newer-still");
        CommitNotification d6 = StreamFixtures.shardPut(leader, 0, 5, 6, 6, KEY, "newest");

        // Boot 1: the genuine stream, epochs 1, 2, 3.
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            long wid = ((EdgeFrame.WatchCreate) conn.readFrame()).watchId();
            w(conn, new EdgeFrame.WatchCreated(wid, List.of(new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL))));
            w(conn, StreamFixtures.coverage(leader, wid, 0));
            w(conn, StreamFixtures.notifyOf(d1));
            w(conn, StreamFixtures.notifyOf(d2));
            w(conn, StreamFixtures.notifyOf(d3));
            conn.parkUntilClosed();
        }); ConfigdEdgeClient client = ConfigdEdgeClient.open(verifyingConfig(server.port(), leader, dir))) {
            List<WatchEvent> got = collect(fullChainWatch(client));
            await("all genuine events", () -> got.size() == 3);
            assertEquals("new", value(got.get(2)));
            await("cursor (0,3) persisted", () -> persistedS(dir, "fc") == 3L);
        }
        assertEquals(3L, new FileEpochStore(dir).load(), "boot 1 persisted the high-water");
        Path lock = dir.resolve(FileEpochStore.EPOCH_LOCK_FILENAME);
        byte[] intact = Files.readAllBytes(lock);

        // Control arm: intact sidecars => the replayed epoch-2 delta is dropped; the continuation is delivered.
        Restart control = restartAndServe(dir, leader, d2, d4);
        assertEquals(List.of("newer"), values(control.events), "control: replay dropped, continuation delivered");
        assertFalse(control.closedByClient, "a redelivery is not a verification failure (W6-1)");

        // Arm A: the last two epoch renames were not durable; the epoch-1 content survived. save() itself can no
        // longer roll the high-water back, so plant the bytes directly.
        new FileEpochStore(dir).save(1L);
        assertEquals(4L, new FileEpochStore(dir).load(),
                "FileEpochStore.save never lowers the high-water (4: the control arm applied d4)");
        Files.write(lock, epochLockBytes(1L));
        Restart rolledBack = restartAndServe(dir, leader, d2, d5);
        assertEquals(List.of("newer-still"), values(rolledBack.events),
                "rolled-back epoch.lock: replay still dropped");

        // Arm B: a zero-length epoch.lock is no longer read as 0 (which would reopen the replay window): the store
        // fails closed, and the watch refuses to start rather than run without its replay floor.
        Files.write(lock, new byte[0]);
        assertThrows(IllegalStateException.class, () -> new FileEpochStore(dir).load());
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(MockEdgeServer.Conn::parkUntilClosed);
             ConfigdEdgeClient client = ConfigdEdgeClient.open(verifyingConfig(server.port(), leader, dir))) {
            assertThrows(IllegalStateException.class, () -> fullChainWatch(client), "torn epoch.lock: fail closed");
        }
        Files.write(lock, epochLockBytes(5L));
        Restart restored = restartAndServe(dir, leader, d1, d6);
        assertEquals(List.of("newest"), values(restored.events), "restored floor: replay dropped, tail delivered");

        // Arm C: a torn cursor. It forces a re-bootstrap that asks for a signed base; the hostile edge offers the
        // replayed delta instead, which can never stand in for the base.
        Files.write(cursorFile(dir, "fc"), new byte[0]);
        Restart bothLost = restartAndServe(dir, leader, d2);
        assertTrue(bothLost.create.withInitialSnapshot(), "an unreadable cursor re-bootstraps (W8-4a rule 9)");
        assertTrue(bothLost.create.signedBase() && bothLost.create.shardBound());
        assertTrue(bothLost.create.cursor().components().isEmpty());
        assertEquals(0, bothLost.events.size(), "a replayed delta in place of the requested base is refused");
        assertTrue(bothLost.closedByClient, "and the client ends the connection");
        assertInstanceOf(ChainVerificationException.class, bothLost.terminal);

        Files.write(lock, intact); // sanity: the planted bytes are what load() reads
        assertEquals(3L, new FileEpochStore(dir).load());
    }

    /**
     * A present-but-unreadable cursor file is no longer treated as absent: instead of a silent from-now resume
     * (W3-4, which would skip every change since the last durable save), the persisted watch re-bootstraps with
     * WITH_INITIAL_SNAPSHOT.
     */
    @Test
    void corruptCursorFileForcesARebootstrapInsteadOfASilentFromNow(@TempDir Path dir) throws Exception {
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
            await("cursor (0,2) persisted", () -> persistedS(dir, "w") == 2L);
        }

        // Control arm: intact cursor file => resume at (0,2), no snapshot requested.
        EdgeFrame.WatchCreate resumed = watchCreateAfterRestart(dir);
        assertEquals(2L, componentS(resumed.cursor(), 0), "control: resumes from the persisted cursor");
        assertFalse(resumed.withInitialSnapshot());

        // The zero-length target an un-fsynced rename could leave behind.
        Path file = cursorFile(dir, "w");
        assertTrue(Files.exists(file));
        Files.write(file, new byte[0]);
        EdgeFrame.WatchCreate afterCrash = watchCreateAfterRestart(dir);
        assertTrue(afterCrash.cursor().components().isEmpty(), "the unreadable cursor is dropped");
        assertTrue(afterCrash.withInitialSnapshot(), "and the lost history is re-hydrated: no silent gap");
    }

    /**
     * In full_chain_verify mode an untrusted edge can no longer push an UNSOLICITED, unsigned WATCH_SNAPSHOT_*
     * carrying a forged value: the snapshot has no base attestation (W8-4b), so the watch ends with zero events.
     */
    @Test
    void fullChainWatchRejectsUnsolicitedUnsignedSnapshotFromUntrustedEdge(@TempDir Path dir) throws Exception {
        KeyPair leader = StreamFixtures.ed25519();
        CountDownLatch closed = new CountDownLatch(1);
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            EdgeFrame.WatchCreate create = (EdgeFrame.WatchCreate) conn.readFrame();
            if (create.withInitialSnapshot()) {
                throw new IllegalStateException("the client asked for a snapshot; the PoC needs it unsolicited");
            }
            long wid = create.watchId();
            w(conn, new EdgeFrame.WatchCreated(wid, List.of(new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL))));
            w(conn, StreamFixtures.coverage(leader, wid, 0));
            for (EdgeFrame f : StreamFixtures.watchSnapshotFrames(wid, 0, 99, StreamFixtures.entries(KEY, "forged"),
                    64)) {
                w(conn, f);
            }
            conn.parkUntilClosed();
            closed.countDown();
        }); ConfigdEdgeClient client = ConfigdEdgeClient.open(verifyingConfig(server.port(), leader, dir))) {
            Watch watch = fullChainWatch(client);
            List<WatchEvent> got = collect(watch);
            ExecutionException ee = assertThrows(ExecutionException.class,
                    () -> watch.terminalFuture().get(15, TimeUnit.SECONDS));
            assertInstanceOf(ChainVerificationException.class, ee.getCause());
            assertTrue(closed.await(15, TimeUnit.SECONDS), "the client ends the connection");
            assertEquals(0, got.size(), "no unsigned value reaches a full_chain_verify watch");
            assertEquals(1, server.connectionCount(), "a verification failure is terminal: no reconnect");
        }
    }

    // ---------------------------------------------------------------------------------------------------

    private record Restart(EdgeFrame.WatchCreate create, List<WatchEvent> events, boolean closedByClient,
                           Throwable terminal) {
    }

    /**
     * Restarts the persisted full_chain_verify watch against a hostile edge that answers WATCH_CREATED (TAIL) and
     * then sends {@code frames}, one NOTIFY each. Waits until the last frame's value arrives, or the client
     * closes, or 10 s pass.
     */
    private static Restart restartAndServe(Path dir, KeyPair leader, CommitNotification... frames) throws Exception {
        CountDownLatch closed = new CountDownLatch(1);
        AtomicReference<EdgeFrame.WatchCreate> created = new AtomicReference<>();
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            EdgeFrame.WatchCreate create = (EdgeFrame.WatchCreate) conn.readFrame();
            created.set(create);
            w(conn, new EdgeFrame.WatchCreated(create.watchId(),
                    List.of(new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL))));
            w(conn, StreamFixtures.coverage(leader, create.watchId(), 0));
            for (CommitNotification n : frames) {
                w(conn, StreamFixtures.notifyOf(n));
            }
            conn.parkUntilClosed();
            closed.countDown();
        }); ConfigdEdgeClient client = ConfigdEdgeClient.open(verifyingConfig(server.port(), leader, dir))) {
            Watch watch = fullChainWatch(client);
            List<WatchEvent> got = collect(watch);
            String last = new String(((io.configd.store.ConfigMutation.Put)
                    frames[frames.length - 1].delta().mutations().get(0)).valueUnsafe(), StandardCharsets.UTF_8);
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (System.nanoTime() < deadline && closed.getCount() > 0
                    && got.stream().noneMatch(e -> value(e).equals(last))) {
                Thread.sleep(5);
            }
            Throwable terminal = null;
            if (closed.getCount() == 0) {
                try {
                    watch.terminalFuture().get(10, TimeUnit.SECONDS);
                } catch (ExecutionException e) {
                    terminal = e.getCause();
                }
            }
            return new Restart(created.get(), List.copyOf(got), closed.getCount() == 0, terminal);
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

    private static Path cursorFile(Path dir, String key) {
        return dir.resolve("cursor-" + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(key.getBytes(StandardCharsets.UTF_8)) + ".dat");
    }

    private static byte[] epochLockBytes(long epoch) {
        ByteBuffer b = ByteBuffer.allocate(12).putLong(epoch);
        CRC32C crc = new CRC32C();
        crc.update(b.array(), 0, 8);
        return b.putInt((int) crc.getValue()).array();
    }

    private static long persistedS(Path dir, String key) {
        return new FileCursorStore(dir).load(key).map(c -> componentS(c, 0)).orElse(-1L);
    }

    private static String value(WatchEvent e) {
        return new String(e.changes().get(0).value(), StandardCharsets.UTF_8);
    }

    private static List<String> values(List<WatchEvent> events) {
        return events.stream().map(ClientPersistenceCrashPocTest::value).toList();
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
