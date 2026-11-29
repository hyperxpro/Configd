package io.configd.client.edge;

import io.configd.distribution.CommitNotification;
import io.configd.distribution.wire.ChainAttestation;
import io.configd.distribution.wire.EdgeFrame;
import io.configd.distribution.wire.EdgeSnapshotCodec;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigMutation;
import io.configd.store.ConfigSnapshot;
import io.configd.store.HamtMap;
import io.configd.store.VersionedValue;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Test builders for the read/hydrate stream: Ed25519 leader key pairs, signed {@link ConfigDelta}s
 * (byte-identical to the server's signing over {@link ConfigDelta#signingPayload()}), {@code NOTIFY} frames,
 * and a {@code SNAPSHOT_BEGIN/CHUNK/END} sequence for a hydration snapshot.
 */
final class StreamFixtures {

    private static final SecureRandom RNG = new SecureRandom();

    private StreamFixtures() {
    }

    static KeyPair ed25519() throws Exception {
        return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    }

    static ConfigDelta signedPut(KeyPair signer, long from, long to, long epoch, String key, String value)
            throws Exception {
        return signed(signer, from, to, epoch,
                List.of(new ConfigMutation.Put(key, value.getBytes(StandardCharsets.UTF_8))));
    }

    static ConfigDelta signed(KeyPair signer, long from, long to, long epoch, List<ConfigMutation> mutations)
            throws Exception {
        byte[] nonce = new byte[ConfigDelta.NONCE_LEN];
        RNG.nextBytes(nonce);
        ConfigDelta unsigned = new ConfigDelta(from, to, mutations, null, epoch, nonce);
        byte[] signature = sign(signer.getPrivate(), unsigned.signingPayload());
        return new ConfigDelta(from, to, mutations, signature, epoch, nonce);
    }

    static ConfigDelta unsignedPut(long from, long to, String key, String value) {
        return new ConfigDelta(from, to,
                List.of(new ConfigMutation.Put(key, value.getBytes(StandardCharsets.UTF_8))));
    }

    static EdgeFrame.Notify notify(long seq, long commitTs, ConfigDelta delta) {
        return new EdgeFrame.Notify(List.of(new CommitNotification(seq, commitTs, delta)));
    }

    static List<EdgeFrame> snapshotFrames(long seq, Map<String, String> entries, int chunkBytes) {
        HamtMap<String, VersionedValue> data = HamtMap.empty();
        for (Map.Entry<String, String> e : entries.entrySet()) {
            data = data.put(e.getKey(), new VersionedValue(e.getValue().getBytes(StandardCharsets.UTF_8), seq, 0L));
        }
        ConfigSnapshot snapshot = new ConfigSnapshot(data, seq, 0L);
        byte[] body = EdgeSnapshotCodec.serialize(snapshot);
        List<EdgeFrame.SnapshotChunk> chunks = EdgeSnapshotCodec.chunk(body, chunkBytes);
        List<EdgeFrame> frames = new ArrayList<>();
        frames.add(new EdgeFrame.SnapshotBegin(seq, chunks.size(), body.length));
        frames.addAll(chunks);
        frames.add(new EdgeFrame.SnapshotEnd(seq));
        return frames;
    }

    static List<EdgeFrame> watchSnapshotFrames(long watchId, int gid, long seq, Map<String, String> entries,
                                               int chunkBytes) {
        HamtMap<String, VersionedValue> data = HamtMap.empty();
        for (Map.Entry<String, String> e : entries.entrySet()) {
            data = data.put(e.getKey(), new VersionedValue(e.getValue().getBytes(StandardCharsets.UTF_8), seq, 0L));
        }
        byte[] body = EdgeSnapshotCodec.serialize(new ConfigSnapshot(data, seq, 0L));
        List<EdgeFrame.SnapshotChunk> chunks = EdgeSnapshotCodec.chunk(body, chunkBytes);
        List<EdgeFrame> frames = new ArrayList<>();
        frames.add(new EdgeFrame.WatchSnapshotBegin(watchId, gid, seq, chunks.size(), body.length));
        for (EdgeFrame.SnapshotChunk c : chunks) {
            frames.add(new EdgeFrame.WatchSnapshotChunk(watchId, gid, c.index(), c.bytes()));
        }
        frames.add(new EdgeFrame.WatchSnapshotEnd(watchId, gid, seq));
        return frames;
    }

    /**
     * A serving-node re-signed delta for a {@code shard_bound} full_chain_verify watch (RFC 02 W8-4a), byte-identical
     * to the server's {@code WatchMultiplexSink}: the gid hint nonce plus a signature over the gid-bound payload.
     */
    static CommitNotification shardBound(KeyPair signer, int gid, long topologyEpoch, long seq, long commitTs,
                                         ConfigDelta delta) throws Exception {
        byte[] sig = sign(signer.getPrivate(),
                ChainAttestation.shardBoundPayload(gid, topologyEpoch, commitTs, delta));
        return new CommitNotification(seq, commitTs, ChainAttestation.shardBound(gid, delta, sig));
    }

    /** A shard-bound {@code PUT key=value} at {@code from -> to} (seq {@code to}) for {@code gid}, topology epoch 1. */
    static CommitNotification shardPut(KeyPair signer, int gid, long from, long to, long epoch, String key,
                                       String value) throws Exception {
        ConfigDelta delta = new ConfigDelta(from, to,
                List.of(new ConfigMutation.Put(key, value.getBytes(StandardCharsets.UTF_8))), null, epoch,
                new byte[0]);
        return shardBound(signer, gid, 1L, to, 100L, delta);
    }

    /** The serving node's W8-4d coverage statement for {@code watchId} (topology epoch 1): it covers {@code gids}. */
    static EdgeFrame.WatchSnapshotChunk coverage(KeyPair signer, long watchId, int... gids) throws Exception {
        byte[] sig = sign(signer.getPrivate(), ChainAttestation.SignedCoverage.signingPayload(1L, gids, watchId));
        return new EdgeFrame.WatchSnapshotChunk(watchId, ChainAttestation.COVERAGE_CHUNK_GID,
                ChainAttestation.COVERAGE_CHUNK_INDEX, new ChainAttestation.SignedCoverage(gids, sig).encodeValue());
    }

    static EdgeFrame.Notify notifyOf(CommitNotification... notifications) {
        return new EdgeFrame.Notify(List.of(notifications));
    }

    /** A {@code WATCH_SNAPSHOT_*} substream whose body carries a valid W8-4b base attestation (topology epoch 1). */
    static List<EdgeFrame> attestedWatchSnapshotFrames(KeyPair signer, long watchId, int gid, long seq,
                                                       long signingEpoch, Map<String, String> entries,
                                                       int chunkBytes) throws Exception {
        byte[] body = EdgeSnapshotCodec.serialize(snapshotOf(seq, entries));
        byte[] payload = ChainAttestation.BaseAttestation.signingPayload(gid, 1L, seq, signingEpoch, 100L,
                ChainAttestation.sha256Prefix(body, body.length));
        byte[] full = EdgeSnapshotCodec.appendBaseAttestation(body, new ChainAttestation.BaseAttestation(
                gid, 1L, seq, signingEpoch, 100L, sign(signer.getPrivate(), payload)));
        return watchSnapshotFramesOf(watchId, gid, seq, full, chunkBytes);
    }

    static List<EdgeFrame> watchSnapshotFramesOf(long watchId, int gid, long seq, byte[] body, int chunkBytes) {
        List<EdgeFrame.SnapshotChunk> chunks = EdgeSnapshotCodec.chunk(body, chunkBytes);
        List<EdgeFrame> frames = new ArrayList<>();
        frames.add(new EdgeFrame.WatchSnapshotBegin(watchId, gid, seq, chunks.size(), body.length));
        for (EdgeFrame.SnapshotChunk c : chunks) {
            frames.add(new EdgeFrame.WatchSnapshotChunk(watchId, gid, c.index(), c.bytes()));
        }
        frames.add(new EdgeFrame.WatchSnapshotEnd(watchId, gid, seq));
        return frames;
    }

    static ConfigSnapshot snapshotOf(long seq, Map<String, String> entries) {
        HamtMap<String, VersionedValue> data = HamtMap.empty();
        for (Map.Entry<String, String> e : entries.entrySet()) {
            data = data.put(e.getKey(), new VersionedValue(e.getValue().getBytes(StandardCharsets.UTF_8), seq, 0L));
        }
        return new ConfigSnapshot(data, seq, 0L);
    }

    static Map<String, String> entries(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    private static byte[] sign(PrivateKey key, byte[] data) throws Exception {
        Signature sig = Signature.getInstance("Ed25519");
        sig.initSign(key);
        sig.update(data);
        return sig.sign();
    }
}
