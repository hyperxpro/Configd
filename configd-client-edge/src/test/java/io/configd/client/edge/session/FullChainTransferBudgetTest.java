package io.configd.client.edge.session;

import io.configd.client.HostileServerLimits;
import io.configd.client.InMemoryCursorStore;
import io.configd.client.InMemoryEpochStore;
import io.configd.client.ProtocolViolationException;
import io.configd.client.UnavailableException;
import io.configd.client.edge.session.FcvHarness.FakeLink;
import io.configd.distribution.wire.EdgeFrame;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.security.KeyPair;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * RFC 02 W5-10 on a full_chain_verify watch, which owns its connection (W8-4a rule 2), so its per-connection transfer
 * state is the connection's: the bytes of every shard's in-flight transfer are bounded together
 * ({@code FullChainWatchCoverageTest}), and a connection that fails gives them back, so the next connection's
 * transfers start from nothing.
 */
class FullChainTransferBudgetTest {

    private static KeyPair key;

    @BeforeAll
    static void keys() throws Exception {
        key = FcvHarness.ed25519();
    }

    private static FakeLink connect(FcvHarness h, String name) {
        FakeLink link = new FakeLink(name);
        h.post(new FullChainWatch.ReaderStarting(link));
        h.post(new FullChainWatch.ConnectionUp(link));
        return link;
    }

    private static void frame(FcvHarness h, FakeLink l, EdgeFrame f) {
        h.post(new FullChainWatch.Frame(l, f));
    }

    @Test
    void aFailedConnectionsTransfersHoldNothingOnTheNextConnection() throws Exception {
        HostileServerLimits d = HostileServerLimits.defaults();
        HostileServerLimits small = new HostileServerLimits(d.maxFrameBytes(), d.connectTimeoutMs(),
                d.handshakeTimeoutMs(), d.readIdleDeadlineMs(), 100, d.maxSnapshotChunks());
        FcvHarness h = new FcvHarness(key, null, new InMemoryCursorStore(), new InMemoryEpochStore(), small);
        FakeLink l1 = connect(h, "L1");
        h.open(l1, EdgeFrame.Mode.TAIL, 0, 1);
        frame(h, l1, new EdgeFrame.WatchSnapshotBegin(l1.watchId(), 0, 5, 2, 100));
        frame(h, l1, new EdgeFrame.WatchSnapshotChunk(l1.watchId(), 0, 0, new byte[60]));
        assertNull(l1.failure, "60 bytes in flight is within the 100-byte cap");

        h.post(new FullChainWatch.ConnectionDown(l1, new UnavailableException("the connection dropped")));
        h.post(new FullChainWatch.BackoffStarted());
        h.post(new FullChainWatch.BackoffExpired());
        FakeLink l2 = connect(h, "L2");
        h.open(l2, EdgeFrame.Mode.TAIL, 0, 1);
        frame(h, l2, new EdgeFrame.WatchSnapshotBegin(l2.watchId(), 1, 5, 2, 100));
        frame(h, l2, new EdgeFrame.WatchSnapshotChunk(l2.watchId(), 1, 0, new byte[60]));
        assertNull(l2.failure, "the dropped connection's 60 bytes are not held on the new one");

        frame(h, l2, new EdgeFrame.WatchSnapshotBegin(l2.watchId(), 0, 5, 2, 100));
        frame(h, l2, new EdgeFrame.WatchSnapshotChunk(l2.watchId(), 0, 0, new byte[60]));
        assertInstanceOf(ProtocolViolationException.class, l2.failure,
                "120 bytes across the new connection's two transfers exceed the cap");
    }
}
