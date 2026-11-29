package io.configd.store;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static io.configd.store.FrozenStateMachineSnapshotFixtures.EXPECTED_SEQUENCE;
import static io.configd.store.FrozenStateMachineSnapshotFixtures.EXPECTED_STATE;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Cross-release compatibility of the {@link ConfigStateMachine#snapshot()} body, frozen at 1.0: it is the
 * state-machine payload inside every Raft snapshot blob and InstallSnapshot, and the bytes
 * {@code ops/scripts/restore-conformance-check.sh} hashes. The checked-in
 * {@code state-machine-snapshot-fixtures/v1/} bytes are what 1.0 writes, produced once by
 * {@link FrozenStateMachineSnapshotFixtures#main}; they are never regenerated or edited.
 *
 * <p>(a) each fixture restores to the exact recorded state, and the restored node's
 * {@code configd_state_machine_hash} equals {@code sha256(fixture[12:])} (the restore-conformance check);
 * (b) current code, given the same history, writes the same bytes. Once a new snapshot version exists,
 * (b) applies to the version current code writes.
 */
class StateMachineSnapshotWireCompatTest {

    /** Signed deltas carried forward in the trailer: one per mutating command. */
    private static long expectedEpoch(String posture) {
        return posture.equals("signed") ? 8 : 0;
    }

    @ParameterizedTest
    @ValueSource(strings = {"unsigned", "signed"})
    void v1SnapshotRestoresToTheExactRecordedState(String posture) {
        byte[] fixture = FrozenStateMachineSnapshotFixtures.read(posture);

        ConfigStateMachine restored = new ConfigStateMachine(new VersionedConfigStore());
        restored.restoreSnapshot(fixture);

        ConfigSnapshot snap = restored.store().snapshot();
        assertEquals(EXPECTED_STATE.size(), snap.size(), "no key more, no key less");
        for (Map.Entry<String, byte[]> e : EXPECTED_STATE.entrySet()) {
            assertNotNull(snap.get(e.getKey()), "missing " + e.getKey());
            assertArrayEquals(e.getValue(), snap.get(e.getKey()), "value of " + e.getKey());
        }
        assertEquals(EXPECTED_SEQUENCE, restored.sequenceCounter());
        assertEquals(expectedEpoch(posture), restored.signingEpoch(), "signingEpoch from the TLV trailer");
        assertEquals(ConfigStateMachineCanonicalSnapshotTest.sha256HexOfPayload(fixture),
                restored.stateMachineHashHex(), "restore-conformance: live hash == sha256(snapshot[12:])");
        assertArrayEquals(fixture, restored.snapshot(), "a restored node re-snapshots the identical bytes");
    }

    @ParameterizedTest
    @ValueSource(strings = {"unsigned", "signed"})
    void currentCodeStillWritesTheV1Bytes(String posture) {
        assertArrayEquals(FrozenStateMachineSnapshotFixtures.read(posture),
                FrozenStateMachineSnapshotFixtures.build(posture).snapshot(),
                "state-machine snapshot drift (" + posture + "): revert, or introduce a new snapshot version"
                        + " (never edit v1)");
    }
}
