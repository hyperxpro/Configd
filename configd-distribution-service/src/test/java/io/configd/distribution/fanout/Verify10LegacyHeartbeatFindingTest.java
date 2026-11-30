package io.configd.distribution.fanout;

import io.configd.distribution.wire.EdgeFrame;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Verification round 10, finding V10-2 (RFC 02 W8-6, RFC 06 legacy SUBSCRIBE; pre-existing, not a round-9 change): on
 * the legacy whole-store SUBSCRIBE an edge node hydrates with ({@code EdgeStreamClient}), a refused HEARTBEAT closes
 * the session, and the outbound queue is full by construction when a snapshot ends, so an edge node that reads its
 * snapshot slower than about four frames a second is cut off a few seconds after the server has queued the last chunk.
 *
 * <p>{@code FanOutSessionCore.maybeHeartbeat} sends the idle heartbeat through {@code emit}, which reads a refused offer
 * of any frame but a NOTIFY as "the transport is gone" and marks the session CLOSED ({@code transport_gone});
 * {@code FanOutConnectionDriver.runSessionLoop} then tears the connection down. The catch-up before it is paced on
 * refusals (BootstrapSnapshotBackpressureTest: a refused chunk is would-block), so the queue holds the snapshot's tail
 * when the END goes in, and from then on the session offers one HEARTBEAT every {@code heartbeatMs} (250 ms) into it. A
 * client that frees fewer than four slots a second, which with the production 1 MiB chunks is any link under about
 * 4 MiB/s, has a heartbeat refused within seconds and loses the rest of the snapshot with the connection. It reconnects
 * at cursor 0 and is sent the whole snapshot again, so it never hydrates a store larger than what fits through its link
 * in those seconds. The watch path does not do this: a refused bookmark waits for the next sweep (V8-7), and an idle
 * shard's heartbeat on a watch connection is never refused ({@code onIdleProgress}).
 *
 * <p>Observed on {@code e46149b}, a 48 MiB store over a 16 Mbit/s link (the whole snapshot needs ~25 s): the session
 * closed 6.85 s in, the client having read 13 of the 49 chunks the server had queued, behind 26 heartbeats. The
 * control is the same edge node on a link fast enough to keep up with four frames a second; it hydrates.
 */
@Tag("verify10-finding")
class Verify10LegacyHeartbeatFindingTest {

    /** 48 MiB of data, in 96 keys of 512 KiB: 48 snapshot chunks of 1 MiB, within the 64-frame queue. */
    private static Verify10Conn hydrating(long linkBytesPerSecond) {
        Verify10Conn c = new Verify10Conn(1, FanOutConfig.defaults(), SlowConsumerPolicyConfig.defaults());
        c.seedStore(0, 96, 512 * 1024, 5_000L);
        c.bytesPerSecond = linkBytesPerSecond;
        c.subscribeLegacy();
        return c;
    }

    /** Sweeps every 50 ms until the client has read the snapshot's END or the session closed; at most {@code maxMs}. */
    private static long run(Verify10Conn c, long maxMs) {
        long start = c.clock.now();
        while (c.clock.now() - start < maxMs
                && c.driver.session().state() != FanOutSessionCore.SessionState.CLOSED
                && c.read.stream().noneMatch(f -> f instanceof EdgeFrame.SnapshotEnd)) {
            c.sweep(50);
        }
        return c.clock.now() - start;
    }

    @Test
    void anEdgeNodeOnA16MbitLinkHydratesA48MiBStore() {
        Verify10Conn c = hydrating(2_000_000L); // 16 Mbit/s: the 48 MiB take ~25 s
        long ms = run(c, 120_000L);
        long chunksRead = c.read.stream().filter(f -> f instanceof EdgeFrame.SnapshotChunk).count();
        long chunksSent = c.offered.stream().filter(f -> f instanceof EdgeFrame.SnapshotChunk).count();
        assertNotEquals(FanOutSessionCore.SessionState.CLOSED, c.driver.session().state(), "the session closed "
                + ms + " ms in, the client having read " + chunksRead + " of the " + chunksSent + " chunks the server "
                + "had queued, behind " + c.offered.stream().filter(f -> f instanceof EdgeFrame.Heartbeat).count()
                + " heartbeats (a refused HEARTBEAT reads as transport-gone)");
        assertEquals(1L, c.read.stream().filter(f -> f instanceof EdgeFrame.SnapshotEnd).count(), "hydrated");
    }

    /** Control: a link that frees more than four slots a second keeps up with the heartbeats and hydrates. */
    @Test
    void anEdgeNodeOnAFastLinkHydrates() {
        Verify10Conn c = hydrating(16_000_000L); // 128 Mbit/s
        run(c, 120_000L);
        assertNotEquals(FanOutSessionCore.SessionState.CLOSED, c.driver.session().state());
        assertEquals(1L, c.read.stream().filter(f -> f instanceof EdgeFrame.SnapshotEnd).count(), "hydrated");
        assertEquals(List.of(), c.teardowns);
    }
}
