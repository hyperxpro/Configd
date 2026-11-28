package io.configd.distribution.fanout;

import io.configd.distribution.CommitNotification;
import io.configd.distribution.wire.ChainAttestation;
import io.configd.store.ConfigDelta;
import io.configd.store.ConfigMutation;
import io.configd.store.ConfigSigner;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link ServingNodeSigner}: verify the leader signature before re-signing, and cache the deterministic result. */
class ServingNodeSignerTest {

    private static CommitNotification signed(ConfigSigner leader, long seq, String value, long epoch)
            throws GeneralSecurityException {
        List<ConfigMutation> m = List.of(new ConfigMutation.Put("/k", value.getBytes(StandardCharsets.UTF_8)));
        byte[] nonce = ByteBuffer.allocate(8).putLong(seq).array();
        ConfigDelta unsigned = new ConfigDelta(seq - 1, seq, m, null, epoch, nonce);
        return new CommitNotification(seq, 10L, new ConfigDelta(seq - 1, seq, m,
                leader.sign(unsigned.signingPayload()), epoch, nonce));
    }

    @Test
    void reSignsAVerifiedDeltaAndServesTheCachedSignatureAfterwards() throws Exception {
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        ConfigSigner key = new ConfigSigner(kp);
        ServingNodeSigner s = new ServingNodeSigner(key);
        CommitNotification cn = signed(key, 5, "v", 5);
        ConfigDelta first = s.shardBound(2, 1, cn);
        assertTrue(key.verify(ChainAttestation.shardBoundPayload(2, 1, 10L, first), first.signature()));
        assertSame(first, s.shardBound(2, 1, cn), "a second connection gets the cached re-signature");
        assertNotSame(first, s.shardBound(3, 1, cn), "keyed by gid");
        assertNotSame(s.shardBound(2, 1, cn), s.shardBound(2, 2, cn), "keyed by topology epoch");
    }

    @Test
    void aReusedSeqWithADifferentDeltaIsNeverServedTheStaleSignature() throws Exception {
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        ConfigSigner key = new ConfigSigner(kp);
        ServingNodeSigner s = new ServingNodeSigner(key);
        ConfigDelta before = s.shardBound(0, 1, signed(key, 7, "before-restore", 7));
        ConfigDelta after = s.shardBound(0, 1, signed(key, 7, "after-restore", 7));
        assertTrue(key.verify(ChainAttestation.shardBoundPayload(0, 1, 10L, after), after.signature()));
        assertTrue(!java.util.Arrays.equals(before.signature(), after.signature()));
    }

    @Test
    void refusesUnsignedEpochZeroAndForeignlySignedDeltas() throws Exception {
        ConfigSigner key = new ConfigSigner(KeyPairGenerator.getInstance("Ed25519").generateKeyPair());
        ConfigSigner foreign = new ConfigSigner(KeyPairGenerator.getInstance("Ed25519").generateKeyPair());
        ServingNodeSigner s = new ServingNodeSigner(key);
        CommitNotification unsigned = new CommitNotification(1, 1L, new ConfigDelta(0, 1,
                List.of(new ConfigMutation.Delete("/k"))));
        assertThrows(GeneralSecurityException.class, () -> s.shardBound(0, 1, unsigned));
        assertThrows(GeneralSecurityException.class, () -> s.shardBound(0, 1, signed(key, 1, "v", 0)),
                "a signature on an epoch-0 delta is not a shape production emits");
        assertThrows(GeneralSecurityException.class, () -> s.shardBound(0, 1, signed(foreign, 1, "v", 1)));
        byte[] statement = {1, 2, 3};
        assertArrayEquals(key.sign(statement), s.sign(statement), "statements use the same deterministic key");
    }
}
