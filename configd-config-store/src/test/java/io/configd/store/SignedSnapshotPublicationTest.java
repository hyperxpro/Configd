package io.configd.store;

import io.configd.common.Clock;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link ConfigStateMachine#signedSnapshot()} publishes the store version and the signing epoch of the delta that
 * produced it as one pair, after every mutating apply and every snapshot install (the W8-4b base epoch source).
 */
class SignedSnapshotPublicationTest {

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void eachApplyPublishesItsVersionWithTheEpochItWasSignedAt() throws Exception {
        ConfigStateMachine sm = new ConfigStateMachine(new VersionedConfigStore(), Clock.system(),
                new ConfigSigner(KeyPairGenerator.getInstance("Ed25519").generateKeyPair()));
        assertEquals(0L, sm.signedSnapshot().snapshot().version());
        assertEquals(0L, sm.signedSnapshot().signingEpoch());
        sm.apply(1, 1, CommandCodec.encodePut("/a", bytes("1")));
        sm.apply(2, 1, CommandCodec.encodeDelete("/a"));
        sm.apply(3, 1, CommandCodec.encodeBatch(java.util.List.of(new ConfigMutation.Put("/b", bytes("2")))));
        ConfigStateMachine.SignedSnapshot s = sm.signedSnapshot();
        assertEquals(3L, s.snapshot().version());
        assertEquals(sm.lastEpoch(), s.signingEpoch(), "the epoch of the delta that produced version 3");
        assertEquals(3L, s.signingEpoch());
    }

    @Test
    void aSnapshotInstallPublishesTheCarriedForwardEpoch() throws Exception {
        ConfigSigner key = new ConfigSigner(KeyPairGenerator.getInstance("Ed25519").generateKeyPair());
        ConfigStateMachine leader = new ConfigStateMachine(new VersionedConfigStore(), Clock.system(), key);
        for (int i = 1; i <= 4; i++) {
            leader.apply(i, 1, CommandCodec.encodePut("/k" + i, bytes("v")));
        }
        ConfigStateMachine follower = new ConfigStateMachine(new VersionedConfigStore(), Clock.system(), key);
        follower.restoreSnapshot(leader.snapshot());
        assertEquals(4L, follower.signedSnapshot().snapshot().version());
        assertEquals(4L, follower.signedSnapshot().signingEpoch(), "never 0 for a non-empty signed shard");
    }
}
