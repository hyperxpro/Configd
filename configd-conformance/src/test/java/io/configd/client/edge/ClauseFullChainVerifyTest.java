package io.configd.client.edge;

import io.configd.client.BadSubscribeException;
import io.configd.client.ChainVerificationException;
import io.configd.client.ConfigdClientConfig;
import io.configd.client.HostileServerLimits;
import io.configd.client.RetryPolicy;
import io.configd.distribution.CommitNotification;
import io.configd.distribution.wire.ChainAttestation;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.ErrorCode;
import io.configd.store.ConfigDelta;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Driver conformance for {@code full_chain_verify} against an untrusted edge that does not hold the cluster key
 * (RFC 02 W8-4a / W8-4b). The edge is a scripted {@link MockEdgeServer}; the driver is the reference client.
 */
@Timeout(120)
class ClauseFullChainVerifyTest {

    private static final String KEY = "/watched";

    private static volatile EdgeFrame.WatchCreate lastCreate;

    @FunctionalInterface
    interface Script {
        void play(MockEdgeServer.Conn conn, long watchId, KeyPair key) throws Exception;
    }

    @Test
    @Tag("clause:W8-4a")
    void everyHostileFrameEndsTheWatchWithZeroEvents() throws Exception {
        Map<String, Script> hostile = new LinkedHashMap<>();
        hostile.put("an unsigned WATCH_EVENT", (c, wid, k) -> {
            tail(k, c, wid);
            w(c, new EdgeFrame.WatchEvent(wid, 0, 1, 1L,
                    List.of(EdgeFrame.WatchChange.put(KEY, "forged".getBytes(StandardCharsets.UTF_8)))));
        });
        hostile.put("a leader-signed delta that names no shard", (c, wid, k) -> {
            tail(k, c, wid);
            w(c, StreamFixtures.notify(1, 100, StreamFixtures.signedPut(k, 0, 1, 1, KEY, "v")));
        });
        hostile.put("an unsolicited, unattested snapshot", (c, wid, k) -> {
            tail(k, c, wid);
            for (EdgeFrame f : StreamFixtures.watchSnapshotFrames(wid, 0, 9, StreamFixtures.entries(KEY, "x"), 64)) {
                w(c, f);
            }
        });
        hostile.put("a delta signed by a key that is not the cluster's", (c, wid, k) -> {
            tail(k, c, wid);
            w(c, StreamFixtures.notifyOf(StreamFixtures.shardPut(StreamFixtures.ed25519(), 0, 0, 1, 1, KEY, "v")));
        });
        hostile.put("another shard's delta relabelled through the hint", (c, wid, k) -> {
            w(c, new EdgeFrame.WatchCreated(wid, List.of(new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL),
                    new EdgeFrame.ShardMode(1, 0, EdgeFrame.Mode.TAIL))));
            w(c, FullChainServerFrames.coverage(k, wid, 0, 1));
            ConfigDelta d = StreamFixtures.shardPut(k, 1, 0, 1, 1, KEY, "v").delta();
            w(c, StreamFixtures.notifyOf(new CommitNotification(1, 100L, new ConfigDelta(d.fromVersion(),
                    d.toVersion(), d.mutations(), d.signature(), d.epoch(), ChainAttestation.shardHintNonce(0)))));
        });
        hostile.put("an inflated unsigned seq", (c, wid, k) -> {
            tail(k, c, wid);
            CommitNotification g = StreamFixtures.shardPut(k, 0, 0, 1, 1, KEY, "v");
            w(c, StreamFixtures.notifyOf(new CommitNotification(9, g.commitTimestampMillis(), g.delta())));
        });
        hostile.put("a skipped position after a genuine delta", (c, wid, k) -> {
            tail(k, c, wid);
            w(c, StreamFixtures.notifyOf(StreamFixtures.shardPut(k, 0, 0, 1, 1, "/elsewhere", "v")));
            w(c, StreamFixtures.notifyOf(StreamFixtures.shardPut(k, 0, 2, 3, 3, KEY, "v")));
        });
        for (Map.Entry<String, Script> e : hostile.entrySet()) {
            Result r = run(e.getValue(), false, null);
            assertTrue(r.closedByClient, e.getKey() + ": the driver ends the connection");
            assertInstanceOf(ChainVerificationException.class, r.terminal, e.getKey());
            assertEquals(0, r.events.size(), e.getKey() + ": zero events");
            assertEquals(1, r.connections, e.getKey() + ": terminal, never retried");
        }
    }

    @Test
    @Tag("clause:W8-4a")
    @Tag("clause:W6-1")
    void aRedeliveryIsDroppedBeforeVerificationAndNeverEndsTheWatch() throws Exception {
        Result r = run((c, wid, k) -> {
            tail(k, c, wid);
            CommitNotification d1 = StreamFixtures.shardPut(k, 0, 0, 1, 1, KEY, "one");
            CommitNotification d2 = StreamFixtures.shardPut(k, 0, 1, 2, 2, KEY, "two");
            w(c, StreamFixtures.notifyOf(d1, d2));
            ConfigDelta garbled = new ConfigDelta(0, 1, d1.delta().mutations(), new byte[64], 1,
                    ChainAttestation.shardHintNonce(0));
            w(c, StreamFixtures.notifyOf(d1, new CommitNotification(1, 100L, garbled), d2)); // redelivery
            w(c, StreamFixtures.notifyOf(StreamFixtures.shardPut(k, 0, 2, 3, 3, KEY, "three")));
        }, false, "three");
        assertFalse(r.closedByClient);
        assertEquals(List.of("one", "two", "three"), r.values());
    }

    @Test
    @Tag("clause:W8-4b")
    void anAttestedBaseIsAppliedAndAForgedOneEndsTheWatch() throws Exception {
        Result good = run((c, wid, k) -> {
            w(c, new EdgeFrame.WatchCreated(wid, List.of(new EdgeFrame.ShardMode(0, 4,
                    EdgeFrame.Mode.SNAPSHOT_FIRST))));
            w(c, FullChainServerFrames.coverage(k, wid, 0));
            for (EdgeFrame f : StreamFixtures.attestedWatchSnapshotFrames(k, wid, 0, 4, 4,
                    StreamFixtures.entries(KEY, "base", "/other", "x"), 32)) {
                w(c, f);
            }
            w(c, StreamFixtures.notifyOf(StreamFixtures.shardPut(k, 0, 4, 5, 5, KEY, "tail")));
        }, true, "tail");
        assertTrue(good.create.withInitialSnapshot() && good.create.signedBase() && good.create.shardBound());
        assertEquals(List.of("base", "tail"), good.values());

        Result forged = run((c, wid, k) -> {
            w(c, new EdgeFrame.WatchCreated(wid, List.of(new EdgeFrame.ShardMode(0, 4,
                    EdgeFrame.Mode.SNAPSHOT_FIRST))));
            w(c, FullChainServerFrames.coverage(k, wid, 0));
            for (EdgeFrame f : StreamFixtures.attestedWatchSnapshotFrames(StreamFixtures.ed25519(), wid, 0, 4, 4,
                    StreamFixtures.entries(KEY, "forged"), 32)) {
                w(c, f);
            }
        }, true, null);
        assertTrue(forged.closedByClient);
        assertInstanceOf(ChainVerificationException.class, forged.terminal);
        assertEquals(0, forged.events.size());
    }

    @Test
    @Tag("clause:W8-4b")
    @Tag("clause:W5-4a")
    void aServerThatPredatesSignedBaseRejectsTheBitAndTheWatchFailsLoudly() throws Exception {
        Result r = run((c, wid, k) -> {
            // The pre-W8-4b server's real validator and shipped mask (0x07) decide; a null would mean "served".
            String reject = io.configd.distribution.fanout.PreW84bServer.reject(lastCreate);
            if (reject == null) {
                throw new AssertionError("an old server would have served " + lastCreate);
            }
            w(c, new EdgeFrame.WatchCanceled(wid, ErrorCode.BAD_SUBSCRIBE, null, reject));
        }, true, null);
        assertTrue((r.create.flags() & EdgeFrame.WATCH_FLAG_SIGNED_BASE) != 0);
        assertTrue((r.create.flags() & ~0x07) != 0, "a bit an old server does not know");
        assertInstanceOf(BadSubscribeException.class, r.terminal);
        assertEquals(0, r.events.size());
        assertEquals(1, r.connections, "BAD_SUBSCRIBE is terminal: the watch never runs unprotected");
    }

    // ---------------------------------------------------------------------------------------------------

    private record Result(EdgeFrame.WatchCreate create, List<WatchEvent> events, boolean closedByClient,
                          Throwable terminal, int connections) {
        List<String> values() {
            return events.stream().flatMap(e -> e.changes().stream())
                    .map(c -> new String(c.value(), StandardCharsets.UTF_8)).toList();
        }
    }

    private static Result run(Script script, boolean initialSnapshot, String until) throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        CountDownLatch closed = new CountDownLatch(1);
        EdgeFrame.WatchCreate[] create = new EdgeFrame.WatchCreate[1];
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            EdgeFrame.WatchCreate c = (EdgeFrame.WatchCreate) conn.readFrame();
            create[0] = c;
            lastCreate = c;
            script.play(conn, c.watchId(), key);
            conn.parkUntilClosed();
            closed.countDown();
        }); ConfigdEdgeClient client = ConfigdEdgeClient.open(ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", server.port()).allowPlaintext(true).verifyWith(key.getPublic())
                .retryPolicy(new RetryPolicy(Duration.ofMillis(5), Duration.ofMillis(50), 1))
                .limits(longIdle()).build())) {
            WatchTarget target = WatchTarget.key(KEY).with(WatchTarget.Flag.FULL_CHAIN_VERIFY);
            if (initialSnapshot) {
                target = target.with(WatchTarget.Flag.WITH_INITIAL_SNAPSHOT);
            }
            Watch watch = client.watch(target, WatchOptions.defaults());
            List<WatchEvent> got = collect(watch);
            long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
            while (System.nanoTime() < deadline && closed.getCount() > 0 && (until == null
                    || got.stream().flatMap(e -> e.changes().stream())
                    .noneMatch(c -> until.equals(new String(c.value(), StandardCharsets.UTF_8))))) {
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
            return new Result(create[0], List.copyOf(got), closed.getCount() == 0, terminal,
                    server.connectionCount());
        }
    }

    private static void tail(KeyPair k, MockEdgeServer.Conn conn, long wid) throws Exception {
        w(conn, new EdgeFrame.WatchCreated(wid, List.of(new EdgeFrame.ShardMode(0, 0, EdgeFrame.Mode.TAIL))));
        w(conn, FullChainServerFrames.coverage(k, wid, 0));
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
