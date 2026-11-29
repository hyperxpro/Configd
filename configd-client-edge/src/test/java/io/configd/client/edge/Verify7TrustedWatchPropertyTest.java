package io.configd.client.edge;

import io.configd.distribution.wire.EdgeFrame;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static io.configd.client.edge.Verify7SharedWatchReconnectFindingTest.config;
import static io.configd.client.edge.Verify7SharedWatchReconnectFindingTest.event;
import static io.configd.client.edge.Verify7SharedWatchReconnectFindingTest.readCreate;
import static io.configd.client.edge.Verify7SharedWatchReconnectFindingTest.readUntilAck;
import static io.configd.client.edge.Verify7SharedWatchReconnectFindingTest.send;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 7, trusted-watch properties that hold (RFC 02 W2-6, W3-4a, W6-1, W6-5): the control for finding
 * V7-1. A dedicated from-now watch, once created, has a position for every covered shard, so a reconnect resumes from
 * it and a commit made while the connection was down (a delete) is delivered; the same scenario on a shared connection
 * is {@link Verify7SharedWatchReconnectFindingTest}.
 */
@Timeout(60)
class Verify7TrustedWatchPropertyTest {

    @Test
    void aDedicatedFromNowWatchLosesNothingAcrossAReconnect() throws Exception {
        List<EdgeFrame.WatchCreate> creates = new CopyOnWriteArrayList<>();
        try (MockEdgeServer server = MockEdgeServer.startPlaintext(conn -> {
            if (conn.index == 1) {
                EdgeFrame.WatchCreate c = readCreate(conn);
                creates.add(c);
                send(conn, new EdgeFrame.WatchCreated(c.watchId(),
                        List.of(new EdgeFrame.ShardMode(0, 0L, EdgeFrame.Mode.TAIL))));
                send(conn, event(c.watchId(), 1, "/a/k", "1"));
                readUntilAck(conn, 1L);
                return; // S=2 (DELETE /a/k) commits while the connection is down
            }
            EdgeFrame.WatchCreate c = readCreate(conn);
            creates.add(c);
            long resume = c.cursor().components().stream().filter(x -> x.gid() == 0)
                    .mapToLong(io.configd.distribution.wire.WatchCursor.Component::s).findFirst().orElse(0L);
            send(conn, new EdgeFrame.WatchCreated(c.watchId(),
                    List.of(new EdgeFrame.ShardMode(0, 2L, EdgeFrame.Mode.TAIL))));
            if (resume == 1L) {
                send(conn, new EdgeFrame.WatchEvent(c.watchId(), 0, 2, 1_002L,
                        List.of(EdgeFrame.WatchChange.delete("/a/k"))));
            }
            send(conn, event(c.watchId(), 3, "/a/j", "3"));
            conn.parkUntilClosed();
        })) {
            try (ConfigdEdgeClient client = ConfigdEdgeClient.open(config(server.port()))) {
                Watch w = client.watch(WatchTarget.prefix("/a/"), WatchOptions.defaults());
                Verify7SharedWatchReconnectFindingTest.App app = Verify7SharedWatchReconnectFindingTest.subscribe(w);
                w.awaitCreated(Duration.ofSeconds(10));
                Verify7SharedWatchReconnectFindingTest.await("the re-created watch delivers S=3", app::sawS3);
                assertEquals(2, creates.size());
                assertEquals(1L, creates.get(1).cursor().components().get(0).s(),
                        "a created dedicated from-now watch resumes from its position, never from-now (W3-4a)");
                assertEquals(Map.of("/a/j", "3"), app.state, "the delete committed while the connection was down "
                        + "reached the application");
                assertTrue(app.events.stream().anyMatch(e -> e.s() == 2), "S=2 delivered");
            }
        }
    }
}
