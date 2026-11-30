package io.configd.server;

import io.configd.raft.CommitOutcome;
import io.configd.raft.ProposalResult;
import io.configd.raft.ProposeOutcome;
import io.configd.raft.RaftLog;
import io.configd.raft.RaftNode;
import io.configd.raft.RaftRole;
import io.configd.replication.MultiRaftDriver;
import io.configd.store.CommandCodec;
import io.configd.store.ConfigStateMachine;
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
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The restore-conformance invariant on a live cluster: every node reports the same
 * {@code configd_state_machine_hash}, including a node whose state arrived by InstallSnapshot rather than
 * by replaying the log, and each node's hash equals {@code sha256(snapshot()[12:])}, the value
 * {@code ops/scripts/restore-conformance-check.sh} computes over a snapshot file. The keys include a set
 * whose {@code hashCode()}s collide, the case where HAMT iteration order depends on history.
 * <p>
 * The hashes are compared at a common applied index: each node's hash, applied index and contents are
 * read together on its owner thread, and the comparison waits until every node has applied the same
 * prefix. Two nodes that applied the same committed prefix must hold the same state; nodes read at
 * different indexes may legitimately differ, because the hash covers the signing epoch and every
 * mutating entry, even a repeated put of an unchanged value, advances it.
 */
@Timeout(300) // hang detection only; every phase bounds itself with a deadline-poll
class ClusterStateHashConvergenceTest {

    private static final int NODES = 3;
    private static final long STABILIZE_MS = 60_000;
    private static final long REPLICATE_MS = 45_000;
    /** How long one accepted proposal may stay undecided before it is proposed again. */
    private static final long ATTEMPT_MS = 10_000;
    private static final long POLL_MS = 50;
    /** Above the server's 256 KiB maxBatchBytes, so an AppendEntries batch never carries it after another entry. */
    private static final int LARGE_VALUE_BYTES = 320 * 1024;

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
    /** Every proposal attempt and its fate, printed with a failure. */
    private final List<String> proposals = new ArrayList<>();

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

        // Any elected leader will do: the lagging node only has to miss writes, and propose() follows the
        // leadership wherever it moves.
        int leader = awaitLeader(servers);
        assertTrue(leader >= 0, "the cluster must elect a leader");
        int lagging = (leader + 1) % NODES;

        commit(servers, -1, "warm/up", "v0");
        servers[lagging].shutdown();
        running.remove(servers[lagging]);

        // Colliding keys written, one deleted and re-put so the leader's HAMT order reflects history.
        for (String k : List.of("Aa", "BB", "AaAa", "AaBB", "BBAa", "BBBB", "cfg/�", "cfg/😀")) {
            commit(servers, lagging, k, "v:" + k);
        }
        // The leaders keep queueing AppendEntries to the stopped node, and the transport delivers them when it
        // returns, so it could rebuild its whole log from them. It cannot get past this entry that way. A frame
        // to a peer that never answers starts at a fixed prevLogIndex: the last index the node acknowledged, for
        // the leader it stopped under, or a later leader's election index, whose next entry is that leader's
        // no-op. A batch always carries its first entry but stops before one that would exceed maxBatchBytes
        // (256 KiB), and this entry follows small ones, so no queued frame carries it.
        propose(servers, lagging, CommandCodec.encodePut("blob/large", new byte[LARGE_VALUE_BYTES]), "blob/large");
        commitDelete(servers, lagging, "Aa");
        commit(servers, lagging, "Aa", "v:Aa-again");

        // Compact every live node's log past everything the lagging node holds, so whichever of them
        // leads when it rejoins, it can only catch up from a snapshot.
        for (int i = 0; i < NODES; i++) {
            if (i != lagging) {
                assertTrue(onOwner(servers[i], RaftNode::triggerSnapshot), "node " + i + " must take a snapshot");
            }
        }

        ConfigdServer rejoined = ConfigdServer.start(configs[lagging]);
        servers[lagging] = rejoined;
        running.add(rejoined);
        long committed = commit(servers, -1, "after/rejoin", "v1");
        long rejoinedSnapshotIndex = onOwner(rejoined, node -> node.log().snapshotIndex());
        assertTrue(rejoinedSnapshotIndex > 0, () -> "the lagging node (" + lagging
                + ") must have been restored from a snapshot" + diagnostics(servers, -1));

        List<NodeView> cut = awaitCommonAppliedIndex(servers, committed);
        assertTrue(cut != null, () -> "the nodes never applied the same index at or past " + committed
                + diagnostics(servers, -1));
        String expected = cut.get(0).hash();
        for (NodeView v : cut) {
            assertEquals(expected, v.hash(), () -> "node " + v.node() + "'s state hash at applied index "
                    + v.lastApplied() + " (lagging node " + lagging + ")" + diagnostics(cut));
            assertEquals(v.snapshotPayloadHash(), v.hash(), () -> "node " + v.node()
                    + ": hash == sha256(snapshot()[12:]), the restore-conformance check" + diagnostics(cut));
        }
    }

    /** One node's state, read in a single owner-thread task so every field describes the same applied index. */
    private record NodeView(int node, RaftRole role, long term, long commitIndex, long lastApplied, long lastIndex,
                            long snapshotIndex, long signingEpoch, long sequence, String hash,
                            String snapshotPayloadHash, Map<String, String> contents) {

        @Override
        public String toString() {
            return "node " + node + ": role=" + role + " term=" + term + " commit=" + commitIndex
                    + " applied=" + lastApplied + " lastIndex=" + lastIndex + " snapshotIndex=" + snapshotIndex
                    + " signingEpoch=" + signingEpoch + " sequence=" + sequence + " hash=" + hash
                    + "\n    contents=" + contents;
        }
    }

    private static NodeView view(int index, ConfigdServer s) throws Exception {
        ConfigStateMachine sm = s.stateMachine();
        return onOwner(s, node -> {
            RaftLog log = node.log();
            Map<String, String> contents = new TreeMap<>();
            sm.store().snapshot().data().forEach((k, v) ->
                    contents.put(k, render(v.value()) + "@" + v.version()));
            return new NodeView(index, node.role(), node.currentTerm(), log.commitIndex(), log.lastApplied(),
                    log.lastIndex(), log.snapshotIndex(), sm.signingEpoch(), sm.sequenceCounter(),
                    sm.stateMachineHashHex(), sha256HexOfPayload(sm.snapshot()), contents);
        });
    }

    private static String render(byte[] value) {
        return value.length <= 64 ? new String(value, StandardCharsets.UTF_8) : "<" + value.length + " bytes>";
    }

    private static List<NodeView> viewsOf(ConfigdServer[] servers, int excluded) throws Exception {
        List<NodeView> views = new ArrayList<>();
        for (int i = 0; i < servers.length; i++) {
            if (i != excluded) {
                views.add(view(i, servers[i]));
            }
        }
        return views;
    }

    /**
     * Polls until every node has applied the same index, at or past {@code floor}, and returns those views;
     * null if that never happens within the replication budget.
     */
    private static List<NodeView> awaitCommonAppliedIndex(ConfigdServer[] servers, long floor) throws Exception {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(REPLICATE_MS);
        do {
            List<NodeView> views = viewsOf(servers, -1);
            long applied = views.get(0).lastApplied();
            if (applied >= floor && views.stream().allMatch(v -> v.lastApplied() == applied)) {
                return views;
            }
            Thread.sleep(POLL_MS);
        } while (System.nanoTime() < end);
        return null;
    }

    /** Failure diagnostics read fresh from every live node; never throws, so it cannot mask the failure. */
    private String diagnostics(ConfigdServer[] servers, int excluded) {
        try {
            return diagnostics(viewsOf(servers, excluded));
        } catch (Exception e) {
            return diagnostics(List.of()) + "\n  node state unavailable: " + e;
        }
    }

    private String diagnostics(List<NodeView> views) {
        StringBuilder sb = new StringBuilder("\n  proposals:");
        for (String p : proposals) {
            sb.append("\n    ").append(p);
        }
        for (NodeView v : views) {
            sb.append("\n  ").append(v);
        }
        return sb.toString();
    }

    private interface OwnerCall<T> {
        T call(RaftNode node) throws Exception;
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

    /**
     * Proposes on the current leader until the entry is known to have committed, then waits until every live
     * node applied it; returns the entry's index. The outcome is the entry's own, from the same
     * {@code whenCommitOutcome} registration the write path uses, never "the applied index moved". The propose
     * task is awaited for the whole budget: a task that timed out would still run on the owner later, beside
     * the retry. An accepted entry still undecided after {@link #ATTEMPT_MS}, typically because its leader was
     * deposed before it committed, is proposed again and may then commit twice, which the common-applied-index
     * comparison tolerates.
     */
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
            CompletableFuture<CommitOutcome> fate = new CompletableFuture<>();
            ProposeOutcome outcome;
            try {
                outcome = driver.ownerExecutor(0).submit(() -> {
                    ProposeOutcome o = driver.propose(0, cmd);
                    if (o.result() == ProposalResult.ACCEPTED) {
                        driver.getGroup(0).whenCommitOutcome(o.index(), o.term(), fate::complete);
                    }
                    return o;
                }).get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                proposals.add("'" + what + "' on node " + leader + ": propose task did not run in time");
                break;
            }
            if (outcome.result() != ProposalResult.ACCEPTED) {
                proposals.add("'" + what + "' on node " + leader + ": " + outcome.result());
                Thread.sleep(POLL_MS);
                continue;
            }
            long wait = Math.min(TimeUnit.MILLISECONDS.toNanos(ATTEMPT_MS), deadline - System.nanoTime());
            CommitOutcome result;
            try {
                result = fate.get(Math.max(1, wait), TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                proposals.add("'" + what + "' on node " + leader + " at " + outcome.index() + "/t" + outcome.term()
                        + ": undecided");
                continue;
            }
            proposals.add("'" + what + "' on node " + leader + " at " + outcome.index() + "/t" + outcome.term()
                    + ": " + result.kind());
            if (result.kind() == CommitOutcome.Kind.COMMITTED) {
                committed = outcome.index();
            }
        }
        assertTrue(committed > 0, () -> "'" + what + "' did not commit in time" + diagnostics(servers, excluded));
        final long target = committed;
        for (int i = 0; i < servers.length; i++) {
            if (i == excluded) {
                continue;
            }
            ConfigdServer s = servers[i];
            int node = i;
            assertTrue(awaitUntil(() -> appliedIndex(s) >= target), () -> "node " + node + " did not apply " + what
                    + " at " + target + diagnostics(servers, excluded));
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

    private static int awaitLeader(ConfigdServer[] servers) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STABILIZE_MS);
        while (System.nanoTime() < end) {
            int leader = leaderFor(servers, -1);
            if (leader >= 0) {
                return leader;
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
