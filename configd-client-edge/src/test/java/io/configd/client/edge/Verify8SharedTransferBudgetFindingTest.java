package io.configd.client.edge;

import io.configd.client.HostileServerLimits;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.edge.session.SignedChainVerifier;
import io.configd.client.edge.session.WatchMultiplexHandler;
import io.configd.client.edge.session.WatchSession;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 8, finding V8-6 (LOW, CONFIRMED): on a shared connection the client bounds the bytes of in-flight
 * catch-up transfers per watch, not per connection, so a connection holds up to its watch count times the cap.
 *
 * <p><b>Clause.</b> RFC 02 W5-10: "A driver MUST bound the bytes it holds for <b>all</b> of one connection's in-flight
 * transfers together, not only per transfer, since one connection may run a transfer per covered shard; the reference
 * driver holds them to its per-snapshot cap and treats a breach like the per-snapshot cap (a protocol violation that
 * ends the watch)."
 *
 * <p><b>Scenario.</b> {@code maxSnapshotTotalBytes} is 1000. Two from-now watches share one connection and both ask
 * for their initial state. The server sends each a {@code WATCH_SNAPSHOT_BEGIN} and a 600-byte chunk of its base (round
 * 7 makes every shared watch re-fetch its bases on every reconnect, so such concurrent transfers are routine).
 * {@code WatchSession} calls {@code SnapshotReassembler.requireConnectionBudget(catchUp.values(), ...)} over its own
 * reassemblers only, so each watch sees 600 bytes in flight and the connection holds 1200 without complaint.
 *
 * <p><b>Consequence.</b> The connection-wide memory bound the clause requires is the per-snapshot cap times the number
 * of watches on the connection (up to the server's 1024-watch cap): with the default 512 MiB cap, a client's heap is
 * not protected by it on a shared connection. Fix direction: account in-flight transfer bytes on the connection (the
 * {@code WatchMultiplexHandler}, or the {@code EdgeConnection}) rather than in each watch.
 */
@Tag("verify8-finding")
@Timeout(60)
class Verify8SharedTransferBudgetFindingTest {

    @Test
    void twoSharedWatchesTransfersAreBoundedTogether() throws Exception {
        HostileServerLimits limits = new HostileServerLimits(EdgeFrameCodec.MAX_EDGE_FRAME_SIZE, 2_000, 2_000,
                600_000, 1_000, 65_536);
        try (Loopback loop = new Loopback()) {
            WatchMultiplexHandler mux = new WatchMultiplexHandler();
            Loopback.Link link = loop.open(mux::onTerminal);
            mux.bindConnection(link.conn);
            WatchSession a = new WatchSession(WatchTarget.prefix("/a/").with(WatchTarget.Flag.WITH_INITIAL_SNAPSHOT),
                    SignedChainVerifier.trustUnverified(), limits, new InMemoryCursorStore(), null, Optional.empty());
            WatchSession b = new WatchSession(WatchTarget.prefix("/b/").with(WatchTarget.Flag.WITH_INITIAL_SNAPSHOT),
                    SignedChainVerifier.trustUnverified(), limits, new InMemoryCursorStore(), null, Optional.empty());
            mux.add(a);
            mux.add(b);
            long ida = link.next(EdgeFrame.WatchCreate.class).watchId();
            long idb = link.next(EdgeFrame.WatchCreate.class).watchId();
            for (long id : new long[]{ida, idb}) {
                mux.onFrame(new EdgeFrame.WatchCreated(id, List.of(new EdgeFrame.ShardMode(0, 5L,
                        EdgeFrame.Mode.SNAPSHOT_FIRST))));
                mux.onFrame(new EdgeFrame.WatchSnapshotBegin(id, 0, 5L, 2, 700L));
                mux.onFrame(new EdgeFrame.WatchSnapshotChunk(id, 0, 0, new byte[600]));
            }
            boolean refused = link.ended != null || a.watchTerminal().isCompletedExceptionally()
                    || b.watchTerminal().isCompletedExceptionally();
            assertTrue(refused, "two transfers holding 1200 bytes together on one connection were accepted under a "
                    + "connection-wide cap of " + limits.maxSnapshotTotalBytes() + " bytes (W5-10): the budget is "
                    + "counted per watch");
        }
    }
}
