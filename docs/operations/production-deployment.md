# Production Deployment Guide

## Prerequisites

- Java 25 (Amazon Corretto 25 recommended)
- 3+ nodes for control plane (quorum requires majority)
- mTLS certificates (PKCS12 keystores)
- Persistent storage (SSD recommended for WAL fsync performance)

## Quick Start

```bash
# Build
./mvnw clean package -DskipTests

# Start node 0
java --enable-preview \
  -XX:+UseZGC \
  -Xms512m -Xmx2g \
  -XX:+ExitOnOutOfMemoryError \
  -jar configd-server/target/configd-server-0.1.0-SNAPSHOT.jar \
  --node-id 0 \
  --data-dir /var/lib/configd/data \
  --signing-key-file /etc/configd/signing/signing-key.bin \
  --peers 1,2 \
  --peer-addresses 0=configd-0:9090,1=configd-1:9090,2=configd-2:9090 \
  --bind-address 0.0.0.0 \
  --bind-port 9090 \
  --api-port 8080 \
  --tls-cert /etc/configd/tls/server.p12 \
  --tls-key /etc/configd/tls/server.p12 \
  --tls-trust-store /etc/configd/tls/truststore.p12 \
  --auth-token <secret-bearer-token>
```

## Configuration Reference

| Flag | Required | Default | Description |
|------|----------|---------|-------------|
| `--node-id` | Yes | - | Unique integer node ID for this node |
| `--peers` | Yes | - | Comma-separated node IDs of the other voters, without this node's own ID, e.g. `1,2` on node 0. Every node of a new cluster boots with the same voter set |
| `--data-dir` | Yes | - | Path for WAL, snapshots, and state |
| `--peer-addresses` | Yes | - | Map of node ID to host:port for all cluster members, e.g. `0=host0:9090,1=host1:9090,2=host2:9090`. A peer's host name is resolved afresh on every dial, so a peer that comes back at a new address (a rescheduled pod behind a headless service) is reached there without restarting the other nodes; the JVM keeps a successful lookup for 30 s (`networkaddress.cache.ttl`) and a failed one for 10 s |
| `--bind-address` | No | **`127.0.0.1`** | Raft transport bind address; default is **loopback**, and a non-loopback bind while auth is OFF is refused unless `-Dconfigd.security.allowInsecurePublicBind=true` is set |
| `--bind-port` | No | `9090` | Raft transport (inter-node) port |
| `--api-port` | No | `8080` | Control-plane / admin API and health port |
| `--edge-port` | No | - | Edge fan-out port; enables the edge plane when set |
| `--tls-cert` | No | - | Path to the PKCS12 keystore |
| `--tls-key` | No | - | Path to the PKCS12 key file |
| `--tls-trust-store` | No | - | Path to the PKCS12 trust store |
| `--auth-token` | No | - | Bearer token required for write and admin API calls |
| `--signing-key-file` | No | `<data-dir>/signing-key.bin` | Cluster signing key; must live outside `--data-dir` or the server fails closed (see [adr-0044](../adr/adr-0044-signing-key-management.md)) |
| `--strong-read-prefixes` | No | `secure/` | Key prefixes served as fail-closed linearizable reads |

**Key system properties (`-D...`)** - not CLI flags:

| Property | Default | Description |
|----------|---------|-------------|
| `configd.raft.shardCount` | `1` | Number of Raft shard groups (N); N=1 is byte-identical to non-sharded |
| `configd.raft.autobalance.enabled` | `true` | Decentralized leadership auto-balance loop (N>1); 30s cadence with 25% jitter and a 60s cooldown by default, also tunable under `configd.raft.autobalance.*` (`dryRun`, `intervalMs`, `jitterPct`, `cooldownMs`) |
| `configd.write.maxInflightProposals` | ON (conservative) | Write-admission bound (429 + Retry-After when exceeded); `0` disables |
| `configd.security.allowInsecurePublicBind` | `false` | Explicit acknowledgement to bind a non-loopback interface with auth OFF (loudly warned); footgun-fix, not "auth required". There is no CLI flag for this |
| `configd.replay.enabled` | `false` | Opt-in replay guard (`X-Configd-Timestamp` + `X-Configd-Nonce`) |
| `configd.raft.encryption.enabled` | `false` | Opt-in at-rest AES-256-GCM (`algId=2`); one-way door |
| `configd.raft.encryption.kms.provider` | `local` | KMS provider (`local` HKDF-from-signing-key, or `vault-transit`) |
| `configd.raft.encryption.requireEncrypted` | `false` | Refuse legacy `algId=0/1` records once the plaintext prefix is compacted away |
| `configd.raft.maxReassembledSnapshotBytes` | `512 MiB` | Fail-closed cap on chunked-snapshot reassembly (heap-bound) |

Authentication modes (No-Auth / HTTP Basic / OIDC-Bearer / mTLS) and node-join identity policy
(`configd.raft.peerIdentity.*`) are documented in the [operator runsheet](operator-runsheet.md).

## API Endpoints

| Method | Path | Auth | Description |
|--------|------|------|-------------|
| `GET` | `/health/live` | No | Liveness probe (always 200 if process is running) |
| `GET` | `/health/ready` | No | Readiness probe (200 if Raft has elected a leader) |
| `GET` | `/metrics` | No | Prometheus metrics in text exposition format |
| `PUT` | `/v1/config/{key}` | Yes | Write config value (body = raw bytes) |
| `GET` | `/v1/config/{key}` | No | Read config value |
| `DELETE` | `/v1/config/{key}` | Yes | Delete config key |
| `POST` | `/v1/admin/groups/{groupId}/transfer-leadership?target=<nodeId>` | ADMIN | Initiate an async leadership transfer for a shard group (refused when auth is OFF) |

## JVM Tuning

### Garbage Collection

Use ZGC for sub-millisecond GC pauses on the edge read path. On Java 25, ZGC is generational by default, so pass only:

```
-XX:+UseZGC
```

Do not pass `-XX:+ZGenerational` - that flag was removed in JDK 24.

### Heap Sizing

| Workload | Keys | Recommended Heap |
|----------|------|-----------------|
| Small | < 100K | 512m - 1g |
| Medium | 100K - 1M | 1g - 4g |
| Large | 1M - 10M | 4g - 16g |

The HAMT uses ~80 bytes per key-value entry (node overhead + references). Budget 100 bytes/key for sizing.

### OOM Handling

Always use `-XX:+ExitOnOutOfMemoryError` in production. Do NOT use `-XX:+HeapDumpOnOutOfMemoryError` - heap dumps expose config values in plaintext (see `security-heap-dump-policy.md`).

## TLS Certificate Setup

### Generate Self-Signed Certificates (Development)

```bash
# Generate CA
keytool -genkeypair -alias ca -keyalg EC -groupname secp256r1 \
  -keystore ca.p12 -storetype PKCS12 -storepass changeit \
  -dname "CN=Configd CA" -ext bc:c

# Generate server cert
keytool -genkeypair -alias server -keyalg EC -groupname secp256r1 \
  -keystore server.p12 -storetype PKCS12 -storepass changeit \
  -dname "CN=configd-server"

# Sign with CA
keytool -certreq -alias server -keystore server.p12 -storetype PKCS12 \
  -storepass changeit | \
keytool -gencert -alias ca -keystore ca.p12 -storetype PKCS12 \
  -storepass changeit -ext san=dns:configd-0,dns:configd-1,dns:configd-2 | \
keytool -importcert -alias server -keystore server.p12 -storetype PKCS12 \
  -storepass changeit

# Create trust store
keytool -exportcert -alias ca -keystore ca.p12 -storetype PKCS12 \
  -storepass changeit | \
keytool -importcert -alias ca -keystore truststore.p12 -storetype PKCS12 \
  -storepass changeit -noprompt
```

### Certificate Rotation

1. Generate new certificates signed by the same CA (or a new CA added to the trust store)
2. Replace certificate files on disk
3. The server re-reads the certificate files from disk automatically, about every 60 seconds - no restart, signal, or endpoint is needed
4. Connections using the old certificate will drain naturally

## Kubernetes Deployment

`deploy/kubernetes/` holds two manifests for the namespace `configd`:

- `configd-bootstrap.yaml`: a one-shot Job that creates the Secret `configd-signing-key`;
- `configd-statefulset.yaml`: the 3-voter StatefulSet, its headless Service and a PodDisruptionBudget.

Both reference the image as `configd:GIT_SHA`. Replace that placeholder with the verified digest in both
files (see the [release runbook](../../ops/runbooks/release.md)), then:

```bash
kubectl create namespace configd
kubectl apply -f deploy/kubernetes/configd-bootstrap.yaml
kubectl -n configd wait --for=condition=complete job/configd-bootstrap --timeout=300s
kubectl apply -f deploy/kubernetes/configd-statefulset.yaml
kubectl -n configd rollout status statefulset/configd
```

The nightly CI job `kubernetes-deploy` applies these manifests unchanged to a three-node kind cluster and
runs `gates/k8s-deploy.sh` against them. The script checks that the cluster reaches 3/3 Ready, that a
write reads back from every pod, that writes still commit with one voter down, and that the voter
rejoins at a new pod IP and catches up.

### How the cluster forms

- **Node IDs.** A StatefulSet names its pods `configd-0`, `configd-1`, `configd-2`. Each pod's
  launch script takes the ordinal from its pod name and passes it as `--node-id`, so `configd-N` is
  node `N`.
- **Peers.** Each pod passes the other ordinals as `--peers` and every ordinal as `--peer-addresses`, at
  `configd-N.configd.<namespace>.svc.<cluster domain>:9090`. These are the stable per-pod names of the
  headless Service `configd`. The namespace comes from the downward API. The cluster domain comes from
  `CONFIGD_CLUSTER_DOMAIN`, which defaults to `cluster.local`; set it if your cluster uses another
  domain. `CONFIGD_REPLICAS` must equal `replicas`.
- **Bootstrap.** There is no seed node and no join step. Every pod starts with an empty log and the same
  static voter set, and the voters elect a leader as soon as a majority can reach each other. The voter
  set is fixed when the cluster first forms. Changing `replicas` does not add or remove voters: membership
  changes go through the Raft admin API (`POST /v1/admin/raft/add-server`).
- **Startup ordering.** `/health/ready` reports ready only once the node knows a leader, which needs a
  quorum. The StatefulSet therefore uses `podManagementPolicy: Parallel`. Under the default
  `OrderedReady`, `configd-0` would wait for readiness that it cannot reach alone, and `configd-1` would
  never start. Rolling updates still replace one pod at a time and wait for it to be Ready. For the same
  reason the headless Service sets `publishNotReadyAddresses: true`, so peers can resolve each other before
  any of them is Ready. As a result the Service also lists pods that are not Ready. Clients that need
  readiness-filtered endpoints should use a separate Service.
- **Rescheduled pods.** A pod that is deleted or rescheduled comes back under the same name and node ID,
  with its PersistentVolumeClaim, and usually at a new IP. The Raft transport dials peers by name. The
  JVM keeps a successful lookup for 30 s (`networkaddress.cache.ttl`) and a failed one for 10 s, so the
  other nodes reach the new address within that window.

### Signing key

All voters share the cluster signing key, and it must live outside their data volumes (see
[adr-0044](../adr/adr-0044-signing-key-management.md)). The pods mount the Secret `configd-signing-key`
read-only at `/etc/configd/signing` and pass `--signing-key-file /etc/configd/signing/signing-key.bin`.
A pod does not start until the Secret exists.

The bootstrap Job generates a fresh key inside the cluster and creates the Secret only if it does not
already exist. It never replaces an existing Secret, so running it again is harmless. To supply the key
from your own secret manager instead, skip the Job and create the Secret yourself. The key file comes from
the runtime image:

```bash
java --enable-preview -cp '/app/libs/*' io.configd.store.SigningKeyGenerator signing-key.bin
kubectl -n configd create secret generic configd-signing-key --from-file=signing-key.bin=signing-key.bin
```

Keep a copy of the key in escrow. Each node derives the keys that protect its WAL and snapshots from the
signing key, so data written under one key cannot be read under another. Edge nodes need the public half:
`io.configd.store.VerifyKeyExporter <signing-key.bin> <verify-key.der>`.

### TLS and authentication

The shipped StatefulSet runs **without TLS and without authentication**. It binds `0.0.0.0` with
`-Dconfigd.security.allowInsecurePublicBind=true`, which is acceptable only on a trusted network.
Production must enable both:

- **TLS.** Mount the keystore and trust store from Secrets and pass `--tls-cert`, `--tls-key` and
  `--tls-trust-store`. The Raft client verifies the peer's host name, so each node certificate needs a
  SAN for the name its peers dial (`configd-N.configd.<namespace>.svc.<cluster domain>`).
- **Authentication.** Pass `--auth-token`, or configure one of the modes in the
  [operator runsheet](operator-runsheet.md), and drop `allowInsecurePublicBind`. With authentication and
  TLS on, the node-join identity policy (`configd.raft.peerIdentity.*`) must list the voters, or the
  server refuses to start.

## Monitoring

### SLO Definitions

| SLO | Target | Window |
|-----|--------|--------|
| Write commit latency p99 | < 150ms | 5m |
| Edge read latency p99 | < 1ms | 5m |
| Edge read latency p999 | < 5ms | 5m |
| Propagation delay p99 | < 500ms | 5m |
| Control plane availability | 99.999% | 30d |
| Edge read availability | 99.9999% | 30d |

Throughput is a capacity figure, not an SLO. Measured: a single Raft group commits about 800 writes/s, a single box plateaus near 1100 writes/s, and a 3-machine cluster reached about 1600 writes/s (near-linear 2.45x); no literal sustained 10,000/s has been run - the 10,000/s figure is a sharded, multi-machine aggregate target, not a single-cluster baseline (see the measurement archive in git history: `docs/archive/measurement/`).

### Burn-Rate Alerts

The `BurnRateAlertEvaluator` computes multi-window burn rates:
- **Critical** (burn rate >= 14.4x): Pages on-call immediately
- **Warning** (burn rate >= 1.0x): Ticket for investigation

### Key Metrics

| Metric | Type | Description |
|--------|------|-------------|
| `configd_write_commit_total` | Counter | Total committed writes |
| `raft_shard_current_term_<gid>` | Gauge | Current Raft term, per shard |
| `configd_edge_read_seconds` | Histogram | Edge read latency (seconds) |
| `configd_propagation_delay_seconds` | Histogram | Leader-commit -> edge-applied delay (seconds) |
| `configd_edge_staleness_violation_total` | Counter | Edge staleness-bound (INV-S1) violations |

## Troubleshooting

See the incident runbooks in [`ops/runbooks/`](../../ops/runbooks/):
- `raft-saturation.md` - stuck or wedged Raft leader, election livelock, apply backlog
- `control-plane-down.md` - control-plane API unavailable
- `disaster-recovery.md` - quorum loss and other cluster-wide recovery
- `restore-from-snapshot.md` - rebuilding a node from a snapshot
- `disk-full-fsync.md` - disk-full or fsync-stall conditions
- `edge-catchup-storm.md` - edge fleet reconnection storm
- `acl-policy-load.md` - a rejected or frozen `_acl/` policy load
- `overload-shedding.md` - sustained write-admission shedding
- `release.md` - rollback procedure
