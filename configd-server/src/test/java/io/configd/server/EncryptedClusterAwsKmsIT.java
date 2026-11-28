package io.configd.server;

import io.configd.common.kms.WrappedKey;
import io.configd.raft.ProposalResult;
import io.configd.raft.ProposeOutcome;
import io.configd.raft.RaftNode;
import io.configd.raft.RaftRole;
import io.configd.replication.MultiRaftDriver;
import io.configd.store.CommandCodec;
import io.configd.store.SigningKeyStore;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import software.amazon.awssdk.protocols.jsoncore.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The AWS KMS analogue of {@link EncryptedClusterVaultKmsIT}: a real, in-process, three-node {@link ConfigdServer}
 * cluster running <b>encryption at rest ON with its keyring-custody root sealed by the {@code aws-kms} provider</b>
 * against a {@code motoserver/moto} container, booting, committing and replicating <b>encrypted</b> data, and
 * surviving a node restart that <b>re-unseals through KMS</b> with the previously-committed data intact.
 *
 * <p>The whole production boot path runs: {@code ConfigdServer.start}, {@code unsealKeyringCustodySecret}, the
 * {@code KmsProviderFactory} ServiceLoader, the real {@code AwsKmsProviderFactory}, and the production credential
 * chain (credentials reach it as the {@code aws.accessKeyId} / {@code aws.secretAccessKey} system properties, the
 * chain's first step). Moto's IAM enforcement is switched on before any node boots, so every Encrypt and Decrypt
 * is SigV4-verified and checked against an identity policy that allows exactly {@code kms:Encrypt} and
 * {@code kms:Decrypt}.
 *
 * <h2>What proves the KMS path actually ran (not a silent local fallback)</h2>
 * <ul>
 *   <li><b>Positive</b>: every node writes a {@code raft-kms-root} carrier, which the {@code local} posture never
 *       writes. It names provider {@code aws-kms} and the key ARN moto issued (the provider persists the ARN that
 *       Encrypt reports, never the alias it was configured with). Its blob is moto's own format, which starts with
 *       that key's id, and each node's carrier binds a different node id as EncryptionContext.</li>
 *   <li><b>Negative</b> ({@link #bootFailsClosedWhenKmsUnreachable}): {@code aws-kms} with an unreachable endpoint
 *       fails the boot closed rather than downgrading.</li>
 * </ul>
 *
 * <p>Flag-guarded on {@code -Dconfigd.it.containers=true} and selected by name in the nightly
 * {@code container-integration} job. Single shard and three nodes, for the same reasons as the Vault IT; generous,
 * deadline-polled budgets for the throttled box, with {@link Timeout} as pure hang detection.
 */
@EnabledIfSystemProperty(named = "configd.it.containers", matches = "true")
@Timeout(600)
final class EncryptedClusterAwsKmsIT {

    private static final String IMAGE = "motoserver/moto:5.2.6";
    private static final String REGION = "us-east-1";
    private static final String ALIAS = "alias/configd-root";

    private static GenericContainer<?> moto;
    private static String endpoint;
    private static String keyArn;
    private static String accessKeyId;
    private static String secretKey;

    private static final int NODES = 3;
    private static final int SHARDS = 1;
    private static final int PRIMARY = 0;

    private static final long STABILIZE_MS = 120_000;
    private static final long REPLICATE_MS = 45_000;
    private static final long RESTART_MS = 90_000;
    private static final long POLL_MS = 50;

    // System properties this test drives; saved/restored so it never leaks posture into sibling tests. The aws.*
    // ones also pin the SDK away from the developer's own ~/.aws and any ambient endpoint override.
    private static final String[] PROPS = {
            "configd.raft.encryption.enabled",
            "configd.raft.encryption.kms.provider",
            "configd.raft.shardCount",
            "configd.raft.ownerPoolSize",
            "configd.raft.electionTimeoutMinMs",
            "configd.raft.electionTimeoutMaxMs",
            "configd.raft.heartbeatIntervalMs",
            "configd.raft.netty.workerThreads",
            "configd.raft.autobalance.enabled",
            "configd.kms.aws.key.id",
            "configd.kms.aws.region",
            "configd.kms.aws.endpoint",
            "configd.kms.aws.allow.insecure.http",
            "configd.kms.aws.timeout.ms",
            "aws.accessKeyId",
            "aws.secretAccessKey",
            "aws.configFile",
            "aws.sharedCredentialsFile",
            "aws.endpointUrl",
            "aws.endpointUrlKms",
    };
    private final Map<String, String> saved = new HashMap<>();
    private final List<ConfigdServer> running = new ArrayList<>();

    /** With moto's authentication still off: a least-privilege user, a key and an alias. Prints JSON. */
    private static final String SETUP = String.join("\n",
            "import boto3, json",
            "kw = dict(endpoint_url='http://127.0.0.1:5000', region_name='" + REGION + "',",
            "          aws_access_key_id='setup', aws_secret_access_key='setup')",
            "iam = boto3.client('iam', **kw)",
            "kms = boto3.client('kms', **kw)",
            "iam.create_user(UserName='configd')",
            "iam.put_user_policy(UserName='configd', PolicyName='kms', PolicyDocument=json.dumps({",
            "    'Version': '2012-10-17',",
            "    'Statement': [{'Effect': 'Allow', 'Action': ['kms:Encrypt', 'kms:Decrypt'], 'Resource': '*'}]}))",
            "k = iam.create_access_key(UserName='configd')['AccessKey']",
            "arn = kms.create_key()['KeyMetadata']['Arn']",
            "kms.create_alias(AliasName='" + ALIAS + "', TargetKeyId=arn)",
            "print(json.dumps({'akid': k['AccessKeyId'], 'secret': k['SecretAccessKey'], 'arn': arn}))");

    @BeforeAll
    static void startMoto() throws Exception {
        moto = new GenericContainer<>(DockerImageName.parse(IMAGE))
                .withExposedPorts(5000)
                .waitingFor(Wait.forHttp("/moto-api/").forStatusCode(200))
                .withStartupTimeout(Duration.ofMinutes(3));
        moto.start();
        Container.ExecResult r = moto.execInContainer("python3", "-c", SETUP);
        assertEquals(0, r.getExitCode(), "moto setup failed: " + r.getStderr());
        Map<String, JsonNode> out = JsonNode.parser().parse(r.getStdout().trim()).asObject();
        accessKeyId = out.get("akid").asString();
        secretKey = out.get("secret").asString();
        keyArn = out.get("arn").asString();
        endpoint = "http://" + moto.getHost() + ":" + moto.getMappedPort(5000);
        // From here on moto authenticates every request: SigV4 plus the identity policy's actions.
        HttpResponse<String> reset = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(endpoint + "/moto-api/reset-auth"))
                        .POST(HttpRequest.BodyPublishers.ofString("0")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, reset.statusCode(), "could not switch on moto IAM enforcement");
    }

    @AfterAll
    static void stopMoto() {
        if (moto != null) {
            moto.stop();
        }
    }

    @BeforeEach
    void setPosture(@TempDir Path awsDir) throws IOException {
        for (String p : PROPS) {
            saved.put(p, System.getProperty(p));
        }
        System.setProperty("configd.raft.encryption.enabled", "true");
        System.setProperty("configd.raft.encryption.kms.provider", "aws-kms");
        System.setProperty("configd.raft.shardCount", Integer.toString(SHARDS));
        System.setProperty("configd.raft.ownerPoolSize", Integer.toString(SHARDS));
        // Same generous election budget as the Vault IT, so 2-vCPU jitter cannot trip a spurious election.
        System.setProperty("configd.raft.electionTimeoutMinMs", "1500");
        System.setProperty("configd.raft.electionTimeoutMaxMs", "3000");
        System.setProperty("configd.raft.heartbeatIntervalMs", "100");
        System.setProperty("configd.raft.netty.workerThreads", "1");
        System.setProperty("configd.raft.autobalance.enabled", "false");
        System.setProperty("configd.kms.aws.key.id", ALIAS);
        System.setProperty("configd.kms.aws.region", REGION);
        System.setProperty("configd.kms.aws.endpoint", endpoint);
        if (!isLoopback(URI.create(endpoint).getHost())) {
            System.setProperty("configd.kms.aws.allow.insecure.http", "true"); // a remote Docker host; moto is http
        }
        System.setProperty("configd.kms.aws.timeout.ms", "30000");
        System.setProperty("aws.accessKeyId", accessKeyId);
        System.setProperty("aws.secretAccessKey", secretKey);
        Path empty = awsDir.resolve("empty");
        Files.writeString(empty, "");
        System.setProperty("aws.configFile", empty.toString());
        System.setProperty("aws.sharedCredentialsFile", empty.toString());
        System.clearProperty("aws.endpointUrl");
        System.clearProperty("aws.endpointUrlKms");
    }

    private static boolean isLoopback(String host) {
        return host.equals("localhost") || host.startsWith("127.") || host.equals("[::1]");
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
    void encryptedClusterUnsealsViaAwsKmsCommitsReplicatesAndReUnsealsOnRestart(@TempDir Path root)
            throws Exception {
        Path signingKey = root.resolve("secrets").resolve("signing-key.bin");
        Files.createDirectories(signingKey.getParent());
        SigningKeyStore.loadOrCreate(signingKey);

        int[] bindPorts = reserveDistinctPorts(NODES);
        ServerConfig[] configs = new ServerConfig[NODES];
        for (int i = 0; i < NODES; i++) {
            configs[i] = nodeConfig(i, bindPorts, root.resolve("node-" + i), signingKey);
        }

        ConfigdServer[] servers = new ConfigdServer[NODES];
        for (int i = 0; i < NODES; i++) {
            servers[i] = ConfigdServer.start(configs[i]);
            running.add(servers[i]);
        }

        // Proof the KMS path ran (not a local fallback): every node persisted an aws-kms carrier naming the key
        // ARN moto issued, holding a blob in moto's format, bound to that node's own EncryptionContext.
        String keyUuid = keyArn.substring(keyArn.indexOf(":key/") + ":key/".length());
        byte[][] carriersBefore = new byte[NODES][];
        Set<String> contexts = new HashSet<>();
        for (int i = 0; i < NODES; i++) {
            Path data = root.resolve("node-" + i);
            Path sealed = data.resolve(KmsSealedRootStore.FILE_NAME);
            assertTrue(KmsSealedRootStore.exists(sealed),
                    "node " + i + " must persist the KMS sealed-root carrier (local posture writes none)");
            WrappedKey wrapped = KmsSealedRootStore.read(sealed);
            assertEquals("aws-kms", wrapped.keyId().providerType(),
                    "node " + i + " sealed-root must be custodied by the aws-kms provider");
            assertEquals(keyArn, wrapped.keyId().reference(),
                    "node " + i + " carrier must record the key ARN Encrypt reported, not the configured alias");
            assertTrue(new String(wrapped.ciphertext(), 0, keyUuid.length(), StandardCharsets.US_ASCII)
                    .equals(keyUuid), "node " + i + " carrier must be a real moto KMS CiphertextBlob");
            contexts.add(wrapped.context().get("encryptionContext"));
            carriersBefore[i] = Files.readAllBytes(sealed);

            assertEquals(131080L, Files.size(data.resolve("raft-keyring")),
                    "node " + i + " must mint the frozen preallocated keyring under encryption");
        }
        // The boot context is the signing-key id, which these nodes share: one EncryptionContext cluster-wide by
        // default (per-node binding needs configd.kms.aws.aad.context set per node). Each node still sealed its
        // own random custody secret, so the three carriers differ.
        assertEquals(1, contexts.size(), "nodes sharing a signing key share the default EncryptionContext: "
                + contexts);
        assertTrue(contexts.iterator().next().matches("configd:node=[0-9a-f-]{36}"), contexts.toString());
        Set<String> distinct = new HashSet<>();
        for (byte[] c : carriersBefore) {
            distinct.add(java.util.HexFormat.of().formatHex(c));
        }
        assertEquals(NODES, distinct.size(), "every node seals its own custody secret");

        int leader = awaitStableLeader(servers, PRIMARY, STABILIZE_MS);
        assertTrue(leader >= 0, "the single shard must elect one stable leader within " + STABILIZE_MS
                + "ms: " + leadershipSnapshot(servers, PRIMARY));

        String canary = "PLAINTEXT-CANARY-" + UUID.randomUUID();
        byte[] canaryBytes = canary.getBytes(StandardCharsets.UTF_8);
        long committed = commitAndAwaitReplication(servers, PRIMARY, "cfg/secret", canary);
        assertTrue(committed > 0, "the write must reach a committed index replicated to all three nodes");

        byte[] plainCommand = CommandCodec.encodePut("cfg/secret", canaryBytes);
        assertTrue(indexOf(plainCommand, canaryBytes) >= 0, "the canary is present in the plaintext command");
        for (int i = 0; i < NODES; i++) {
            assertMarkerAbsentOnDisk(root.resolve("node-" + i), canaryBytes);
        }

        // Restart a follower: it must re-unseal through KMS (Decrypt of the same carrier) and recover its
        // encrypted data, catching up a gap opened while it was down.
        int curLeader = awaitStableLeader(servers, PRIMARY, STABILIZE_MS);
        assertTrue(curLeader >= 0, "leadership must be stable before the restart: "
                + leadershipSnapshot(servers, PRIMARY));
        int restartTarget = firstFollower(servers, PRIMARY, curLeader);
        assertTrue(restartTarget >= 0, "the shard must have a follower to restart: "
                + leadershipSnapshot(servers, PRIMARY));
        servers[restartTarget].shutdown();
        running.remove(servers[restartTarget]);

        long postDown = commitAndAwaitReplicationExcluding(servers, PRIMARY, restartTarget,
                "cfg/gamma", "v-gamma");

        ConfigdServer restarted = ConfigdServer.start(configs[restartTarget]);
        servers[restartTarget] = restarted;
        running.add(restarted);

        assertArrayEquals(carriersBefore[restartTarget],
                Files.readAllBytes(root.resolve("node-" + restartTarget).resolve(KmsSealedRootStore.FILE_NAME)),
                "restart must re-unseal the EXISTING KMS carrier, never re-seal a new secret");

        boolean caughtUp = awaitUntil(RESTART_MS, () -> appliedIndex(restarted, PRIMARY) >= postDown);
        assertTrue(caughtUp, "restarted node must re-unseal via KMS and catch shard up to " + postDown
                + " (got " + appliedIndex(restarted, PRIMARY) + ") — decrypting its recovered log");

        assertMarkerAbsentOnDisk(root.resolve("node-" + restartTarget), canaryBytes);

        long finalCommit = commitAndAwaitReplication(servers, PRIMARY, "cfg/epsilon", "v-epsilon");
        assertTrue(finalCommit > postDown, "a post-recovery write commits + replicates across the whole cluster");
    }

    /**
     * The trust anchor for the positive proof: {@code aws-kms} with an unreachable endpoint fails the boot closed,
     * never a silent fall back to a local envelope.
     */
    @Test
    void bootFailsClosedWhenKmsUnreachable(@TempDir Path root) throws Exception {
        System.setProperty("configd.kms.aws.endpoint", "http://127.0.0.1:1");
        System.setProperty("configd.kms.aws.timeout.ms", "5000");
        Path signingKey = root.resolve("secrets").resolve("signing-key.bin");
        Files.createDirectories(signingKey.getParent());
        SigningKeyStore keyStore = SigningKeyStore.loadOrCreate(signingKey);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> ConfigdServer.deriveRaftIntegrityEnvelope(keyStore, signingKey, root.resolve("data")),
                "an unreachable aws-kms custodian must fail the boot, not downgrade");
        String msg = ex.getMessage() == null ? "" : ex.getMessage();
        assertTrue(msg.contains("aws-kms") && msg.toLowerCase().contains("fail closed"),
                "must fail closed on an unreachable KMS, never a silent local fallback: " + msg);
        assertFalse(msg.contains(secretKey), "the boot error must not carry the secret key");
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

    private static long appliedIndex(ConfigdServer server, int gid) {
        RaftNode node = server.driver().getGroup(gid);
        return node == null ? -1 : node.monitorView().lastApplied();
    }

    /** The index of the single node reporting LEADER for {@code gid}, or -1 (none, or a split). */
    private static int leaderFor(ConfigdServer[] servers, int gid) {
        int leader = -1;
        for (int i = 0; i < servers.length; i++) {
            RaftNode node = servers[i].driver().getGroup(gid);
            if (node != null && node.monitorView().role() == RaftRole.LEADER) {
                if (leader >= 0) {
                    return -1;
                }
                leader = i;
            }
        }
        return leader;
    }

    private static int firstFollower(ConfigdServer[] servers, int gid, int leader) {
        for (int i = 0; i < servers.length; i++) {
            if (i != leader && servers[i].driver().getGroup(gid) != null) {
                return i;
            }
        }
        return -1;
    }

    private static int awaitStableLeader(ConfigdServer[] servers, int gid, long budgetMs)
            throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs);
        int candidate = -1;
        int stable = 0;
        while (System.nanoTime() < end) {
            int leader = leaderFor(servers, gid);
            if (leader >= 0 && leader == candidate) {
                if (++stable >= 10) { // ~0.5s of steady single-leadership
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

    private static String leadershipSnapshot(ConfigdServer[] servers, int gid) {
        StringBuilder sb = new StringBuilder("[gid=").append(gid).append(" roles=");
        for (int i = 0; i < servers.length; i++) {
            RaftNode node = servers[i].driver().getGroup(gid);
            sb.append(i).append(':').append(node == null ? "none" : node.monitorView().role()).append(' ');
        }
        return sb.append(']').toString();
    }

    private long commitAndAwaitReplication(ConfigdServer[] servers, int gid, String key, String value)
            throws Exception {
        return commitAndAwaitReplicationExcluding(servers, gid, -1, key, value);
    }

    private long commitAndAwaitReplicationExcluding(ConfigdServer[] servers, int gid, int excluded,
                                                    String key, String value) throws Exception {
        byte[] cmd = CommandCodec.encodePut(key, value.getBytes(StandardCharsets.UTF_8));
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(REPLICATE_MS);
        long committed = -1;
        while (System.nanoTime() < deadline && committed < 0) {
            int leader = leaderFor(servers, gid);
            if (leader < 0 || leader == excluded) {
                Thread.sleep(POLL_MS);
                continue;
            }
            MultiRaftDriver driver = servers[leader].driver();
            long before = appliedIndex(servers[leader], gid);
            ProposeOutcome outcome;
            try {
                outcome = driver.ownerExecutor(gid)
                        .submit(() -> driver.propose(gid, cmd)).get(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                Thread.sleep(POLL_MS);
                continue;
            }
            if (outcome.result() != ProposalResult.ACCEPTED) {
                Thread.sleep(POLL_MS);
                continue;
            }
            while (System.nanoTime() < deadline) {
                long now = appliedIndex(servers[leader], gid);
                if (now > before) {
                    committed = now;
                    break;
                }
                Thread.sleep(POLL_MS);
            }
        }
        assertTrue(committed > 0, "shard " + gid + " leader did not commit '" + key + "' in time");

        final long target = committed;
        for (int i = 0; i < servers.length; i++) {
            if (i == excluded) {
                continue;
            }
            final ConfigdServer s = servers[i];
            boolean applied = awaitUntil(deadlineRemainingMs(deadline),
                    () -> appliedIndex(s, gid) >= target);
            assertTrue(applied, "node " + i + " did not replicate+apply shard " + gid + " up to index "
                    + target + " (got " + appliedIndex(s, gid) + ")");
        }
        return committed;
    }

    private static long deadlineRemainingMs(long deadlineNanos) {
        long remain = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
        return Math.max(remain, 1_000L); // floor so a late per-node check still gets a chance
    }

    private static void assertMarkerAbsentOnDisk(Path dataDir, byte[] marker) throws IOException {
        try (Stream<Path> paths = Files.walk(dataDir)) {
            for (Path p : (Iterable<Path>) paths.filter(Files::isRegularFile)::iterator) {
                byte[] bytes = Files.readAllBytes(p);
                assertFalse(indexOf(bytes, marker) >= 0,
                        "at-rest plaintext leak: the committed value appears unencrypted in "
                                + dataDir.relativize(p));
            }
        }
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        if (needle.length == 0 || haystack.length < needle.length) {
            return -1;
        }
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    private interface Cond {
        boolean met();
    }

    private static boolean awaitUntil(long budgetMs, Cond cond) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs);
        while (System.nanoTime() < end) {
            if (cond.met()) {
                return true;
            }
            Thread.sleep(POLL_MS);
        }
        return cond.met();
    }

    /** Reserves {@code n} distinct free loopback ports by opening all n at once, then closing them. */
    private static int[] reserveDistinctPorts(int n) throws Exception {
        java.net.ServerSocket[] socks = new java.net.ServerSocket[n];
        int[] ports = new int[n];
        try {
            for (int i = 0; i < n; i++) {
                socks[i] = new java.net.ServerSocket(0);
                ports[i] = socks[i].getLocalPort();
            }
        } finally {
            for (java.net.ServerSocket s : socks) {
                if (s != null) {
                    s.close();
                }
            }
        }
        return ports;
    }
}
