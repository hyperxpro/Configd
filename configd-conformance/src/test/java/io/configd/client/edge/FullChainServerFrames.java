package io.configd.client.edge;

import io.configd.distribution.wire.ChainAttestation;
import io.configd.distribution.wire.EdgeFrame;

import java.security.KeyPair;
import java.security.Signature;

/** Frames a conforming serving node signs for a full_chain_verify watch, for the mock servers of this suite. */
final class FullChainServerFrames {

    private FullChainServerFrames() {
    }

    /**
     * The W8-4d coverage statement an honest server sends right after {@code WATCH_CREATED}: it covers exactly
     * {@code gids} (ascending) for the watch whose random {@code watch_id} is {@code wid}, at topology epoch 1.
     */
    static EdgeFrame.WatchSnapshotChunk coverage(KeyPair key, long wid, int... gids) throws Exception {
        Signature sig = Signature.getInstance("Ed25519");
        sig.initSign(key.getPrivate());
        sig.update(ChainAttestation.SignedCoverage.signingPayload(1L, gids, wid));
        return new EdgeFrame.WatchSnapshotChunk(wid, ChainAttestation.COVERAGE_CHUNK_GID,
                ChainAttestation.COVERAGE_CHUNK_INDEX, new ChainAttestation.SignedCoverage(gids, sig.sign()).encodeValue());
    }
}
