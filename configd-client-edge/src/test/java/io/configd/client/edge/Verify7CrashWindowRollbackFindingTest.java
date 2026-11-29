package io.configd.client.edge;

import io.configd.client.InMemoryCursorStore;
import io.configd.client.edge.session.SignedChainVerifier;
import io.configd.client.edge.session.WatchSession;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.WatchCursor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.Flow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verification round 7, finding V7-9 (HIGH, CONFIRMED; narrow preconditions): after a crash between handing an event
 * to the application and persisting its position, an honest serving node that lags behind the application rolls the
 * application's state back, and nothing on the stream lets the application refuse it.
 *
 * <p><b>Clauses.</b> RFC 02 W3-4a ("so neither the application's state nor the reported cursor ever moves back
 * (W3-6, W6-5)"), W6-1 (a position is made durable only once the application has every event up to it, so the
 * durable cursor always trails the application by the persistence window), W5-10a (a base replaces the shard's state;
 * "the application's state can outlive the driver").
 *
 * <p><b>Scenario.</b> A persisted trusted watch on {@code /w/}: the application applied shard 0 through S=5
 * ({@code /w/k = v5}) and persisted that itself; the process crashed before the driver's save of S=5, so the durable
 * cursor is S=3, exactly the order W6-1 mandates. The restarted watch resumes {@code {0: 3}}. The serving node it
 * reaches is an honest replica that lags at S=4 and no longer has S=3 in its ring (restarted at 4), so it answers
 * {@code SNAPSHOT_FIRST} and a base at S=4. The base is above the only floor the driver has (its durable 3), so the
 * driver delivers {@code BASE(g0, 4) {/w/k = v4}}.
 *
 * <p><b>Consequence.</b> An application that applies the base as {@link WatchEvent} documents ("replace, do not
 * merge") moves {@code /w/k} back from {@code v5} to {@code v4} and serves it until a caught-up node streams S=5
 * again. It cannot defend itself by ignoring a base below the position it holds: a reshard legitimately restarts
 * positions lower, and a {@link WatchEvent} carries no topology epoch to tell the two apart (the same gap as V7-6 on
 * the subscribe plane). The model {@code Verify7TrustedWatchReshardModelTest} hits this on its own (it counts it as
 * {@code crashWindowRollbacks}); the full_chain_verify watch has the same window (its floors are the persisted cursor
 * and epoch high-water). Fix direction: put the topology epoch on {@link WatchEvent} and document that an application
 * whose state outlives the process ignores a base not newer, as {@code (epoch, s)}, than what it holds for the gid; or
 * let the application hand its own durable position back as the resume floor.
 *
 * <p><b>Fixed.</b> Every {@link WatchEvent} carries its topology epoch, and RFC 02 W5-10a / {@link WatchEvent} state
 * the rule: an application whose state outlives the process persists, per shard, the {@code (topologyEpoch, s)} of
 * the last event it applied and ignores a base of that shard below it. The modelled application below applies that
 * documented rule (it persisted epoch 1 with its position); it is otherwise the application the finding described.
 */
@Timeout(60)
class Verify7CrashWindowRollbackFindingTest {

    @Test
    void aRestartedWatchNeverRollsTheApplicationBackOntoALaggingReplica() throws Exception {
        InMemoryCursorStore durable = new InMemoryCursorStore();
        durable.save("w", new WatchCursor(1L, List.of(new WatchCursor.Component(0, 3L))));
        // The application's own durable state: it applied shard 0 through S=5 before the crash.
        Map<String, String> app = new TreeMap<>(Map.of("/w/k", "v5"));
        long[] appPos = {5L};
        long[] appEpoch = {1L};
        try (Loopback loop = new Loopback()) {
            WatchSession ws = new WatchSession(WatchTarget.prefix("/w/"), SignedChainVerifier.trustUnverified(),
                    Loopback.LIMITS, durable, "w", Optional.empty());
            ws.subscribe(new Flow.Subscriber<>() {
                @Override
                public void onSubscribe(Flow.Subscription s) {
                    s.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(WatchEvent e) {
                    if (e.isBase()) {
                        if (e.comparePosition(appEpoch[0], appPos[0]) < 0) {
                            return; // the documented rule: a base below the position held for the shard is ignored
                        }
                        app.clear(); // one shard: the base replaces everything held from it (W5-10a)
                    } else if (e.comparePosition(appEpoch[0], appPos[0]) <= 0) {
                        return; // the documented (gid, position) dedup of a redelivered change
                    }
                    appPos[0] = e.s();
                    appEpoch[0] = e.topologyEpoch();
                    for (ConfigChange c : e.changes()) {
                        if (c.isDelete()) {
                            app.remove(c.key());
                        } else {
                            app.put(c.key(), new String(c.value(), StandardCharsets.UTF_8));
                        }
                    }
                }

                @Override
                public void onError(Throwable t) {
                }

                @Override
                public void onComplete() {
                }
            });
            Loopback.Link link = loop.open(err -> ws.onTerminal(null, err));
            ws.onConnected(link.conn);
            EdgeFrame.WatchCreate create = link.next(EdgeFrame.WatchCreate.class);
            assertEquals(List.of(new WatchCursor.Component(0, 3L)), create.cursor().components(),
                    "precondition: the watch resumes from its durable cursor");
            long id = create.watchId();
            // A lagging replica restarted at S=4: S=3 is below its ring, so FanOutSessionCore answers SNAPSHOT_FIRST.
            ws.onFrame(link.conn, new EdgeFrame.WatchCreated(id, List.of(
                    new EdgeFrame.ShardMode(0, 4L, EdgeFrame.Mode.SNAPSHOT_FIRST))));
            for (EdgeFrame f : StreamFixtures.watchSnapshotFrames(id, 0, 4L, Map.of("/w/k", "v4"), 64)) {
                ws.onFrame(link.conn, f);
            }
            assertTrue(appPos[0] >= 5L && "v5".equals(app.get("/w/k")), "the application held /w/k = v5 at S=5 and "
                    + "was moved back to " + app + " at S=" + appPos[0] + " by an honest lagging replica's base");
        }
    }
}
