package io.configd.server;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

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
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Azure Key Vault analogue of {@link EncryptedClusterAwsKmsIT}: a real, in-process, three-node
 * {@link ConfigdServer} cluster running <b>encryption at rest ON with its keyring-custody root sealed by the
 * {@code azure-key-vault} provider</b> against a Lowkey Vault container, booting, committing and replicating
 * <b>encrypted</b> data, and surviving a node restart that <b>re-unseals through Key Vault</b> with the
 * previously-committed data intact.
 *
 * <p>The whole production boot path runs: {@code ConfigdServer.start}, {@code unsealKeyringCustodySecret}, the
 * {@code KmsProviderFactory} ServiceLoader, the real {@code AzureKeyVaultProviderFactory}, and the production
 * credential chain. Its workload-identity step reads {@code AZURE_FEDERATED_TOKEN_FILE}, {@code AZURE_CLIENT_ID},
 * {@code AZURE_TENANT_ID} and {@code AZURE_AUTHORITY_HOST} as system properties (azure-core's lookup order) and
 * exchanges the token file at an in-process Entra ID token endpoint, which counts the exchanges.
 *
 * <p>Lowkey Vault accepts any bearer token and has no RBAC, so this proves the boot path and the key operations, not
 * Azure's authorisation; the provider's own tests cover credential and permission failures.
 *
 * <h2>What proves the Key Vault path actually ran (not a silent local fallback)</h2>
 * <ul>
 *   <li><b>Positive</b>: every node writes a {@code raft-kms-root} carrier, which the {@code local} posture never
 *       writes. It names provider {@code azure-key-vault} and the exact key version Lowkey minted, its blob is the
 *       provider's sealed format, and every node's seal cost a token exchange.</li>
 *   <li><b>Negative</b> ({@link #bootFailsClosedWhenKeyVaultUnreachable}): an unreachable vault fails the boot
 *       closed rather than downgrading.</li>
 * </ul>
 *
 * <p>Flag-guarded on {@code -Dconfigd.it.containers=true} and selected by name in the nightly
 * {@code container-integration} job. Single shard and three nodes, for the same reasons as the Vault IT.
 */
@EnabledIfSystemProperty(named = "configd.it.containers", matches = "true")
@Timeout(600)
final class EncryptedClusterAzureKeyVaultIT {

    private static final String IMAGE = "nagyesta/lowkey-vault:7.4.30";
    private static final String KEY = "configd-root";
    private static final String TENANT = "11111111-2222-3333-4444-555555555555";
    private static final String CLIENT = "66666666-7777-8888-9999-000000000000";
    private static final Pattern KID = Pattern.compile("\"kid\"\\s*:\\s*\"([^\"]+)\"");

    private static GenericContainer<?> lowkey;
    private static HttpsServer entra;
    private static final AtomicInteger tokensIssued = new AtomicInteger();
    private static String keyUrl;
    private static String keyVersionKid;
    private static Path tlsDir;
    private static Path caBundle;
    private static Path tokenFile;

    private static final int NODES = 3;
    private static final int SHARDS = 1;
    private static final int PRIMARY = 0;

    private static final long STABILIZE_MS = 120_000;
    private static final long REPLICATE_MS = 45_000;
    private static final long RESTART_MS = 90_000;
    private static final long POLL_MS = 50;

    // System properties this test drives; saved/restored so it never leaks posture into sibling tests.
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
            "configd.kms.azure.key.id",
            "configd.kms.azure.key.versions",
            "configd.kms.azure.tls.ca.file",
            "configd.kms.azure.challenge.resource.verification",
            "configd.kms.azure.identity.instance.discovery",
            "configd.kms.azure.timeout.ms",
            "AZURE_FEDERATED_TOKEN_FILE",
            "AZURE_TENANT_ID",
            "AZURE_CLIENT_ID",
            "AZURE_AUTHORITY_HOST",
    };
    private final Map<String, String> saved = new HashMap<>();
    private final List<ConfigdServer> running = new ArrayList<>();

    @BeforeAll
    static void startLowkeyAndEntra() throws Exception {
        lowkey = new GenericContainer<>(DockerImageName.parse(IMAGE))
                .withExposedPorts(8443, 8080)
                .withEnv("LOWKEY_ARGS", "--LOWKEY_VAULT_RELAXED_PORTS=true")
                .waitingFor(Wait.forHttp("/ping").forPort(8080).forStatusCode(200))
                .withStartupTimeout(Duration.ofMinutes(3));
        lowkey.start();
        tlsDir = Files.createTempDirectory("configd-azure-it");
        StringBuilder bundle = new StringBuilder();
        SSLContext admin = lowkeyTrust(bundle);
        SSLContext entraTls = selfSigned(tlsDir, bundle);
        caBundle = tlsDir.resolve("ca-bundle.pem");
        Files.writeString(caBundle, bundle);

        // The provider wraps, unwraps and signs (PS256) with the key; Lowkey maps wrap/unwrap onto its encrypt/decrypt,
        // so its key needs those operations too.
        String vault = "https://localhost:" + lowkey.getMappedPort(8443);
        HttpClient http = HttpClient.newBuilder().sslContext(admin).proxy(HttpClient.Builder.NO_PROXY).build();
        HttpResponse<String> created = http.send(HttpRequest.newBuilder(URI.create(vault + "/keys/" + KEY
                        + "/create?api-version=7.6")).header("Authorization", "Bearer setup")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"kty\":\"RSA\",\"key_size\":2048,"
                        + "\"key_ops\":[\"wrapKey\",\"unwrapKey\",\"sign\",\"verify\",\"encrypt\",\"decrypt\"]}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, created.statusCode(), "Lowkey key creation failed: " + created.body());
        Matcher kid = KID.matcher(created.body());
        assertTrue(kid.find(), created.body());
        keyVersionKid = kid.group(1);
        keyUrl = vault + "/keys/" + KEY;

        Base64.Encoder b = Base64.getUrlEncoder().withoutPadding();
        String assertion = b.encodeToString("{\"alg\":\"RS256\"}".getBytes(StandardCharsets.UTF_8)) + "."
                + b.encodeToString("{\"sub\":\"system:serviceaccount:configd:node\"}".getBytes(StandardCharsets.UTF_8))
                + "." + b.encodeToString("it".getBytes(StandardCharsets.UTF_8));
        tokenFile = tlsDir.resolve("azure-identity-token");
        Files.writeString(tokenFile, assertion);
        entra = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        entra.setHttpsConfigurator(new HttpsConfigurator(entraTls));
        entra.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        entra.createContext("/" + TENANT + "/oauth2/v2.0/token", ex -> {
            String form = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            boolean ok = form.contains("client_id=" + CLIENT)
                    && URLDecoder.decode(form, StandardCharsets.UTF_8).contains("client_assertion=" + assertion);
            byte[] body = (ok ? "{\"token_type\":\"Bearer\",\"expires_in\":3600,\"access_token\":\"it-bearer\"}"
                    : "{\"error\":\"invalid_client\"}").getBytes(StandardCharsets.UTF_8);
            if (ok) {
                tokensIssued.incrementAndGet();
            }
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(ok ? 200 : 401, body.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(body);
            }
        });
        entra.start();
    }

    /** Lowkey's own self-signed certificate, which it publishes on its metadata port. */
    private static SSLContext lowkeyTrust(StringBuilder pem) throws Exception {
        HttpClient plain = HttpClient.newHttpClient();
        URI meta = URI.create("http://" + lowkey.getHost() + ":" + lowkey.getMappedPort(8080)
                + "/metadata/default-cert/");
        byte[] p12 = plain.send(HttpRequest.newBuilder(meta.resolve("lowkey-vault.p12")).build(),
                HttpResponse.BodyHandlers.ofByteArray()).body();
        String password = plain.send(HttpRequest.newBuilder(meta.resolve("password")).build(),
                HttpResponse.BodyHandlers.ofString()).body().trim();
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(new ByteArrayInputStream(p12), password.toCharArray());
        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null, null);
        for (String alias : Collections.list(ks.aliases())) {
            Certificate cert = ks.getCertificate(alias);
            if (cert != null) {
                trust.setCertificateEntry(alias, cert);
                pem.append("-----BEGIN CERTIFICATE-----\n")
                        .append(Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                                .encodeToString(cert.getEncoded()))
                        .append("\n-----END CERTIFICATE-----\n");
            }
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trust);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    /** A throwaway identity for the in-process Entra endpoint, made with the JDK's keytool. */
    private static SSLContext selfSigned(Path dir, StringBuilder pem) throws Exception {
        Path ks = dir.resolve("entra.p12");
        Path cert = dir.resolve("entra.pem");
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        run(keytool, "-genkeypair", "-alias", "entra", "-keyalg", "EC", "-groupname", "secp256r1",
                "-dname", "CN=127.0.0.1", "-ext", "SAN=ip:127.0.0.1", "-validity", "2",
                "-keystore", ks.toString(), "-storetype", "PKCS12", "-storepass", "changeit");
        run(keytool, "-exportcert", "-rfc", "-alias", "entra", "-keystore", ks.toString(),
                "-storepass", "changeit", "-file", cert.toString());
        pem.append(Files.readString(cert));
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(ks)) {
            store.load(in, "changeit".toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(store, "changeit".toCharArray());
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        return ctx;
    }

    private static void run(String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!p.waitFor(180, TimeUnit.SECONDS) || p.exitValue() != 0) {
            throw new IllegalStateException("keytool failed: " + out);
        }
    }

    @AfterAll
    static void stop() {
        if (entra != null) {
            entra.stop(0);
        }
        if (lowkey != null) {
            lowkey.stop();
        }
    }

    @BeforeEach
    void setPosture() {
        for (String p : PROPS) {
            saved.put(p, System.getProperty(p));
        }
        System.setProperty("configd.raft.encryption.enabled", "true");
        System.setProperty("configd.raft.encryption.kms.provider", "azure-key-vault");
        System.setProperty("configd.raft.shardCount", Integer.toString(SHARDS));
        System.setProperty("configd.raft.ownerPoolSize", Integer.toString(SHARDS));
        // Same generous election budget as the Vault IT, so 2-vCPU jitter cannot trip a spurious election.
        System.setProperty("configd.raft.electionTimeoutMinMs", "1500");
        System.setProperty("configd.raft.electionTimeoutMaxMs", "3000");
        System.setProperty("configd.raft.heartbeatIntervalMs", "100");
        System.setProperty("configd.raft.netty.workerThreads", "1");
        System.setProperty("configd.raft.autobalance.enabled", "false");
        System.setProperty("configd.kms.azure.key.id", keyUrl);
        // The one version this test created: a carrier may name only a listed version.
        System.setProperty("configd.kms.azure.key.versions",
                keyVersionKid.substring(keyVersionKid.lastIndexOf('/') + 1));
        System.setProperty("configd.kms.azure.tls.ca.file", caBundle.toString());
        // Lowkey's challenge names "localhost" itself, which the SDK's subdomain check can never accept.
        System.setProperty("configd.kms.azure.challenge.resource.verification", "false");
        // The emulated authority cannot be validated against Microsoft's instance-discovery service.
        System.setProperty("configd.kms.azure.identity.instance.discovery", "false");
        System.setProperty("configd.kms.azure.timeout.ms", "60000");
        System.setProperty("AZURE_FEDERATED_TOKEN_FILE", tokenFile.toString());
        System.setProperty("AZURE_TENANT_ID", TENANT);
        System.setProperty("AZURE_CLIENT_ID", CLIENT);
        System.setProperty("AZURE_AUTHORITY_HOST", "https://127.0.0.1:" + entra.getAddress().getPort() + "/");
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
    void encryptedClusterUnsealsViaAzureKeyVaultCommitsReplicatesAndReUnsealsOnRestart(@TempDir Path root)
            throws Exception {
        Path signingKey = root.resolve("secrets").resolve("signing-key.bin");
        Files.createDirectories(signingKey.getParent());
        SigningKeyStore.loadOrCreate(signingKey);

        int[] bindPorts = reserveDistinctPorts(NODES);
        ServerConfig[] configs = new ServerConfig[NODES];
        for (int i = 0; i < NODES; i++) {
            configs[i] = nodeConfig(i, bindPorts, root.resolve("node-" + i), signingKey);
        }

        int tokensBefore = tokensIssued.get();
        ConfigdServer[] servers = new ConfigdServer[NODES];
        for (int i = 0; i < NODES; i++) {
            servers[i] = ConfigdServer.start(configs[i]);
            running.add(servers[i]);
        }
        assertEquals(NODES, tokensIssued.get() - tokensBefore,
                "every node's seal went through the workload-identity token exchange");

        // Proof the Key Vault path ran (not a local fallback): every node persisted an azure-key-vault carrier
        // naming the exact key version Lowkey minted, holding the provider's sealed format.
        byte[][] carriersBefore = new byte[NODES][];
        Set<String> contexts = new HashSet<>();
        for (int i = 0; i < NODES; i++) {
            Path data = root.resolve("node-" + i);
            Path sealed = data.resolve(KmsSealedRootStore.FILE_NAME);
            assertTrue(KmsSealedRootStore.exists(sealed),
                    "node " + i + " must persist the KMS sealed-root carrier (local posture writes none)");
            WrappedKey wrapped = KmsSealedRootStore.read(sealed);
            assertEquals("azure-key-vault", wrapped.keyId().providerType(),
                    "node " + i + " sealed-root must be custodied by the azure-key-vault provider");
            assertEquals(keyVersionKid, wrapped.keyId().reference(),
                    "node " + i + " carrier must record the exact key version, not the unversioned key id");
            assertEquals("CDAZ", new String(wrapped.ciphertext(), 0, 4, StandardCharsets.US_ASCII),
                    "node " + i + " carrier must be the provider's sealed format");
            assertEquals("RSA-OAEP-256", wrapped.context().get("keyWrapAlgorithm"));
            contexts.add(wrapped.context().get("aadContext"));
            carriersBefore[i] = Files.readAllBytes(sealed);

            assertEquals(131080L, Files.size(data.resolve("raft-keyring")),
                    "node " + i + " must mint the frozen preallocated keyring under encryption");
        }
        // The boot context is the signing-key id, which these nodes share: one AAD context cluster-wide by
        // default (per-node binding needs configd.kms.azure.aad.context set per node).
        assertEquals(1, contexts.size(), "nodes sharing a signing key share the default AAD context: " + contexts);
        assertTrue(contexts.iterator().next().matches("[0-9a-f-]{36}"), contexts.toString());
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

        // Restart a follower: it must re-unseal through Key Vault (unwrapKey of the same carrier) and recover its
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

        int tokensBeforeRestart = tokensIssued.get();
        ConfigdServer restarted = ConfigdServer.start(configs[restartTarget]);
        servers[restartTarget] = restarted;
        running.add(restarted);
        assertEquals(1, tokensIssued.get() - tokensBeforeRestart, "the restart's unseal authenticated once");

        assertArrayEquals(carriersBefore[restartTarget],
                Files.readAllBytes(root.resolve("node-" + restartTarget).resolve(KmsSealedRootStore.FILE_NAME)),
                "restart must re-unseal the EXISTING carrier, never re-seal a new secret");

        boolean caughtUp = awaitUntil(RESTART_MS, () -> appliedIndex(restarted, PRIMARY) >= postDown);
        assertTrue(caughtUp, "restarted node must re-unseal via Key Vault and catch shard up to " + postDown
                + " (got " + appliedIndex(restarted, PRIMARY) + ") — decrypting its recovered log");

        assertMarkerAbsentOnDisk(root.resolve("node-" + restartTarget), canaryBytes);

        long finalCommit = commitAndAwaitReplication(servers, PRIMARY, "cfg/epsilon", "v-epsilon");
        assertTrue(finalCommit > postDown, "a post-recovery write commits + replicates across the whole cluster");
    }

    /**
     * The trust anchor for the positive proof: {@code azure-key-vault} with an unreachable vault fails the boot
     * closed, never a silent fall back to a local envelope.
     */
    @Test
    void bootFailsClosedWhenKeyVaultUnreachable(@TempDir Path root) throws Exception {
        System.setProperty("configd.kms.azure.key.id", "https://127.0.0.1:1/keys/" + KEY);
        System.setProperty("configd.kms.azure.timeout.ms", "5000");
        Path signingKey = root.resolve("secrets").resolve("signing-key.bin");
        Files.createDirectories(signingKey.getParent());
        SigningKeyStore keyStore = SigningKeyStore.loadOrCreate(signingKey);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> ConfigdServer.deriveRaftIntegrityEnvelope(keyStore, signingKey, root.resolve("data")),
                "an unreachable azure-key-vault custodian must fail the boot, not downgrade");
        String msg = ex.getMessage() == null ? "" : ex.getMessage();
        assertTrue(msg.contains("azure-key-vault") && msg.toLowerCase().contains("fail closed"),
                "must fail closed on an unreachable Key Vault, never a silent local fallback: " + msg);
        assertFalse(msg.contains("it-bearer"), "the boot error must not carry the access token");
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
