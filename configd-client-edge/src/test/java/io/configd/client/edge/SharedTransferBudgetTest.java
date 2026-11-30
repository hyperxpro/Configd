package io.configd.client.edge;

import io.configd.client.ForbiddenException;
import io.configd.client.HostileServerLimits;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.UnavailableException;
import io.configd.client.edge.session.SignedChainVerifier;
import io.configd.client.edge.session.WatchMultiplexHandler;
import io.configd.client.edge.session.WatchSession;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeFrameCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Flow;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RFC 02 W5-10: on a shared connection the bytes of every watch's in-flight transfers are bounded together
 * ({@code Verify8SharedTransferBudgetFindingTest}), and a transfer stops holding them once it completes or is
 * abandoned, once its watch is closed or ended, and once the connection fails. Each case: watch A holds bytes of a
 * transfer, then the case's event, then watch B takes a 600-byte chunk under the 1000-byte cap; B is accepted only if
 * A's bytes were given back. A leaked hold would refuse every later transfer on the connection.
 */
@Timeout(60)
class SharedTransferBudgetTest {

    private static final HostileServerLimits LIMITS = new HostileServerLimits(EdgeFrameCodec.MAX_EDGE_FRAME_SIZE,
            2_000, 2_000, 600_000, 1_000, 65_536);
    /** A real base whose body holds about 700 bytes, so A's transfer alone leaves no room for B's 600 bytes. */
    private static final Map<String, String> BIG = Map.of("/a/k", "x".repeat(650));

    /** Two shared watches on one connection, both created and owed a base of shard 0. */
    private static final class Pair implements AutoCloseable {
        final Loopback loop = new Loopback();
        final WatchMultiplexHandler mux = new WatchMultiplexHandler();
        Loopback.Link link;
        final WatchSession a = watch("/a/");
        final WatchSession b = watch("/b/");
        long ida;
        long idb;

        Pair() throws Exception {
            link = loop.open(mux::onTerminal);
            mux.bindConnection(link.conn);
            mux.add(a);
            mux.add(b);
            created();
        }

        void created() throws Exception {
            ida = link.next(EdgeFrame.WatchCreate.class).watchId();
            idb = link.next(EdgeFrame.WatchCreate.class).watchId();
            for (long id : new long[]{ida, idb}) {
                mux.onFrame(new EdgeFrame.WatchCreated(id, List.of(new EdgeFrame.ShardMode(0, 5L,
                        EdgeFrame.Mode.SNAPSHOT_FIRST))));
            }
        }

        /** A's transfer of {@link #BIG}, all but its END. */
        void aHoldsItsTransfer() {
            List<EdgeFrame> frames = StreamFixtures.watchSnapshotFrames(ida, 0, 5L, BIG, 256);
            long held = 0;
            for (EdgeFrame f : frames.subList(0, frames.size() - 1)) {
                mux.onFrame(f);
                if (f instanceof EdgeFrame.WatchSnapshotChunk c) {
                    held += c.bytes().length;
                }
            }
            assertTrue(held > 400 && aliveAll(), "precondition: A holds " + held + " bytes, more than B's 600 leave");
        }

        void aCompletesItsTransfer() {
            List<EdgeFrame> frames = StreamFixtures.watchSnapshotFrames(ida, 0, 5L, BIG, 256);
            mux.onFrame(frames.get(frames.size() - 1));
        }

        /** B's 600-byte chunk of a 700-byte transfer: accepted iff A holds at most 400 bytes. */
        boolean bTakes600() {
            mux.onFrame(new EdgeFrame.WatchSnapshotBegin(idb, 0, 5L, 2, 700L));
            mux.onFrame(new EdgeFrame.WatchSnapshotChunk(idb, 0, 0, new byte[600]));
            return link.ended == null && !b.watchTerminal().isDone();
        }

        boolean aliveAll() {
            return link.ended == null && !a.watchTerminal().isDone() && !b.watchTerminal().isDone();
        }

        @Override
        public void close() throws Exception {
            loop.close();
        }
    }

    private static WatchSession watch(String prefix) {
        return new WatchSession(WatchTarget.prefix(prefix).with(WatchTarget.Flag.WITH_INITIAL_SNAPSHOT),
                SignedChainVerifier.trustUnverified(), LIMITS, new InMemoryCursorStore(), null, Optional.empty());
    }

    @Test
    void whileATransferIsInFlightItsBytesCountForTheWholeConnection() throws Exception {
        try (Pair p = new Pair()) {
            p.aHoldsItsTransfer();
            assertFalse(p.bTakes600(), "A's bytes and B's 600 exceed the connection's 1000-byte cap");
        }
    }

    @Test
    void aCompletedTransferGivesItsBytesBack() throws Exception {
        try (Pair p = new Pair()) {
            p.aHoldsItsTransfer();
            p.aCompletesItsTransfer();
            assertTrue(p.bTakes600(), "A's transfer completed");
        }
    }

    @Test
    void anAbandonedTransferGivesItsBytesBack() throws Exception {
        try (Pair p = new Pair()) {
            p.aHoldsItsTransfer();
            p.mux.onFrame(new EdgeFrame.WatchSnapshotBegin(p.ida, 0, 6L, 1, 10L)); // the server restarts A's transfer
            assertTrue(p.bTakes600(), "A's first transfer was abandoned for a new one holding nothing yet");
        }
    }

    @Test
    void aClosedWatchGivesItsBytesBack() throws Exception {
        try (Pair p = new Pair()) {
            p.aHoldsItsTransfer();
            p.a.close(); // WATCH_CANCEL sent; its frames may still arrive until the server acks it
            assertTrue(p.bTakes600(), "A was closed");
            p.mux.onFrame(new EdgeFrame.WatchSnapshotChunk(p.ida, 0, 9, new byte[600])); // late: dropped
            assertTrue(p.link.ended == null && !p.b.watchTerminal().isDone(), "a closed watch's late chunk is dropped");
        }
    }

    @Test
    void anEndedWatchGivesItsBytesBack() throws Exception {
        try (Pair p = new Pair()) {
            p.aHoldsItsTransfer();
            p.mux.onPerWatch(p.ida, new ForbiddenException("NOT_AUTHORIZED")); // ends A only
            assertTrue(p.a.watchTerminal().isCompletedExceptionally(), "precondition: A ended");
            assertTrue(p.bTakes600(), "A ended");
        }
    }

    @Test
    void aWatchWhoseSubscriberCancelledStillGivesItsBytesBackWhenItsTransferEnds() throws Exception {
        try (Pair p = new Pair()) {
            p.a.subscribe(new Flow.Subscriber<>() {
                @Override
                public void onSubscribe(Flow.Subscription s) {
                    s.cancel(); // the application wants no events; the watch, and its transfer, go on
                }

                @Override
                public void onNext(WatchEvent item) {
                }

                @Override
                public void onError(Throwable t) {
                }

                @Override
                public void onComplete() {
                }
            });
            p.aHoldsItsTransfer();
            p.aCompletesItsTransfer();
            assertTrue(p.bTakes600(), "A's transfer completed, though nothing was handed to a cancelled subscriber");
        }
    }

    @Test
    void aFailedConnectionGivesEveryTransfersBytesBack() throws Exception {
        try (Pair p = new Pair()) {
            p.aHoldsItsTransfer();
            p.link.conn.fail(new UnavailableException("the connection dropped"));
            assertTrue(p.link.ended != null, "precondition: the connection failed");
            p.link = p.loop.open(p.mux::onTerminal); // the session reconnects
            p.mux.onConnected(p.link.conn);
            p.created();
            assertTrue(p.bTakes600(), "the failed connection's transfers hold nothing on the new one");
        }
    }
}
