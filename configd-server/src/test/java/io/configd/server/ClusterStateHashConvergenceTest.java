package io.configd.server;

import io.configd.raft.ProposalResult;
import io.configd.raft.ProposeOutcome;
import io.configd.raft.RaftNode;
import io.configd.raft.RaftRole;
import io.configd.replication.MultiRaftDriver;
import io.configd.store.CommandCodec;
import io.configd.store.SigningKeyStore;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The restore-conformance invariant on a live cluster: every node reports the same
 * {@code configd_state_machine_hash}, including a node whose state arrived by InstallSnapshot rather than
 * by replaying the log, and each node's hash equals {@code sha256(snapshot()[12:])}, the value
 * {@code ops/scripts/restore-conformance-check.sh} computes over a snapshot file. The keys include a set
 * whose {@code hashCode()}s collide, the case where HAMT iteration order depends on history.
 */
@Timeout(300) // hang detection only; every phase bounds itself with a deadline-poll
class ClusterStateHashConvergenceTest {

    private static final int NODES = 3;
    private static final long STABILIZE_MS = 60_000;
    private static final long REPLICATE_MS = 45_000;
    private static final long POLL_MS = 50;

    private static final String[] PROPS = {
            "configd.raft.encryption.enabled",
            "configd.raft.shardCount",
            "configd.raft.electionTimeoutMinMs",
            "configd.raft.electionTimeoutMaxMs",
            "configd.raft.heartbeatIntervalMs",
            "configd.raft.netty.workerThreads",
            "configd.raft.autobalance.enabled",
    };
    private final Map<String, String> saved = new HashMap<>();
    private final List<ConfigdServer> running = new ArrayList<>();

    @BeforeEach
    void setPosture() {
        for (String p : PROPS) {
            saved.put(p, System.getProperty(p));
        }
        System.setProperty("configd.raft.encryption.enabled", "false");
        System.setProperty("configd.raft.shardCount", "1");
        System.setProperty("configd.raft.electionTimeoutMinMs", "1500");
        System.setProperty("configd.raft.electionTimeoutMaxMs", "3000");
        System.setProperty("configd.raft.heartbeatIntervalMs", "100");
        System.setProperty("configd.raft.netty.workerThreads", "1");
        System.setProperty("configd.raft.autobalance.enabled", "false");
    }

    @AfterEach
    void tearDown() {
        for (ConfigdServer s : running) {
            try {
                s.shutdown();
            } catch (RuntimeException ignored) {
            }
        }
        running.clear();
        for (String p : PROPS) {
            String v = saved.get(p);
            if (v == null) {
                System.clearProperty(p);
            } else {
                System.setProperty(p, v);
            }
        }
    }

    @Test
    void everyNodeIncludingASnapshotRestoredOneReportsTheSameStateHash(@TempDir Path root) throws Exception {
        Path signingKey = root.resolve("secrets").resolve("signing-key.bin");
        Files.createDirectories(signingKey.getParent());
        SigningKeyStore.loadOrCreate(signingKey);
        int[] ports = reserveDistinctPorts(NODES);
        ServerConfig[] configs = new ServerConfig[NODES];
        ConfigdServer[] servers = new ConfigdServer[NODES];
        for (int i = 0; i < NODES; i++) {
            configs[i] = nodeConfig(i, ports, root.resolve("node-" + i), signingKey);
            servers[i] = ConfigdServer.start(configs[i]);
            running.add(servers[i]);
        }

        int leader = awaitStableLeader(servers, -1);
        assertTrue(leader >= 0, "the cluster must elect a stable leader");
        int lagging = (leader + 1) % NODES;

        commit(servers, -1, "warm/up", "v0");
        servers[lagging].shutdown();
        running.remove(servers[lagging]);

        // Colliding keys written, one deleted and re-put so the leader's HAMT order reflects history.
        for (String k : List.of("Aa", "BB", "AaAa", "AaBB", "BBAa", "BBBB", "cfg/�", "cfg/😀")) {
            commit(servers, lagging, k, "v:" + k);
        }
        commitDelete(servers, lagging, "Aa");
        commit(servers, lagging, "Aa", "v:Aa-again");

        // Compact the leader's log past everything the lagging node holds, so it can only catch up from
        // a snapshot.
        int current = awaitStableLeader(servers, lagging);
        MultiRaftDriver leaderDriver = servers[current].driver();
        assertTrue(leaderDriver.ownerExecutor(0).submit(() -> leaderDriver.getGroup(0).triggerSnapshot())
                .get(10, TimeUnit.SECONDS), "the leader must take a snapshot");

        ConfigdServer rejoined = ConfigdServer.start(configs[lagging]);
        servers[lagging] = rejoined;
        running.add(rejoined);
        long committed = commit(servers, -1, "after/rejoin", "v1");
        assertTrue(awaitUntil(() -> appliedIndex(rejoined) >= committed),
                "the lagging node must catch up to " + committed + " (got " + appliedIndex(rejoined) + ")");
        long rejoinedSnapshotIndex = onOwner(rejoined, node -> node.log().snapshotIndex());
        assertTrue(rejoinedSnapshotIndex > 0, "the lagging node must have been restored from a snapshot");

        String expected = servers[current].stateMachine().stateMachineHashHex();
        for (int i = 0; i < NODES; i++) {
            ConfigdServer s = servers[i];
            assertEquals(expected, s.stateMachine().stateMachineHashHex(), "node " + i + "'s state hash");
            byte[] snap = onOwner(s, node -> s.stateMachine().snapshot());
            assertEquals(sha256HexOfPayload(snap), s.stateMachine().stateMachineHashHex(),
                    "node " + i + ": hash == sha256(snapshot()[12:]), the restore-conformance check");
        }
    }

    private interface OwnerCall<T> {
        T call(RaftNode node);
    }

    private static <T> T onOwner(ConfigdServer s, OwnerCall<T> call) throws Exception {
        MultiRaftDriver d = s.driver();
        return d.ownerExecutor(0).submit(() -> call.call(d.getGroup(0))).get(10, TimeUnit.SECONDS);
    }

    private long commit(ConfigdServer[] servers, int excluded, String key, String value) throws Exception {
        return propose(servers, excluded, CommandCodec.encodePut(key, value.getBytes(StandardCharsets.UTF_8)), key);
    }

    private long commitDelete(ConfigdServer[] servers, int excluded, String key) throws Exception {
        return propose(servers, excluded, CommandCodec.encodeDelete(key), "delete " + key);
    }

    /** Proposes on the current leader, retrying across leadership changes, until every live node applied it. */
    private long propose(ConfigdServer[] servers, int excluded, byte[] cmd, String what) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(REPLICATE_MS);
        long committed = -1;
        while (System.nanoTime() < deadline && committed < 0) {
            int leader = leaderFor(servers, excluded);
            if (leader < 0) {
                Thread.sleep(POLL_MS);
                continue;
            }
            MultiRaftDriver driver = servers[leader].driver();
            long before = appliedIndex(servers[leader]);
            ProposeOutcome outcome;
            try {
                outcome = driver.ownerExecutor(0).submit(() -> driver.propose(0, cmd)).get(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                Thread.sleep(POLL_MS);
                continue;
            }
            if (outcome.result() != ProposalResult.ACCEPTED) {
                Thread.sleep(POLL_MS);
                continue;
            }
            while (System.nanoTime() < deadline) {
                long now = appliedIndex(servers[leader]);
                if (now > before) {
                    committed = now;
                    break;
                }
                Thread.sleep(POLL_MS);
            }
        }
        assertTrue(committed > 0, "'" + what + "' did not commit in time");
        final long target = committed;
        for (int i = 0; i < servers.length; i++) {
            if (i == excluded) {
                continue;
            }
            ConfigdServer s = servers[i];
            assertTrue(awaitUntil(() -> appliedIndex(s) >= target), "node " + i + " did not apply " + what);
        }
        return committed;
    }

    private static long appliedIndex(ConfigdServer server) {
        RaftNode node = server.driver().getGroup(0);
        return node == null ? -1 : node.monitorView().lastApplied();
    }

    private static int leaderFor(ConfigdServer[] servers, int excluded) {
        int leader = -1;
        for (int i = 0; i < servers.length; i++) {
            if (i == excluded) {
                continue;
            }
            RaftNode node = servers[i].driver().getGroup(0);
            if (node != null && node.monitorView().role() == RaftRole.LEADER) {
                if (leader >= 0) {
                    return -1;
                }
                leader = i;
            }
        }
        return leader;
    }

    private static int awaitStableLeader(ConfigdServer[] servers, int excluded) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STABILIZE_MS);
        int candidate = -1;
        int stable = 0;
        while (System.nanoTime() < end) {
            int leader = leaderFor(servers, excluded);
            if (leader >= 0 && leader == candidate) {
                if (++stable >= 10) {
                    return leader;
                }
            } else {
                candidate = leader;
                stable = (leader >= 0) ? 1 : 0;
            }
            Thread.sleep(POLL_MS);
        }
        return -1;
    }

    private static boolean awaitUntil(BooleanSupplier cond) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(REPLICATE_MS);
        while (System.nanoTime() < end) {
            if (cond.getAsBoolean()) {
                return true;
            }
            Thread.sleep(POLL_MS);
        }
        return cond.getAsBoolean();
    }

    private static String sha256HexOfPayload(byte[] snapshot) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(Arrays.copyOfRange(snapshot, 12, snapshot.length)));
    }

    private ServerConfig nodeConfig(int nodeId, int[] bindPorts, Path dataDir, Path signingKey) {
        StringBuilder peers = new StringBuilder();
        StringBuilder peerAddrs = new StringBuilder();
        for (int j = 0; j < NODES; j++) {
            if (j == nodeId) {
                continue;
            }
            if (peers.length() > 0) {
                peers.append(',');
                peerAddrs.append(',');
            }
            peers.append(j);
            peerAddrs.append(j).append("=127.0.0.1:").append(bindPorts[j]);
        }
        return ServerConfig.parse(new String[]{
                "--node-id", Integer.toString(nodeId),
                "--data-dir", dataDir.toString(),
                "--peers", peers.toString(),
                "--peer-addresses", peerAddrs.toString(),
                "--bind-port", Integer.toString(bindPorts[nodeId]),
                "--api-port", "0",
                "--signing-key-file", signingKey.toString(),
        });
    }

    private static int[] reserveDistinctPorts(int n) throws Exception {
        ServerSocket[] socks = new ServerSocket[n];
        int[] ports = new int[n];
        try {
            for (int i = 0; i < n; i++) {
                socks[i] = new ServerSocket(0);
                ports[i] = socks[i].getLocalPort();
            }
        } finally {
            for (ServerSocket s : socks) {
                if (s != null) {
                    s.close();
                }
            }
        }
        return ports;
    }
}
