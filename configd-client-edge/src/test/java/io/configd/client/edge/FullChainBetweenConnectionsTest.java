package io.configd.client.edge;

import io.configd.client.ChainVerificationException;
import io.configd.client.ConfigdClientConfig;
import io.configd.client.HostileServerLimits;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.InMemoryEpochStore;
import io.configd.client.RetryPolicy;
import io.configd.client.StaleStreamException;
import io.configd.client.edge.session.SignedChainVerifier;
import io.configd.client.edge.session.WatchSession;
import io.configd.distribution.wire.ChainAttestation;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.WatchCursor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.KeyPair;
import java.security.Signature;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Round-3 rule-by-state checks for a full_chain_verify watch in the states <em>between</em> connections.
 *
 * <ul>
 *   <li>W8-4a rule 4 before {@code onConnected}: {@code EdgeConnection.connect()} starts the reader thread before
 *       {@code doAuthenticate} calls {@code onConnected}. A frame read in that window reaches the watch while its
 *       connection reference is {@code null} (first connection) or the previous, already-terminal connection
 *       (reconnect). Routing the terminal through {@code connection.fail} drops it there.</li>
 *   <li>W8-4c across repeated reconnects: a relay that keeps each connection up past the 1 s stability window
 *       resets the reconnect budget on every connection, so the budget never ends the watch. The staleness bound,
 *       measured from the last fresh point, must still end it. The test gates on what the server sends, not on how
 *       many reconnects fit into a wall-clock window.</li>
 * </ul>
 */
@Timeout(120)
class FullChainBetweenConnectionsTest {

    private static final String KEY = "/watched";

    @Test
    void regression_aRule4ViolationBeforeOnConnectedIsStillTerminal() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        WatchSession ws = new WatchSession(WatchTarget.key(KEY).with(WatchTarget.Flag.FULL_CHAIN_VERIFY),
                SignedChainVerifier.verifying(key.getPublic(), new InMemoryEpochStore()),
                HostileServerLimits.defaults(), new InMemoryCursorStore(), null, Optional.empty());
        // The reader is live but onConnected has not run: no connection reference yet.
        ws.onFrame(new EdgeFrame.WatchEvent(1L, 0, 1L, 1L, List.of(EdgeFrame.WatchChange.put(KEY, new byte[]{1}))));
        ExecutionException ee = assertThrows(ExecutionException.class,
                () -> ws.watchTerminal().get(1, TimeUnit.SECONDS),
                "an unsigned WATCH_EVENT on a full_chain_verify watch is terminal (W8-4a rule 4), whatever the "
                        + "connection reference is");
        assertInstanceOf(ChainVerificationException.class, ee.getCause());
    }

    /**
     * The serving node keeps the watch fresh (signed coverage and progress) on its first {@code FRESH_CONNECTIONS}
     * connections, each held past the 1 s stability window and then dropped, so every one of them resets the
     * reconnect budget (maxAttempts 1: without the reset the second drop would end the watch with an
     * {@code UnavailableException}). Then it withholds progress on every later connection. Whatever the load, the
     * number of connections is the server's to decide, not a race against maxStaleness: the watch must end
     * {@link StaleStreamException}, and never before maxStaleness has passed since the last fresh point.
     */
    @Test
    void held_stalenessEndsTheWatchEvenWhenEveryReconnectResetsTheBudget() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        List<EdgeFrame.WatchCreate> creates = new CopyOnWriteArrayList<>();
        AtomicLong lastFreshMillis = new AtomicLong();
        long staleMs = 3_500;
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
            long wid = create.watchId();
            boolean fresh = conn.index <= FRESH_CONNECTIONS;
            w(conn, new EdgeFrame.WatchCreated(wid, List.of(new EdgeFrame.ShardMode(0, 5, EdgeFrame.Mode.TAIL))));
            w(conn, coverage(key, wid));
            for (int k = 0; k < 6; k++) {
                long now = System.currentTimeMillis();
                w(conn, new EdgeFrame.Heartbeat(5, now));
                if (fresh) {
                    w(conn, progress(key, wid, 5, now + k));
                    lastFreshMillis.set(now + k);
                }
                Thread.sleep(200);
            }
        }); ConfigdEdgeClient client = ConfigdEdgeClient.open(ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", server.port()).allowPlaintext(true).verifyWith(key.getPublic())
                .retryPolicy(new RetryPolicy(Duration.ofMillis(5), Duration.ofMillis(20), 1))
                .fullChainMaxStaleness(Duration.ofMillis(staleMs)).limits(longIdle()).build())) {
            Watch watch = client.watch(WatchTarget.key(KEY).with(WatchTarget.Flag.FULL_CHAIN_VERIFY),
                    WatchOptions.defaults());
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
            ExecutionException ee = assertThrows(ExecutionException.class,
                    () -> watch.terminalFuture().get(90, TimeUnit.SECONDS));
            long endedAt = System.currentTimeMillis();
            assertInstanceOf(StaleStreamException.class, ee.getCause(),
                    "the staleness bound, not the reconnect budget, ends it: " + ee.getCause());
            assertTrue(creates.size() >= FRESH_CONNECTIONS, "every stable connection reset the budget "
                    + "(maxAttempts 1): " + creates.size() + " connections");
            assertTrue(endedAt >= lastFreshMillis.get() + staleMs - CLOCK_TOLERANCE_MS,
                    "never before maxStaleness since the last fresh point: ended " + (endedAt - lastFreshMillis.get())
                            + " ms after it");
        }
    }

    private static final int FRESH_CONNECTIONS = 3;
    /** The client and the mock read the same host clock; this covers the millisecond truncations only. */
    private static final long CLOCK_TOLERANCE_MS = 50;

    private static EdgeFrame.WatchSnapshotChunk coverage(KeyPair key, long watchId) throws Exception {
        int[] gids = {0};
        byte[] sig = sign(key, ChainAttestation.SignedCoverage.signingPayload(WatchCursor.INITIAL_TOPOLOGY_EPOCH,
                gids, watchId));
        return new EdgeFrame.WatchSnapshotChunk(watchId, ChainAttestation.COVERAGE_CHUNK_GID,
                ChainAttestation.COVERAGE_CHUNK_INDEX, new ChainAttestation.SignedCoverage(gids, sig).encodeValue());
    }

    private static EdgeFrame.WatchSnapshotChunk progress(KeyPair key, long watchId, long latestSeq, long serverNow)
            throws Exception {
        byte[] sig = sign(key, ChainAttestation.SignedProgress.signingPayload(0, WatchCursor.INITIAL_TOPOLOGY_EPOCH,
                latestSeq, latestSeq, serverNow, watchId));
        return new EdgeFrame.WatchSnapshotChunk(watchId, 0, ChainAttestation.PROGRESS_CHUNK_INDEX,
                new ChainAttestation.SignedProgress(latestSeq, latestSeq, serverNow, sig).encodeValue());
    }

    private static byte[] sign(KeyPair key, byte[] payload) throws Exception {
        Signature s = Signature.getInstance("Ed25519");
        s.initSign(key.getPrivate());
        s.update(payload);
        return s.sign();
    }

    private static void w(MockEdgeServer.Conn conn, EdgeFrame frame) throws Exception {
        conn.send(frame, EdgeFrameCodec.EDGE_WIRE_VERSION_V2);
    }

    private static HostileServerLimits longIdle() {
        HostileServerLimits d = HostileServerLimits.defaults();
        return new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks());
    }
}
