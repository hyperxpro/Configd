package io.configd.client.edge;

import io.configd.client.InMemoryCursorStore;
import io.configd.client.edge.session.SignedChainVerifier;
import io.configd.client.edge.session.SnapshotReassembler;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeSnapshotCodec;
import io.configd.distribution.wire.WatchCursor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Flow;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Verification round 7, finding V7-6 (HIGH, CONFIRMED): across a topology epoch change, the subscribe plane's BASE
 * cannot remove a key that an application whose state outlives the process still holds, so a deleted key stays live.
 *
 * <p><b>Clauses.</b> RFC 06 F6-6b: "At {@code BASE} an application whose state outlives the driver drops every key
 * whose latest change has a version below {@code s}" and "the signal MUST NOT depend on what the driver remembers
 * having delivered, because the application's state can outlive the driver"; F5-3: a driver that receives a snapshot
 * naming another epoch "MUST adopt that epoch and drop every position of the old one"; the epoch change re-numbers
 * every version (a reshard's groups start their own sequences). {@code docs/operations/known-limitations.md} gives the
 * same version rule to applications, with no epoch caveat.
 *
 * <p><b>Scenario.</b> An application persisted {@code /k = v} at version 40 from epoch 1, and the subscription
 * persisted cursor 40 at epoch 1. While the process is down the deployment reshards to epoch 2, whose store is at
 * version 3 and no longer holds {@code /k}. The restarted subscription sends {@code SUBSCRIBE(epoch 1, cursor 0)}; the
 * server answers exactly as {@code FanOutConnectionDriver} does (a snapshot naming epoch 2 in trailer TLV
 * {@code 0x0003}). The subscription adopts epoch 2 and loads the snapshot; its view was empty, so the stream carries
 * {@code PUT /j @3} and {@code BASE @3}, and nothing else.
 *
 * <p><b>Consequence.</b> Applying the documented rule, the application drops only keys below version 3, so
 * {@code /k @40} survives: a key deleted in the current deployment stays live in the application forever (until
 * someone writes {@code /k} again at a version above 40 in the new epoch's numbering). Nothing on the stream says
 * that the versions just restarted: {@link ConfigChange} carries no epoch. The watch plane does not have this problem
 * because its bases replace by {@code gid} (W5-10a) and a reshard sends empty bases for dropped shards.
 *
 * <p><b>Fix direction.</b> Make an epoch change visible on the stream: a base that names its topology epoch, or one
 * that replaces the application's whole state regardless of version when the epoch changed, and document that rule
 * next to the version rule (F6-6b, known-limitations).
 *
 * <p><b>Fixed.</b> Every {@link ConfigChange} carries its topology epoch, and F6-6b states the rule with it: a base at
 * {@code (e, s)} replaces every key the application holds from an older epoch, or from epoch {@code e} below
 * {@code s}. The modelled application below applies that documented rule, so it records each key's epoch with its
 * version; it is otherwise the application the finding described.
 */
@Timeout(60)
class Verify7SubscriptionEpochBaseFindingTest {

    @Test
    void aBaseAfterAnEpochChangeRemovesAKeyTheApplicationHeldAtAHigherOldVersion() throws Exception {
        InMemoryCursorStore cursors = new InMemoryCursorStore();
        cursors.save("sub:full", WatchCursor.of(1L, 0, 40L));
        // The application's own durable state, as F6-6b tells it to keep it: each key with its latest version.
        Map<String, String> value = new TreeMap<>(Map.of("/k", "v"));
        Map<String, Long> version = new HashMap<>(Map.of("/k", 40L));
        Map<String, Long> epochOf = new HashMap<>(Map.of("/k", 1L));

        try (Loopback loop = new Loopback()) {
            Subscription sub = Subscription.create(SubscribeOptions.defaults(), true, List.of(),
                    SignedChainVerifier.trustUnverified(), new SnapshotReassembler(Loopback.LIMITS),
                    new LocalConfigView(), cursors);
            sub.subscribe(new Flow.Subscriber<>() {
                @Override
                public void onSubscribe(Flow.Subscription s) {
                    s.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(ConfigChange c) {
                    if (c.isBase()) {
                        // The documented rule: a base at (e, s) drops every key from an older epoch, or from e below s.
                        value.keySet().removeIf(k -> c.comparePosition(epochOf.getOrDefault(k, 1L),
                                version.getOrDefault(k, 0L)) > 0);
                        version.keySet().retainAll(value.keySet());
                        epochOf.keySet().retainAll(value.keySet());
                    } else if (c.isDelete()) {
                        value.remove(c.key());
                        version.remove(c.key());
                        epochOf.remove(c.key());
                    } else {
                        value.put(c.key(), new String(c.value(), StandardCharsets.UTF_8));
                        version.put(c.key(), c.version());
                        epochOf.put(c.key(), c.topologyEpoch());
                    }
                }

                @Override
                public void onError(Throwable t) {
                }

                @Override
                public void onComplete() {
                }
            });
            Loopback.Link link = loop.open(sub::onTerminal);
            sub.onConnected(link.conn);
            EdgeFrame.Subscribe subscribe = link.next(EdgeFrame.Subscribe.class);
            assertEquals(1L, subscribe.topologyEpoch(), "precondition: the restarted subscription names its epoch");
            assertEquals(0L, subscribe.resumeCursor(), "precondition: an empty view subscribes from 0 (F10-1f)");

            // The epoch-2 node: a cursor-0 SUBSCRIBE of another epoch is served, its snapshot naming epoch 2.
            sub.onFrame(new EdgeFrame.SubscribeOk(3L, EdgeFrame.Mode.SNAPSHOT_FIRST));
            byte[] body = EdgeSnapshotCodec.serialize(StreamFixtures.snapshotOf(3L, Map.of("/j", "w")));
            body = EdgeSnapshotCodec.appendTopologyEpoch(body, 2L);
            List<EdgeFrame.SnapshotChunk> chunks = EdgeSnapshotCodec.chunk(body, 64);
            sub.onFrame(new EdgeFrame.SnapshotBegin(3L, chunks.size(), body.length));
            chunks.forEach(sub::onFrame);
            sub.onFrame(new EdgeFrame.SnapshotEnd(3L));
            sub.awaitHydrated(Duration.ofSeconds(10));

            assertEquals(2L, sub.topologyEpoch(), "precondition: the subscription adopted epoch 2 (F5-3)");
            Map<String, String> view = new TreeMap<>();
            sub.view().snapshot().data().forEach((k, vv) -> view.put(k, new String(vv.valueUnsafe(),
                    StandardCharsets.UTF_8)));
            assertEquals(Map.of("/j", "w"), view, "precondition: the view holds epoch 2's state");
            assertEquals(Map.of("/j", "w"), value, "the application, applying the documented BASE rule, still holds "
                    + "/k from epoch 1 (version 40) although epoch 2's state at version 3 does not have it");
        }
    }
}
