package io.configd.raft;

import io.configd.common.NodeId;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cross-release compatibility of the {@code RCFG} config-change encoding, frozen at 1.0: it is replicated
 * and persisted as a WAL command and carried in every snapshot's cluster config. The checked-in
 * {@code config-change-fixtures/v1/} bytes are what 1.0 writes, produced once by
 * {@link FrozenConfigChangeFixtures#main}; they are never regenerated or edited.
 *
 * <p>(a) every fixture decodes to its exact configuration; (b) current code still writes the same bytes.
 * Once a new encoding version exists, (b) applies to the version current code writes.
 */
class ConfigChangeWireCompatTest {

    @TestFactory
    List<DynamicTest> v1FixturesDecodeToTheExactConfiguration() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Map.Entry<String, ClusterConfig> e : FrozenConfigChangeFixtures.FIXTURES.entrySet()) {
            tests.add(DynamicTest.dynamicTest(e.getKey(), () -> {
                byte[] fixture = FrozenConfigChangeFixtures.read(e.getKey());
                assertTrue(RaftNode.isConfigChangeEntry(fixture), "the RCFG magic marks it as a config change");
                ClusterConfig decoded = RaftNode.deserializeConfigChange(fixture);
                assertEquals(e.getValue(), decoded);
                assertEquals(e.getValue().isJoint(), decoded.isJoint());
            }));
        }
        return tests;
    }

    @TestFactory
    List<DynamicTest> currentCodeStillWritesTheV1Bytes() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Map.Entry<String, ClusterConfig> e : FrozenConfigChangeFixtures.FIXTURES.entrySet()) {
            tests.add(DynamicTest.dynamicTest(e.getKey(), () -> assertArrayEquals(
                    FrozenConfigChangeFixtures.read(e.getKey()), RaftNode.serializeConfigChange(e.getValue()),
                    "config-change encoding drift for " + e.getKey()
                            + ": revert, or introduce a new encoding version (never edit v1)")));
        }
        return tests;
    }

    @Test
    void theFixturesHoldTheDocumentedVoters() {
        assertEquals(Set.of(NodeId.of(1), NodeId.of(2), NodeId.of(3)),
                RaftNode.deserializeConfigChange(FrozenConfigChangeFixtures.read("simple.bin")).voters());
        ClusterConfig joint = RaftNode.deserializeConfigChange(FrozenConfigChangeFixtures.read("joint.bin"));
        assertEquals(Set.of(NodeId.of(1), NodeId.of(2), NodeId.of(3)), joint.voters());
        assertEquals(Set.of(NodeId.of(3), NodeId.of(4), NodeId.of(5)), joint.newVoters());
    }
}
