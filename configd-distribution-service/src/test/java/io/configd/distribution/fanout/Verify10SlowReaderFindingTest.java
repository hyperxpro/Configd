package io.configd.distribution.fanout;

import io.configd.distribution.wire.EdgeFrame;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Verification round 10, finding V10-1 (RFC 02 W8-6, the W8-6 stall detector of round 9): the stall detector counts
 * frames, not bytes, so a client that reads steadily but slowly is quarantined while a large base is on its way.
 *
 * <p>{@code FanOutConnectionDriver.checkStalledReader} reports one distress event per {@code queueWarnWindowMs} (10 s)
 * in which the transport accepted no frame while it was offered one, and its Javadoc promises that "a client that reads
 * at all, however slowly, never trips it". The reference transports bound their queue in frames that are written and
 * not yet flushed ({@code NettyFanOutServer.offer}), and a base goes out in {@code snapshotChunkBytes} chunks, 1 MiB in
 * the production config ({@code FanOutConfig.defaults()}, which {@code ConfigdServer} uses). Once the socket buffers
 * are full, a slot frees only when the client has read a whole chunk, so a client on a link under about 100 KB/s
 * (1 MiB per 10 s) frees none for a whole window, every window, while it reads without pause, and the session keeps
 * offering frames into the full queue (here the bookmarks the watch is owed every {@code heartbeatMs} behind its queued
 * base; with a base larger than the queue, the base's own chunks). Observed on {@code e46149b}: quarantined at 49.4 s,
 * having read 3 of the 48 chunks, at 80 KB/s. Three such windows
 * (30 s) are {@code demoteLimit} and the identity is quarantined; its re-admission after the cooldown re-sends the base
 * from the start, so it is quarantined again, and after three quarantines in an hour it is UNHEALTHY for an hour. The
 * client never bootstraps. Before round 9 the same client was sent the base at its own pace (a refused chunk is
 * would-block, not a demotion) and finished it.
 *
 * <p>The control is the same client, the same link and the same bytes, chunked at 64 KiB: it finishes. The only
 * variable is the frame size, which the client does not choose.
 */
@Tag("verify10-finding")
class Verify10SlowReaderFindingTest {

    /** 80 KB/s: a 640 kbit/s link, a constrained but honest edge site. */
    private static final long LINK_BYTES_PER_SECOND = 80_000L;

    /** 48 MiB of data, in 96 keys of 512 KiB. */
    private static final int KEYS = 96;
    private static final int VALUE_BYTES = 512 * 1024;

    private static Verify10Conn conn(int chunkBytes) {
        FanOutConfig d = FanOutConfig.defaults();
        FanOutConfig cfg = new FanOutConfig(d.queueFrames(), d.queueWarnPct(), d.batchMaxNotifications(),
                d.batchMaxBytes(), d.ackLagDemoteSeqs(), d.heartbeatMs(), d.idlePollMs(), chunkBytes, false, Set.of(),
                false, d.catchUpAckDeadlineMs());
        Verify10Conn c = new Verify10Conn(1, cfg, SlowConsumerPolicyConfig.defaults());
        c.seedStore(0, KEYS, VALUE_BYTES, 5_000L);
        c.bytesPerSecond = LINK_BYTES_PER_SECOND;
        c.create(1L, "/a/", true);
        return c;
    }

    /** Runs until the base has been read or the connection is torn down; at most {@code maxMs}. */
    private static void run(Verify10Conn c, long maxMs) {
        for (long t = 0; t < maxMs && c.teardowns.isEmpty() && c.basesRead(1L) == 0; t += 50) {
            c.sweep(50);
        }
    }

    @Test
    void aSteadyReaderOnASlowLinkIsQuarantinedMidBase() {
        Verify10Conn c = conn(FanOutConfig.defaults().snapshotChunkBytes()); // 1 MiB, the production chunk
        run(c, 1_200_000L); // 48 MiB at 80 KB/s takes ~630 s; 20 min is ample
        assertEquals(List.of(), c.teardowns, "a client reading its base steadily at " + LINK_BYTES_PER_SECOND
                + " B/s was torn down after " + (c.clock.now() - 1_000L) + " ms, having read "
                + c.read.stream().filter(f -> f instanceof EdgeFrame.WatchSnapshotChunk).count() + " chunks of "
                + c.count(f -> f instanceof EdgeFrame.WatchSnapshotChunk) + " sent: " + c.teardownMessages);
        assertEquals(1L, c.basesRead(1L), "the base completed");
    }

    /** Control: the same bytes over the same link in 64 KiB frames complete. */
    @Test
    void theSameReaderWithSmallFramesCompletesItsBase() {
        Verify10Conn c = conn(64 * 1024);
        run(c, 1_200_000L);
        assertEquals(List.of(), c.teardowns, c.teardownMessages.toString());
        assertEquals(1L, c.basesRead(1L), "the base completed");
    }
}
