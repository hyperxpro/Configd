package io.configd.client.edge.session;

import io.configd.distribution.CommitNotification;
import io.configd.distribution.wire.ChainAttestation;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeSnapshotCodec;
import io.configd.distribution.wire.WatchCursor;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigMutation;
import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import io.configd.store.VersionedValue;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.Signature;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * A genuine, key-holder-signed history of several shards, from which a test plays an honest serving node or a
 * hostile relay that drops, reorders, duplicates and replays it. Shard {@code g} owns exactly one watched key,
 * {@link #keyOf}, so a key maps to one shard (W2-3); every commit touches it, so every verified delta yields one
 * application event and a skipped commit is visible as a gap in the event sequence. Commit {@code s} of shard
 * {@code g} is a DELETE of the key when {@code s % 4 == 0}, else a PUT of {@code "g<g>s<s>"}; its signing epoch is
 * {@code s}. Every frame is signed with the cluster key for {@link #topologyEpoch} and cached, so seeded runs stay
 * cheap.
 */
final class FcvHistory {

    static final String PREFIX = "/w/";

    final KeyPair key;
    final long topologyEpoch;
    private final Map<Long, CommitNotification> deltas = new HashMap<>();
    private final Map<Long, List<EdgeFrame>> bases = new HashMap<>();

    FcvHistory(KeyPair key) {
        this(key, WatchCursor.INITIAL_TOPOLOGY_EPOCH);
    }

    FcvHistory(KeyPair key, long topologyEpoch) {
        this.key = key;
        this.topologyEpoch = topologyEpoch;
    }

    static String keyOf(int gid) {
        return PREFIX + "g" + gid;
    }

    static boolean isDelete(long s) {
        return s % 4 == 0;
    }

    static String valueAt(int gid, long s) {
        return "g" + gid + "s" + s;
    }

    /** The value of shard {@code gid}'s key in the genuine state at {@code s} (every commit sets or deletes it). */
    static Optional<String> stateAt(int gid, long s) {
        return s <= 0 || isDelete(s) ? Optional.empty() : Optional.of(valueAt(gid, s));
    }

    /** The serving node's shard-bound re-signature of commit {@code s} of shard {@code gid}. */
    synchronized CommitNotification delta(int gid, long s) {
        return deltas.computeIfAbsent((long) gid << 32 | s, k -> {
            ConfigMutation m = isDelete(s) ? new ConfigMutation.Delete(keyOf(gid))
                    : new ConfigMutation.Put(keyOf(gid), valueAt(gid, s).getBytes(StandardCharsets.UTF_8));
            ConfigDelta unbound = new ConfigDelta(s - 1, s, List.of(m), null, s, new byte[0]);
            byte[] sig = sign(key, ChainAttestation.shardBoundPayload(gid, topologyEpoch, 100L + s, unbound));
            return new CommitNotification(s, 100L + s, ChainAttestation.shardBound(gid, unbound, sig));
        });
    }

    static EdgeFrame.Notify notifyOf(CommitNotification... n) {
        return new EdgeFrame.Notify(List.of(n));
    }

    /** The attested base of shard {@code gid} at {@code s} (its key if present there, plus one unrelated key). */
    synchronized List<EdgeFrame> base(long watchId, int gid, long s) {
        List<EdgeFrame> template = bases.computeIfAbsent((long) gid << 32 | s, k -> {
            HamtMap<String, VersionedValue> data = HamtMap.empty();
            data = data.put("/unrelated/g" + gid, new VersionedValue(new byte[]{1}, s, 0L));
            Optional<String> v = stateAt(gid, s);
            if (v.isPresent()) {
                data = data.put(keyOf(gid), new VersionedValue(v.get().getBytes(StandardCharsets.UTF_8), s, 0L));
            }
            return attestedBase(0L, gid, s, s, data, 4096);
        });
        List<EdgeFrame> frames = new ArrayList<>(template.size());
        for (EdgeFrame f : template) {
            frames.add(relabel(f, watchId));
        }
        return frames;
    }

    /** A base of shard {@code gid} at {@code s} holding {@code data}, attested at {@code signingEpoch}. */
    List<EdgeFrame> attestedBase(long watchId, int gid, long s, long signingEpoch,
                                 HamtMap<String, VersionedValue> data, int chunkBytes) {
        byte[] body = EdgeSnapshotCodec.serialize(new ConfigSnapshot(data, s, 0L));
        byte[] payload = ChainAttestation.BaseAttestation.signingPayload(gid, topologyEpoch, s, signingEpoch, 100L,
                ChainAttestation.sha256Prefix(body, body.length));
        body = EdgeSnapshotCodec.appendBaseAttestation(body, new ChainAttestation.BaseAttestation(gid,
                topologyEpoch, s, signingEpoch, 100L, sign(key, payload)));
        List<EdgeFrame> frames = new ArrayList<>();
        List<EdgeFrame.SnapshotChunk> chunks = EdgeSnapshotCodec.chunk(body, chunkBytes);
        frames.add(new EdgeFrame.WatchSnapshotBegin(watchId, gid, s, chunks.size(), body.length));
        for (EdgeFrame.SnapshotChunk c : chunks) {
            frames.add(new EdgeFrame.WatchSnapshotChunk(watchId, gid, c.index(), c.bytes()));
        }
        frames.add(new EdgeFrame.WatchSnapshotEnd(watchId, gid, s));
        return frames;
    }

    /** The serving node's W8-4c statement for {@code watchId}: shard {@code gid} drained to {@code latestSeq}. */
    EdgeFrame.WatchSnapshotChunk progress(long watchId, int gid, long latestSeq, long serverNowMillis) {
        byte[] payload = ChainAttestation.SignedProgress.signingPayload(gid, topologyEpoch, latestSeq, latestSeq,
                serverNowMillis, watchId);
        ChainAttestation.SignedProgress p = new ChainAttestation.SignedProgress(latestSeq, latestSeq,
                serverNowMillis, sign(key, payload));
        return new EdgeFrame.WatchSnapshotChunk(watchId, gid, ChainAttestation.PROGRESS_CHUNK_INDEX, p.encodeValue());
    }

    /** The serving node's W8-4d statement for {@code watchId}: it covers exactly {@code gids}. */
    EdgeFrame.WatchSnapshotChunk coverage(long watchId, int... gids) {
        byte[] sig = sign(key, ChainAttestation.SignedCoverage.signingPayload(topologyEpoch, gids, watchId));
        return new EdgeFrame.WatchSnapshotChunk(watchId, ChainAttestation.COVERAGE_CHUNK_GID,
                ChainAttestation.COVERAGE_CHUNK_INDEX, new ChainAttestation.SignedCoverage(gids, sig).encodeValue());
    }

    static EdgeFrame.WatchCreated created(long watchId, EdgeFrame.Mode mode, int... gids) {
        return FcvHarness.created(watchId, mode, gids);
    }

    private static EdgeFrame relabel(EdgeFrame f, long watchId) {
        return switch (f) {
            case EdgeFrame.WatchSnapshotBegin b ->
                    new EdgeFrame.WatchSnapshotBegin(watchId, b.gid(), b.snapshotSeq(), b.chunkCount(), b.totalBytes());
            case EdgeFrame.WatchSnapshotChunk c -> new EdgeFrame.WatchSnapshotChunk(watchId, c.gid(), c.index(),
                    c.bytes());
            case EdgeFrame.WatchSnapshotEnd e -> new EdgeFrame.WatchSnapshotEnd(watchId, e.gid(), e.snapshotSeq());
            default -> f;
        };
    }

    /**
     * The application's view of the watch, built only from the events it was handed, with the W5-10a / W6-1 checks
     * an application relies on: per shard, a {@code CHANGES} event never jumps over a commit it was not given
     * ({@code s <= highest + 1}, where a base counts as every commit up to its seq), never lands at or below a base
     * it already holds unless redelivery is tolerated (after a restart), carries exactly the genuine commit, and
     * names only its own shard's key; a base is exactly the genuine state of its shard at its seq.
     */
    static final class AppModel {
        final Map<Integer, Long> highest = new HashMap<>();
        final Map<Integer, Long> lastBase = new HashMap<>();
        final Map<Integer, Optional<String>> value = new HashMap<>();
        private int consumed;
        int basesFollowedByChanges;
        int bases;

        /** Applies every event not yet seen; throws AssertionError naming {@code where} on a violation. */
        void consume(List<io.configd.client.edge.WatchEvent> events, boolean tolerateRedelivery, String where) {
            for (; consumed < events.size(); consumed++) {
                apply(events.get(consumed), tolerateRedelivery, where);
            }
        }

        /** Starts again from the first event of a new list (a restarted driver), keeping the application state. */
        void rebind() {
            consumed = 0;
        }

        private void apply(io.configd.client.edge.WatchEvent e, boolean tolerateRedelivery, String where) {
            int g = e.gid();
            for (io.configd.client.edge.ConfigChange c : e.changes()) {
                if (!c.key().equals(keyOf(g))) {
                    throw new AssertionError(where + ": event for shard " + g + " carries key " + c.key()
                            + " of another shard: " + e);
                }
            }
            if (e.isBase()) {
                bases++;
                Optional<String> expected = stateAt(g, e.s());
                Optional<String> got = e.changes().stream().filter(c -> !c.isDelete())
                        .map(c -> new String(c.value(), StandardCharsets.UTF_8)).findFirst();
                if (!expected.equals(got) || e.changes().stream().anyMatch(io.configd.client.edge.ConfigChange::isDelete)) {
                    throw new AssertionError(where + ": BASE of shard " + g + " at " + e.s() + " is " + e.changes()
                            + ", the genuine state there is " + expected);
                }
                Long before = highest.get(g);
                if (before != null && e.s() < before && !tolerateRedelivery) {
                    throw new AssertionError(where + ": BASE of shard " + g + " at " + e.s()
                            + " rolls the application back from " + before + " on a live watch");
                }
                value.put(g, got);
                lastBase.put(g, e.s());
                highest.put(g, e.s()); // a base replaces the shard: the application now holds exactly state(s)
                return;
            }
            Long base = lastBase.get(g);
            Long high = highest.get(g);
            if (base != null && e.s() <= base && !tolerateRedelivery) {
                throw new AssertionError(where + ": CHANGES of shard " + g + " at " + e.s()
                        + " after the application was handed a BASE at " + base + " (W5-10a)");
            }
            if (high != null && e.s() > high + 1) {
                throw new AssertionError(where + ": CHANGES of shard " + g + " at " + e.s()
                        + " but the application holds the shard only up to " + high + ": commits "
                        + (high + 1) + ".." + (e.s() - 1) + " were skipped (W6-1)");
            }
            if (high != null && e.s() <= high && !tolerateRedelivery) {
                throw new AssertionError(where + ": CHANGES of shard " + g + " at " + e.s()
                        + " redelivered at or below " + high + " on a live watch");
            }
            if (e.changes().size() != 1) {
                throw new AssertionError(where + ": CHANGES of shard " + g + " at " + e.s() + " is " + e.changes());
            }
            io.configd.client.edge.ConfigChange c = e.changes().get(0);
            boolean genuine = isDelete(e.s()) ? c.isDelete()
                    : !c.isDelete() && valueAt(g, e.s()).equals(new String(c.value(), StandardCharsets.UTF_8));
            if (!genuine) {
                throw new AssertionError(where + ": CHANGES of shard " + g + " at " + e.s() + " is " + c
                        + ", not the genuine commit");
            }
            if (base != null && high != null && high.equals(base) && e.s() == base + 1) {
                basesFollowedByChanges++;
            }
            if (high == null || e.s() > high) {
                value.put(g, stateAt(g, e.s()));
                highest.put(g, e.s());
            }
        }
    }

    static byte[] sign(KeyPair key, byte[] payload) {
        try {
            Signature sig = Signature.getInstance("Ed25519");
            sig.initSign(key.getPrivate());
            sig.update(payload);
            return sig.sign();
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
