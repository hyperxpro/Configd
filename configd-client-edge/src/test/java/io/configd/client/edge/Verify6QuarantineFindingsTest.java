package io.configd.client.edge;

import io.configd.client.ConfigdClientConfig;
import io.configd.client.HostileServerLimits;
import io.configd.client.RetryPolicy;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.ErrorCode;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 6, property 4: the end of the slow-consumer ladder. Fails on purpose against b3cb9f1.
 */
@Tag("verify6-finding")
@Timeout(60)
class Verify6QuarantineFindingsTest {

    /**
     * RFC 07 E3-1 code 8 ("session ended; recoverable after cooldown ... back off with your own bounded backoff ... then
     * reconnect + re-bootstrap"), E7-1 (QUARANTINED is "Retry (transient / backoff)"), RFC 06 F10-4: a consumer that was
     * slow long enough to be quarantined is refused QUARANTINED on every reconnect until the identity's cooldown ends
     * (default 60 s; UNHEALTHY 1 h). EdgeSession counts each refusal as a rapid failure and gives up for good after
     * retryPolicy.maxAttempts of them, whatever the cooldown: with the default policy (10 attempts, 200 ms doubling to
     * 30 s, full jitter, mean total wait about 55 s) a default 60 s quarantine usually outlasts the client, and an
     * UNHEALTHY one always does. Here the server's cooldown outlasts six refusals and the client's budget is five.
     */
    @Test
    void aSubscriptionRecoversOnceAQuarantineCooldownEnds() throws Exception {
        int refusals = 6;
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            conn.readFrame();
            if (conn.index <= refusals) {
                conn.send(new EdgeFrame.ErrorClose(ErrorCode.QUARANTINED,
                        "subscribe refused: identity is QUARANTINED; cooldown remaining 42 ms"));
                return;
            }
            conn.send(new EdgeFrame.SubscribeOk(0, EdgeFrame.Mode.TAIL));
            conn.parkUntilClosed();
        })) {
            HostileServerLimits d = HostileServerLimits.defaults();
            ConfigdClientConfig config = ConfigdClientConfig.builder()
                    .endpoint("127.0.0.1", server.port())
                    .allowPlaintext(true)
                    .trustUnverified()
                    .retryPolicy(new RetryPolicy(Duration.ofMillis(5), Duration.ofMillis(40), 5))
                    .limits(new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(), d.handshakeTimeoutMs(),
                            30_000, d.maxSnapshotTotalBytes(), d.maxSnapshotChunks()))
                    .build();
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config)) {
                Subscription sub = client.subscribeFullStore(SubscribeOptions.defaults());
                Throwable why = null;
                try {
                    sub.awaitHydrated(Duration.ofSeconds(20));
                } catch (Exception e) {
                    why = e;
                }
                assertTrue(why == null, "after " + refusals + " QUARANTINED refusals (" + server.connectionCount()
                        + " connections) the client gave up for good instead of reconnecting once the cooldown "
                        + "ended: " + why + "; terminal: " + client.terminalFuture());
            }
        }
    }
}
