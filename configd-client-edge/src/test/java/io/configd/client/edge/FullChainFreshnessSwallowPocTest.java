package io.configd.client.edge;

import io.configd.client.ConfigdClientConfig;
import io.configd.client.HostileServerLimits;
import io.configd.client.RetryPolicy;
import io.configd.client.StaleStreamException;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import io.configd.distribution.wire.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.KeyPair;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Red-team PoC (RFC 02 W8-4c) from the full_chain_verify adversary position: a relay / TLS terminator WITHOUT
 * the cluster key.
 *
 * <p>The only freshness evidence in {@code full_chain_verify} mode is signed progress; a shard that is not
 * caught up with a verified, nonce-bound progress statement within {@code fullChainMaxStaleness} MUST fail the
 * watch closed with {@link StaleStreamException}. The firing was armed on a scheduler timer so a silent stream
 * is caught - but it terminated the watch only by failing the <em>current connection</em>, whose
 * {@code EdgeConnection.fail} is a no-op once that connection has already delivered a terminal. A relay forces a
 * re-bootstrap (an unsigned, forgeable {@code WATCH_CANCELED(GAP_UNRECOVERABLE)}); during the reconnect backoff
 * the connection reference is that already-terminal connection, so the single post-deadline staleness firing is
 * swallowed while {@code staleFired} latches permanently. The watch then neither fails closed nor ever retries:
 * the relay withholds or freezes the stream forever and the application keeps believing its last state current -
 * exactly the failure W8-4c exists to prevent, defeated from the position the mode defends against.
 *
 * <p>{@link #regression_forcedReBootstrapCannotSwallowTheStalenessTerminal} asserts the fix (the watch fails
 * closed regardless of the reconnect gap). {@link #held_silentStreamFailsClosed} is the control: the firing path
 * is capable of failing - a silent stream with no forced re-bootstrap still fails closed - so the regression is
 * not vacuously green.
 */
@Timeout(120)
class FullChainFreshnessSwallowPocTest {

    private static final String KEY = "/watched";

    @Test
    void regression_forcedReBootstrapCannotSwallowTheStalenessTerminal() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        List<EdgeFrame.WatchCreate> creates = new CopyOnWriteArrayList<>();
        Outcome o = run(key,
                // Huge reconnect backoff: the terminal (already-delivered) old connection stays the
                // WatchSession's connection reference across the staleness deadline - the swallow window.
                new RetryPolicy(Duration.ofMillis(20000), Duration.ofMillis(20000), 20),
                Duration.ofMillis(100),
                (conn, wid, index) -> {
                    if (index == 1) {
                        // A live, authorized from-now watch, then an unsigned forged GAP forces a re-bootstrap.
                        w(conn, created(wid, EdgeFrame.Mode.TAIL));
                        w(conn, StreamFixtures.coverage(key, wid, 0));
                        Thread.sleep(40);
                        w(conn, new EdgeFrame.WatchCanceled(wid, ErrorCode.GAP_UNRECOVERABLE, null, "forged gap"));
                        conn.parkUntilClosed();
                    } else {
                        // The relay accepts the reconnect and keeps it alive (heartbeats) but delivers nothing:
                        // the stream is frozen. A conforming full_chain_verify watch MUST still fail closed.
                        w(conn, created(wid, EdgeFrame.Mode.SNAPSHOT_FIRST));
                        w(conn, StreamFixtures.coverage(key, wid, 0));
                        for (int k = 0; k < 400; k++) {
                            w(conn, new EdgeFrame.Heartbeat(0, System.currentTimeMillis()));
                            Thread.sleep(80);
                        }
                        conn.parkUntilClosed();
                    }
                }, creates);
        assertTrue(o.terminal != null, "the watch must fail closed; the staleness terminal must not be swallowed "
                + "by the reconnect gap (W8-4c)");
        assertInstanceOf(StaleStreamException.class, o.terminal,
                "it fails closed specifically on staleness, not some unrelated terminal");
    }

    @Test
    void held_silentStreamFailsClosed() throws Exception {
        KeyPair key = StreamFixtures.ed25519();
        List<EdgeFrame.WatchCreate> creates = new CopyOnWriteArrayList<>();
        Outcome o = run(key, new RetryPolicy(Duration.ofMillis(5), Duration.ofMillis(50), 3),
                Duration.ofMillis(200),
                (conn, wid, index) -> {
                    // No forced re-bootstrap: just an authorized watch that then goes silent.
                    w(conn, created(wid, EdgeFrame.Mode.TAIL));
                    w(conn, StreamFixtures.coverage(key, wid, 0));
                    conn.parkUntilClosed();
                }, creates);
        assertInstanceOf(StaleStreamException.class, o.terminal,
                "control: a silent stream fails closed, so the firing path can fail (the regression is not vacuous)");
    }

    // --- harness ---------------------------------------------------------------------------------------------

    @FunctionalInterface
    private interface Script {
        void play(MockEdgeServer.Conn conn, long watchId, int index) throws Exception;
    }

    private static final class Outcome {
        Throwable terminal;
    }

    private static Outcome run(KeyPair key, RetryPolicy retry, Duration staleness, Script script,
                               List<EdgeFrame.WatchCreate> creates) throws Exception {
        Outcome out = new Outcome();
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
        }); ConfigdEdgeClient client = ConfigdEdgeClient.open(ConfigdClientConfig.builder()
                .endpoint("127.0.0.1", server.port()).allowPlaintext(true).verifyWith(key.getPublic())
                .retryPolicy(retry).fullChainMaxStaleness(staleness).limits(longIdle()).build())) {
            WatchTarget target = WatchTarget.key(KEY).with(WatchTarget.Flag.FULL_CHAIN_VERIFY);
            Watch watch = client.watch(target, WatchOptions.defaults());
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
            // Window well past the 200 ms deadline but far below the 8 s reconnect: a correct watch fails
            // closed here; a swallowed one never does.
            long deadline = System.nanoTime() + Duration.ofMillis(4000).toNanos();
            while (System.nanoTime() < deadline && !watch.terminalFuture().isDone()) {
                Thread.sleep(10);
            }
            if (watch.terminalFuture().isDone()) {
                try {
                    watch.terminalFuture().get(1, TimeUnit.SECONDS);
                } catch (java.util.concurrent.ExecutionException e) {
                    out.terminal = e.getCause();
                }
            }
        }
        return out;
    }

    private static EdgeFrame.WatchCreated created(long wid, EdgeFrame.Mode mode) {
        return new EdgeFrame.WatchCreated(wid, List.of(new EdgeFrame.ShardMode(0, 0, mode)));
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
