# Configuration reference

Every operator-facing knob of `configd-server` and `configd-edge-node`, with defaults from the code.
The [operator runsheet](../operations/operator-runsheet.md) tells you *which* controls to enable for
production and in what order; this page is the complete reference for *what exists*.

## How configuration is read

There are two kinds of knobs:

1. **Command-line arguments** (`--api-port`, `--tls-cert`, …) — only settable on the command line.
2. **Properties** (`configd.*`) — resolved in order: **JVM system property** (`-Dconfigd.foo=…`) →
   **environment variable** → **YAML config file** (server only, `--config <file>` or
   `-Dconfigd.config.file=…` / env `CONFIGD_CONFIG`). First layer that defines the key wins.

Environment naming: `CONFIGD_FOO_BAR` maps to `configd.foo.bar` (lowercased, `_` → `.`). Because of
that mapping, **keys containing capital letters cannot be set from the environment** (e.g.
`configd.raft.shardCount`) — use a system property or YAML. Four legacy aliases exist:

| Environment variable | Property |
|---|---|
| `CONFIGD_ENCRYPTION_AT_REST` | `configd.raft.encryption.enabled` |
| `CONFIGD_ENCRYPTION_REQUIRE_ENCRYPTED` | `configd.raft.encryption.requireEncrypted` |
| `CONFIGD_ENCRYPTION_KMS_PROVIDER` | `configd.raft.encryption.kms.provider` |
| `CONFIGD_ALLOW_COLOCATED_SIGNING_KEY` | `configd.security.allowColocatedSigningKey` |

A present-but-unparseable value fails the boot loudly rather than falling back to the default.

Markers used below: **†** = read as a raw JVM system property only (not from environment or YAML);
**(S)** = security-relevant — changing it moves your security posture, so treat it as a runsheet
item, not tuning.

## Command-line arguments — `configd-server`

| Argument | Default | Meaning |
|---|---|---|
| `--node-id <int>` | required | This node's cluster id |
| `--data-dir <path>` | required | Durable storage directory (WAL, snapshots, Raft state) |
| `--peers <csv>` | required | Peer node ids |
| `--bind-address <addr>` | `127.0.0.1` | Bind interface for the Raft and edge ports (S) |
| `--bind-port <int>` | `9090` | Raft peer port |
| `--api-port <int>` | `8080` | HTTP API port (`0` = ephemeral) |
| `--peer-addresses <id=host:port,…>` | none | Explicit peer routing |
| `--edge-port <int>` | disabled | Edge fan-out / watch endpoint; the plane is off until set |
| `--config <path>` | none | YAML config file for `configd.*` properties |
| `--auth-token <token>` | none | Legacy static bearer token; also the master switch that turns auth/ACL enforcement on (S) |
| `--tls-cert / --tls-key / --tls-trust-store <path>` | none | PKCS12 TLS triple — all-or-none; enables mTLS on the Raft and edge ports and server-TLS on the API port (S) |
| `--signing-key-file <path>` | `<data-dir>/signing-key.bin` | Ed25519 signing key location; keep it off the data volume (S) |
| `--strong-read-prefixes <csv>` | `secure/` | Key prefixes served linearizable-or-fail-closed (S) |

## Command-line arguments — `configd-edge-node`

| Argument | Default | Meaning |
|---|---|---|
| `--edge-id <string>` | required | Edge identity; must match the mTLS cert DN when TLS is on (S) |
| `--fanout-endpoints <h:p[,h:p]>` | required | Ordered upstream fan-out endpoints |
| `--api-port <int>` | `8081` | Edge read HTTP port (`0` = ephemeral) |
| `--data-dir <path>` | required | Holds the `epoch.lock` sidecar only — edge state is in-memory |
| `--tls-cert / --tls-key / --tls-trust-store <path>` | none | PKCS12 triple for the upstream mTLS connection (S) |
| `--verify-key <path>` | none | Ed25519 public key (SPKI DER); when set, every delta must verify (S) |
| `--subscribe-prefix <prefix>` (repeatable) | full store | Edge-side storage filter |
| `--reconnect-backoff-ms <long>` | `100` | Base reconnect backoff |
| `--heartbeat-silence-factor <int>` | `8` | Reconnect after this many 250 ms heartbeat intervals with no frame of any type from the server |
| `--poison-max-retries <int>` | `3` | Apply-failure retries before terminal exit |

## Storage and durability

| Property | Default | Meaning |
|---|---|---|
| `configd.groupCommit.enabled` | `true` | Coalesced group fsync (vs per-op fsync) |
| `configd.groupCommit.maxBatch` | `4096` | Max entries per fsync batch |
| `configd.groupCommit.lingerMicros` | `0` | Linger to grow a batch before fsync |
| `configd.nodeAnchor.intervalMs` | `1000` | Durability-anchor refresh cadence (time bound) |
| `configd.nodeAnchor.auditRecords` | `64` | Durability-anchor cadence (record-count bound) |
| `configd.raft.maxReassembledSnapshotBytes` † | `536870912` (512 MiB) | Fail-closed cap on in-heap snapshot reassembly |

## Raft and consensus timing

Defaults are tuned for a same-AZ LAN; widen the election window before deploying across anything
slower.

| Property | Default | Meaning |
|---|---|---|
| `configd.raft.electionTimeoutMinMs` | `150` | Election timeout lower bound |
| `configd.raft.electionTimeoutMaxMs` | `300` | Election timeout upper bound |
| `configd.raft.heartbeatIntervalMs` | `50` | Leader heartbeat interval |
| `configd.raft.maxInflightAppends` | `10` | Max in-flight AppendEntries per follower |
| `configd.raft.ownerPoolSize` | `1` | Raft owner-thread pool; set ≥ shard count at N>1 |
| `configd.raft.witnessStrict` | `false` | Strict-witness voting posture (S). Strict boolean: anything but `true`/`false` refuses the boot |
| `configd.raft.outboundAckTimeoutMs` † | `10000` | Dead-peer detection on outbound links |
| `configd.raft.inboundReadTimeoutMs` † | `15000` | Inbound idle/slow-read deadline (slowloris guard) (S) |
| `configd.raft.maxInboundConnections` † | `1024` | Max accepted inbound Raft connections (S) |
| `configd.raft.netty.workerThreads` † | `max(2, cpus)` | Raft transport worker threads |
| `configd.netty.transport` † | auto (Epoll → NIO) | Netty transport tier; `io_uring` is opt-in and measured slower at high fan-out (ADR-0043) |
| `configd.admin.transferAwaitMillis` † | `5000` | Server-side await for a leadership-transfer request |

## Sharding and leadership auto-balance

| Property | Default | Meaning |
|---|---|---|
| `configd.raft.shardCount` | `1` (range 1–16) | Static shard count — fixed at deploy time, not resizable live |
| `configd.edge.allowPartialShardView` | `false` | At N>1, admit legacy whole-store SUBSCRIBE clients that would see only the primary shard (S) |

The auto-balance loop (`LeaderBalanceLoop`, dormant at N=1) keeps one leader per box after
failovers:

| Property | Default | Meaning |
|---|---|---|
| `configd.raft.autobalance.enabled` | `true` | Kill switch |
| `configd.raft.autobalance.dryRun` | `false` | Log what it would do, act on nothing |
| `configd.raft.autobalance.intervalMs` | `30000` | Base check cadence |
| `configd.raft.autobalance.jitterPct` | `25` | Cadence jitter (0–100) |
| `configd.raft.autobalance.imbalanceThreshold` | `2` | Min leader-count spread that triggers a shed |
| `configd.raft.autobalance.cooldownMs` | `60000` | Quiet period after a transfer |
| `configd.raft.autobalance.maxInFlightTransfers` | `1` | Transfers per cadence (values >1 reserved, not honored) |
| `configd.raft.autobalance.instabilityWindowMs` | `5000` | Back-off look-back for election storms |

## Authentication

All (S). The provider chain is `configd.auth.providers` (ordered, comma-separated) or the single
`configd.auth.mode`; built-ins are `none`, `bearer`, `basic`, `mtls`, with `oidc` discovered via
`ServiceLoader`. A `bearer` provider must be last in the chain (enforced, fail-closed). The legacy
`--auth-token` flag is a static bearer independent of the SPI chain — and it is what flips
auth/ACL enforcement on.

| Property | Default | Meaning |
|---|---|---|
| `configd.auth.mode` | unset (off) | Single provider name |
| `configd.auth.providers` | empty | Ordered provider chain |
| `configd.auth.bearer.token` | required for `bearer` | Shared-secret token |
| `configd.auth.bearer.principal` | `root` | Principal the token authenticates as |
| `configd.auth.bearer.roles` | none | Roles granted to the token |
| `configd.auth.basic.users` | required for `basic` | `user:pbkdf2Hash:role1\|role2,…` user store |
| `configd.auth.mtls.roles` | none | Roles granted to a verified client cert (identity-only without it) |
| `configd.auth.clockSkewLeewayMs` | `60000` | Leeway on credential-expiry deadlines |
| `configd.auth.expiry.tokenWindowFraction` | `0.20` | Token refresh-window fraction of lifetime |
| `configd.auth.expiry.tokenWindowFloorMs` / `.tokenWindowCeilMs` | `30000` / `300000` | Token refresh-window clamp |
| `configd.auth.expiry.certWindowFraction` | `0.10` | Cert refresh-window fraction |
| `configd.auth.expiry.certWindowFloorMs` / `.certWindowCeilMs` | `300000` / `3600000` | Cert refresh-window clamp |
| `configd.auth.expiry.enforceCertNotAfter` | `false` | Enforce cert `notAfter` mid-connection on edge sessions |
| `configd.auth.revocation.mode` | `OFF` | Edge client-cert revocation posture: `OFF` / `LAX` / `STRICT` |
| `configd.auth.revocation.exemptInterNode` | `true` | Keep the Raft interior exempt from revocation checks (deliberate footgun guard) |
| `configd.auth.revocation.responderTimeoutMs` | `3000` | Revocation responder timeout |
| `configd.auth.revocation.crlFile` | none | CRL-file responder |

### OIDC issuers

Per issuer, prefix `configd.auth.oidc.issuer.<name>.` — issuer names are discovered from the
configured keys. All (S) unless noted.

| Suffix | Default | Meaning |
|---|---|---|
| `.uri` | required | Issuer URI (must be `https`) |
| `.audience` | required | Expected `aud` claim |
| `.jwksUri` | discovery | Explicit JWKS endpoint; omitting enables discovery |
| `.discovery` | `true` iff `.jwksUri` absent | OIDC discovery toggle |
| `.algs` | `RS256,ES256` | Allowed signature algorithms; `none`/`HS*` are refused |
| `.clockSkewSeconds` | `60` | Claim-validation skew |
| `.requireTypeAtJwt` | `true` | Require `typ: at+jwt` |
| `.claimsPath` | absent = default-deny | Path to the roles claim |
| `.rolePrefix` | empty | Prefix applied to mapped roles |
| `.roleMap.<external>` | empty = pass-through (warned) | External-role → Configd-role map |
| `.jwks.ttlSeconds` | `600` | JWKS cache TTL |
| `.jwks.refreshTimeoutMs` | `15000` | JWKS refresh timeout |
| `.jwks.refreshAheadSeconds` | `60` | Refresh-ahead margin |
| `.jwks.rateLimitSeconds` | `30` | Min interval between forced refreshes |
| `.jwks.outageToleranceSeconds` | `3600` | How long stale keys stay usable in an outage |
| `.jwks.connectTimeoutMs` / `.jwks.readTimeoutMs` | `2000` / `3000` | JWKS HTTP timeouts |
| `.jwks.sizeLimitBytes` | `65536` | Max JWKS document size |

## TLS, mTLS, and peer identity

All (S). The `--tls-*` triple (above) turns TLS on: mutual TLS on the Raft and edge fan-out ports,
server-side TLS on the API port (the API requests a client certificate only when the auth chain
includes `mtls`).

| Property | Default | Meaning |
|---|---|---|
| `configd.raft.peerIdentity.marker` | `CN` | RDN type carrying the peer node identity |
| `configd.raft.peerIdentity.markerType` | `rdn` | How the marker is carried: `rdn` or `san-uri` |
| `configd.raft.peerIdentity.allowedNodes` | empty | `identity=nodeId` allow-list; required (boot error if empty) once auth+TLS are both on |
| `configd.raft.peerIdentity.trustStore` | shared store | Separate PKCS12 CA for the Raft interior |
| `configd.raft.peerIdentity.trustStorePassword` | Raft store password | Password for the above |

## Audit log

No knob: the tamper-evident audit log (keyed HMAC-SHA256 hash chain) is enabled exactly when auth
is enabled. Its record cap is fixed.

## Replay protection

| Property | Default | Meaning |
|---|---|---|
| `configd.replay.enabled` | `false` | Opt-in timestamp+nonce replay guard on mutating API requests (S). Window (±5 min) and nonce capacity (1M) are fixed. |

## At-rest encryption and KMS

All (S). Enabling encryption is a **one-way door** — read
[known limitations §1](../operations/known-limitations.md#encryption-at-rest-is-off-by-default)
before touching these.

| Property | Default | Meaning |
|---|---|---|
| `configd.raft.encryption.enabled` | `false` | AES-256-GCM at rest (default is HMAC integrity only, plaintext values) |
| `configd.raft.encryption.requireEncrypted` | `false` | Refuse legacy unencrypted records once the plaintext prefix is gone |
| `configd.raft.encryption.kms.provider` | `local` | Key custody: `local` (HKDF from the signing key), `vault-transit`, `aws-kms` or `azure-key-vault`; unknown values fail loudly |
| `configd.security.allowColocatedSigningKey` | `false` | Dev-only opt-out of the "signing key must live off the data volume" boot refusal |

### Vault Transit provider

Prefix `configd.kms.vault.` (module `configd-kms-vault`), used when the provider is
`vault-transit`. All (S). Every key is lowercase and dotted, so each one is settable from the
environment too: the variable is the full key uppercased with `.` → `_`, as listed.

| Suffix | Environment variable | Default | Meaning |
|---|---|---|---|
| `.address` | `CONFIGD_KMS_VAULT_ADDRESS` | required | Vault address, `http(s)://host[:port][/path]`; embedded credentials are refused |
| `.transit.mount` | `CONFIGD_KMS_VAULT_TRANSIT_MOUNT` | `transit` | Transit secrets-engine mount (may be nested, e.g. `team-a/transit`) |
| `.transit.key.name` | `CONFIGD_KMS_VAULT_TRANSIT_KEY_NAME` | required | Transit key name |
| `.namespace` | `CONFIGD_KMS_VAULT_NAMESPACE` | none | Vault namespace |
| `.tls.ca.file` | `CONFIGD_KMS_VAULT_TLS_CA_FILE` | JDK trust | PEM CA for the Vault connection |
| `.aad.context` | `CONFIGD_KMS_VAULT_AAD_CONTEXT` | the cluster signing key's id | AAD context bound into wrap/unwrap (sent base64-encoded); a different value cannot unseal. The default is shared by every node of a cluster; set a distinct value per node to bind each carrier to its node |
| `.bits` | `CONFIGD_KMS_VAULT_BITS` | `256` | Custody-secret bits (128/256/512) |
| `.timeout.ms` | `CONFIGD_KMS_VAULT_TIMEOUT_MS` | `5000` | End-to-end deadline for each provider operation (AppRole login plus the transit call, including reading the response body); max `300000` |
| `.auth.method` | `CONFIGD_KMS_VAULT_AUTH_METHOD` | `approle` | `approle` or `token` |
| `.auth.approle.role.id` | `CONFIGD_KMS_VAULT_AUTH_APPROLE_ROLE_ID` | required for approle | AppRole role id |
| `.auth.approle.secret.id` / `.auth.approle.secret.id.file` | `CONFIGD_KMS_VAULT_AUTH_APPROLE_SECRET_ID` / `..._SECRET_ID_FILE` | one required for approle | AppRole secret id (inline or file) |
| `.auth.token` / `.auth.token.file` | `CONFIGD_KMS_VAULT_AUTH_TOKEN` / `..._TOKEN_FILE` | one required for token | Vault token (inline or file) |
| `.allow.insecure.http` | `CONFIGD_KMS_VAULT_ALLOW_INSECURE_HTTP` | `false` | Accept `http://` to a non-loopback Vault. Strict boolean. Dev/test only: logs a WARNING at every boot |

**Cleartext is refused by default.** Every seal and unseal carries the node's custody secret, and AppRole
login carries the secret id; over `http://` anyone on the path reads them, and the custody secret plus a
copy of the data volume yields every at-rest key. So `http://` is accepted only to a loopback literal
(`127.0.0.0/8`, `[::1]`) or `localhost` - matched literally, never resolved - and otherwise requires
`allow.insecure.http=true`, which logs `WARNING: INSECURE: Vault KMS custody runs over plain http://...`
on each boot. Use `https://`, with `tls.ca.file` for a private CA.

**No proxy.** The provider connects to `address` directly and ignores the JVM-wide `http.proxyHost` /
`https.proxyHost` settings, so a proxy configured for other traffic never sees custody traffic. There is
no proxy key; if Vault is only reachable through one, terminate TLS at a Vault address that is.

**`jdk.httpclient.HttpClient.log`.** This JDK switch is what one reaches for when Vault calls fail, but
its `headers` and `all` categories print every request header unredacted - `X-Vault-Token` included - to
the JDK logger, and `content`/`frames` may print more. The provider cannot turn that off, so when the
property names any of those categories it logs `WARNING: INSECURE: jdk.httpclient.HttpClient.log=...` at
construction. Use `errors,requests` instead, and treat any log already written with headers as holding
a credential (rotate the token or secret id).

**`jdk.internal.httpclient.disableHostnameVerification`.** This JDK switch, set empty or to `true`, turns off
TLS hostname verification for every `java.net.http.HttpClient` in the JVM. Anyone on the network path could
then present any trusted certificate and read the token, the secret id and the custody material. The JDK reads it
once, so a provider cannot turn verification back on for its own connections. The Vault Transit and Azure Key
Vault providers, which use that client, therefore **refuse to build** while it is set. The only exception is
when every https endpoint they would contact is a literal loopback host, as with an emulator. The AWS KMS provider
uses `HttpsURLConnection`, which this switch does not affect. Its JVM-wide equivalents are the programmatic
`HttpsURLConnection.setDefaultHostnameVerifier` and `setDefaultSSLSocketFactory`. A permissive default verifier is
consulted whenever a certificate does not match the host. So the AWS provider pins, on every connection, a verifier
that accepts nothing beyond the standard check, and the JVM's default TLS context.

Failure messages from this provider carry the request path, the HTTP status and a fixed explanation
only; Vault's response body is never quoted, because a proxy in the path can echo the request (and
with it the secret id, token or plaintext) back into it.

### AWS KMS provider

Prefix `configd.kms.aws.` (module `configd-kms-aws`), used when the provider is `aws-kms`. All (S).
Every key is lowercase and dotted, so each one is settable from the environment too.

| Suffix | Environment variable | Default | Meaning |
|---|---|---|---|
| `.key.id` | `CONFIGD_KMS_AWS_KEY_ID` | required | Symmetric KMS key: key id, key ARN, alias name (`alias/...`) or alias ARN |
| `.region` | `CONFIGD_KMS_AWS_REGION` | region of `.key.id` | AWS region; required unless `.key.id` is an ARN, and must agree with it |
| `.endpoint` | `CONFIGD_KMS_AWS_ENDPOINT` | SDK regional endpoint | Endpoint override (VPC interface endpoint, FIPS endpoint, emulator); `scheme://host[:port][/path]`, no user-info, query or fragment |
| `.allow.insecure.http` | `CONFIGD_KMS_AWS_ALLOW_INSECURE_HTTP` | `false` | Permit a plain `http://` `.endpoint` that is not a literal loopback host (`localhost`, `127.x.x.x`, `[::1]`). Logs a WARNING at boot. Strict boolean: `true`/`false` only |
| `.proxy.url` | `CONFIGD_KMS_AWS_PROXY_URL` | none | HTTP CONNECT proxy, `http://host:port` (no credentials). Without it, no proxy is used, whatever the JVM or environment say |
| `.timeout.ms` | `CONFIGD_KMS_AWS_TIMEOUT_MS` | `10000` | End-to-end deadline for each provider operation: credential resolution plus the KMS call with all retries; max `300000` |
| `.attempt.timeout.ms` | `CONFIGD_KMS_AWS_ATTEMPT_TIMEOUT_MS` | half of `.timeout.ms` | Per-attempt limit (also the connect and read timeout), so a stalled attempt leaves budget for a retry; at most `.timeout.ms` |
| `.aad.context` | `CONFIGD_KMS_AWS_AAD_CONTEXT` | boot key id | Value of the EncryptionContext `{"configd:node": <value>}` bound into every seal; a different value cannot unseal. The default is the id the server boots with (the signing-key id), which nodes sharing one signing key have in common: set it per node for a per-node binding |

**How it works.** On first boot the provider draws a 32-byte custody secret from `SecureRandom` and seals it
with `Encrypt`; the carrier records the **key ARN that `Encrypt` reports**, never the alias. Every later boot
calls `Decrypt` once, naming the *configured* key, so a carrier sealed under any other key is refused
(`IncorrectKeyException`) instead of being decrypted with whatever key the blob names. `Encrypt` is used
rather than `GenerateDataKey` because re-sealing an existing secret needs `Encrypt` anyway; one call keeps
the IAM policy to two actions. `healthCheck` is a no-op: KMS has no unauthenticated probe, and the `Decrypt`
that follows reports the same failures. The SDK clients are built and warmed (in memory, no network) before
the deadline starts, so `.timeout.ms` measures the network, not a cold JVM's class initialisation.

**Ambient endpoint overrides.** With `.endpoint` unset, the AWS SDK would otherwise send to an endpoint taken
from its surroundings, in this order: the system properties `aws.endpointUrlKms` then `aws.endpointUrl`, the
environment variables `AWS_ENDPOINT_URL_KMS` then `AWS_ENDPOINT_URL`, the shared config file's `[services ...]`
section (`kms = endpoint_url = ...`), then the profile properties `kms.endpoint_url` and `endpoint_url`; none of
them when `aws.ignoreConfiguredEndpointUrls` / `AWS_IGNORE_CONFIGURED_ENDPOINT_URLS` / the profile's
`ignore_configured_endpoint_urls` is `true`. The provider resolves that endpoint itself, applies exactly the
`.endpoint` rules to it (https or literal loopback, else `.allow.insecure.http=true`; no user-info, query or
fragment), and passes it to the SDK explicitly; anything else fails the boot closed, naming the source but never
the value. The IRSA STS client gets the same treatment for `aws.endpointUrlSts` / `AWS_ENDPOINT_URL_STS` /
`sts.endpoint_url`. Every operation logs the endpoint it uses and where it came from, for example
`AWS KMS provider: KMS endpoint https://vpce-0abc.kms.eu-west-1.vpce.amazonaws.com (from environment variable
AWS_ENDPOINT_URL_KMS)`. A configured `.endpoint` always wins.

**Credentials** come from the SDK default chain, in its order: JVM system properties
(`aws.accessKeyId` / `aws.secretAccessKey`), environment (`AWS_ACCESS_KEY_ID` / `AWS_SECRET_ACCESS_KEY` /
`AWS_SESSION_TOKEN`), web identity (IRSA: `AWS_WEB_IDENTITY_TOKEN_FILE` + `AWS_ROLE_ARN`), the shared profile
(`AWS_PROFILE`), the container credential endpoint (ECS / EKS Pod Identity), then EC2 instance metadata. There
is deliberately no Configd setting for an access key: prefer IRSA or an instance or task role, so no long-lived
key sits in Configd's configuration. The web-identity step's STS call uses the provider's own HTTP client, so
it honours the same deadline, proxy and endpoint rules (an `AWS_ENDPOINT_URL_STS` for a regional or VPC STS endpoint is validated as above).
A profile that itself assumes a role or uses SSO builds its STS/SSO client through the SDK defaults, which do
honour JVM proxy settings; use IRSA or a role-bearing runtime instead.

**Least-privilege IAM.** The node's principal needs exactly `kms:Encrypt` and `kms:Decrypt` on the one key
(no `kms:DescribeKey`, no `kms:GenerateDataKey`). Pin the EncryptionContext so the role can only seal and
unseal Configd custody secrets, and, with one role per node and a per-node `.aad.context`, only its own:

```json
{
  "Version": "2012-10-17",
  "Statement": [{
    "Sid": "ConfigdCustodySeal",
    "Effect": "Allow",
    "Action": ["kms:Encrypt", "kms:Decrypt"],
    "Resource": "arn:aws:kms:eu-west-1:111122223333:key/1234abcd-12ab-34cd-56ef-1234567890ab",
    "Condition": {
      "StringEquals": {
        "kms:EncryptionContext:configd:node": "<this node's aad.context>",
        "kms:EncryptionAlgorithm": "SYMMETRIC_DEFAULT"
      },
      "ForAllValues:StringEquals": { "kms:EncryptionContextKeys": ["configd:node"] }
    }
  }]
}
```

The `Resource` is the key ARN even when `.key.id` is an alias. The key policy must also allow the principal,
either directly or by delegating to IAM. The EncryptionContext is recorded in CloudTrail for every call.

**Rotation.** KMS automatic or on-demand rotation keeps the key ARN; KMS decrypts old carriers with the old
backing key and seals new ones with the current one, so no Configd action is needed and the keyring term stays
`1`. Do **not** re-point `.key.id`'s alias, or change `.key.id`, on a live deployment: the existing carrier was
sealed under the old key and is refused under any other, by design. A multi-Region key's replica may unseal a
carrier sealed by its primary.

**Failure messages** carry the API, the HTTP status, an error code only if it is one KMS defines, a request id
only if it is UUID-shaped, and a fixed explanation. The service message, SDK messages and transport messages
are withheld and never chained, because an echoing endpoint or proxy can put the plaintext, the ciphertext or
the signed request in any of them. Configured URLs are quoted as `scheme://host[:port]` only.

**Tested against moto, not real AWS.** The provider's contract suite runs per PR against an in-process fake
(real SigV4 verification, real AES-GCM with the EncryptionContext as AAD, `KeyId` checked on `Decrypt`), and
nightly against the [moto](https://github.com/getmoto/moto) emulator (`motoserver/moto:5.2.6`) with moto's IAM
enforcement switched on. Moto checks SigV4 signatures, rejects unknown access keys and evaluates identity-policy
**actions**; it does **not** enforce key policies, identity-policy resources or `Condition`s (so the
EncryptionContext condition above is untested), its EncryptionContext binding is real AES-GCM AAD but
built by concatenating keys and values, it answers a wrong-key `Decrypt` with `AccessDeniedException` where AWS
answers `IncorrectKeyException`, and its key rotation does not change key material. Neither has a real
credential chain: IRSA is exercised against the fake's STS. Validate against a real KMS key in a
non-production account before relying on it.

### Azure Key Vault provider

Prefix `configd.kms.azure.` (module `configd-kms-azure`), used when the provider is `azure-key-vault`. All (S).
Every key is lowercase and dotted, so each one is settable from the environment too.

| Suffix | Environment variable | Default | Meaning |
|---|---|---|---|
| `.key.id` | `CONFIGD_KMS_AZURE_KEY_ID` | required | Key Vault **key** identifier, `https://<vault>.vault.azure.net/keys/<name>[/<version>]`. RSA (`RSA` or `RSA-HSM`, 2048-4096 bits) with `wrapKey` and `unwrapKey` in its key operations. A `/secrets/` identifier and a Managed HSM (`*.managedhsm.*`) are refused |
| `.aad.context` | `CONFIGD_KMS_AZURE_AAD_CONTEXT` | boot key id | Associated data bound into every seal; a different value cannot unseal. The default is the id the server boots with (the signing-key id), which nodes sharing one signing key have in common: set it per node for a per-node binding |
| `.timeout.ms` | `CONFIGD_KMS_AZURE_TIMEOUT_MS` | `15000` | End-to-end deadline for each provider operation: the token exchange plus every Key Vault request, retries included; max `300000` |
| `.attempt.timeout.ms` | `CONFIGD_KMS_AZURE_ATTEMPT_TIMEOUT_MS` | half of `.timeout.ms` | Per-attempt connect, response and read timeout, so a stalled attempt leaves budget for a retry; at most `.timeout.ms` |
| `.proxy.url` | `CONFIGD_KMS_AZURE_PROXY_URL` | none | HTTP CONNECT proxy, `http://host:port` (no credentials), for Key Vault and the token endpoints. Without it no proxy is used, whatever the JVM or `HTTPS_PROXY` say |
| `.tls.ca.file` | `CONFIGD_KMS_AZURE_TLS_CA_FILE` | JDK trust | PEM bundle that **replaces** the trust anchors for every TLS connection the provider makes (Key Vault and Entra ID alike): for Azure Stack Hub, a TLS-inspecting egress, or an emulator |
| `.allow.insecure.http` | `CONFIGD_KMS_AZURE_ALLOW_INSECURE_HTTP` | `false` | Accept a plain `http://` managed-identity endpoint that is neither a literal loopback host nor the IMDS address `169.254.169.254`. Logs a WARNING at boot. Strict boolean. Key Vault itself is always https: the Azure SDK never sends a bearer token over http |
| `.managed.identity.client.id` | `CONFIGD_KMS_AZURE_MANAGED_IDENTITY_CLIENT_ID` | `AZURE_CLIENT_ID`, else system-assigned | Client id of the user-assigned managed identity to use |
| `.challenge.resource.verification` | `CONFIGD_KMS_AZURE_CHALLENGE_RESOURCE_VERIFICATION` | `true` | The SDK's check that Key Vault's authentication challenge names a resource the vault host belongs to. `false` is accepted only for a vault on a literal loopback host (an emulator) |
| `.identity.instance.discovery` | `CONFIGD_KMS_AZURE_IDENTITY_INSTANCE_DISCOVERY` | `true` | Microsoft Entra instance discovery (authority validation) for workload identity. `false` for a private cloud or Azure Stack authority that Microsoft's discovery service does not know |

**How it works.** RSA `wrapKey` takes no associated data, so on its own it could not bind a carrier to a node the way
the Vault and AWS providers do. Each seal therefore draws a fresh 256-bit key K, has Key Vault wrap K with
**RSA-OAEP-256**, and seals the 32-byte custody secret locally with **AES-256-GCM** under K. The GCM associated data is
the carrier format, the versioned key id, the wrapped K and `.aad.context`, so a carrier copied to a node with another
context, or with any part edited or spliced, fails its integrity check. K lives in memory only for one seal or unseal
and is wiped afterwards; the custody secret itself never leaves the process. All of this sits inside the carrier blob
(`raft-kms-root`); the KMS SPI is unchanged. Key caching is disabled, so every wrap and unwrap is a Key Vault operation
(audited in the vault's logs) rather than a local public-key operation. The SDK clients and the identity library are
warmed in memory (no network) before the deadline starts, and `healthCheck` is a no-op: Key Vault has no
unauthenticated probe, and the unseal that follows reports the same failures.

**Key versions.** The carrier records the **versioned** key identifier (`kid`) Key Vault reports for the wrap, and
unseal names exactly that version and checks that Key Vault reports it back. With an unversioned `.key.id`, each seal
first reads the key's current version (`keys/get`) and wraps under it; with a versioned `.key.id` it wraps under that
version and needs no read permission. A carrier sealed under another key or vault than `.key.id` is refused before any
request, by design.

**Rotation, and the version-disable hazard.** Rotating the key (manually or by a rotation policy) adds a version.
Existing carriers keep unsealing with the version that sealed them; nodes provisioned afterwards seal under the new
current version; the keyring term stays `1`. Configd has no online re-seal: a node's carrier names its sealing version
for as long as that node's data lives. **Disabling or purging an old version therefore breaks every carrier sealed
under it**, and those nodes refuse to boot (fail closed, HTTP 403 or 404 from `unwrapKey`) until the version is
enabled again. Keep every version that any carrier names enabled (each carrier's `azureKeyId` context entry and its
`KeyId` reference say which). Turn on soft delete and purge protection on the vault: a purged key cannot be recovered,
and neither can the data it custodies.

**Credentials** come from an explicit chain: **workload identity**, then **managed identity**. Not
`DefaultAzureCredential`, which also tries the environment's client secret or certificate, the shared token cache and
the developer tools (Azure CLI, PowerShell, azd, IntelliJ, VS Code); on a server any of those can turn a credential that
was never meant for Configd into its Key Vault identity. There is deliberately no client-secret or certificate setting.
- *Workload identity* (AKS) reads `AZURE_FEDERATED_TOKEN_FILE`, `AZURE_CLIENT_ID`, `AZURE_TENANT_ID` and
  `AZURE_AUTHORITY_HOST`, which the workload-identity webhook injects
  ([Microsoft Learn](https://learn.microsoft.com/en-us/azure/aks/workload-identity-overview)), as azure-core does: system
  property first, then environment variable. The step runs only when the token file is set; a token file without the
  tenant or client id fails the boot rather than falling through to another identity. AKS identity bindings (the token
  proxy) are not supported.
- *Managed identity* uses whichever source msal4j detects from the environment: App Service (`IDENTITY_ENDPOINT` +
  `IDENTITY_HEADER`), Cloud Shell (`MSI_ENDPOINT`), Azure Arc (`IDENTITY_ENDPOINT` + `IMDS_ENDPOINT`), else IMDS.
  Service Fabric (`IDENTITY_SERVER_THUMBPRINT`) is refused: msal4j sends that request on its own HTTP client, outside the
  provider's proxy and deadline controls.

A configured step that fails (Entra rejects the assertion, say) ends the chain. The token is requested for the
credential's own tenant: the tenant named in Key Vault's authentication challenge is dropped, so a vault cannot steer
which tenant the node authenticates to. Every operation logs the chain it built, for example `Azure Key Vault provider:
credential chain workload identity (client ..., tenant ..., authority https://login.microsoftonline.com from the Azure
public cloud default), then managed identity (IMDS at http://169.254.169.254 from the IMDS default, system-assigned)`.

**Ambient endpoints.** Key Vault's address comes only from `.key.id`. Every token endpoint the SDK would take from the
process is resolved and validated by the provider first: `AZURE_AUTHORITY_HOST` must be `https://host[:port]/`;
`AZURE_REGIONAL_AUTHORITY_NAME` (which azure-identity reads from the process whatever configuration a credential is
given, and which re-points the token request at a regional host) is refused; and the managed-identity endpoint
(`IDENTITY_ENDPOINT`, `MSI_ENDPOINT`, `IMDS_ENDPOINT`, `AZURE_POD_IDENTITY_AUTHORITY_HOST`) must be https, a literal
loopback host, or the IMDS address, else `.allow.insecure.http=true`. No user-info, query or fragment anywhere.
The managed-identity endpoint is checked even when workload identity is configured, because it is the chain's next
step.
Anything else fails the boot closed, naming the source but never the value. The SDK builders are given
`Configuration.NONE`, so `AZURE_HTTP_LOG_DETAIL_LEVEL`, `AZURE_REQUEST_*_TIMEOUT`, `AZURE_REQUEST_RETRY_COUNT`,
`HTTPS_PROXY` and the JDK's `https.proxyHost` family have no effect.

**Logging.** HTTP logging is forced to `NONE` in code: `AZURE_HTTP_LOG_DETAIL_LEVEL=body_and_headers` would otherwise
log the wrap request, which carries K. The Azure SDK's own loggers (azure-core, azure-identity, msal4j, reactor; all
relocated under `io.configd.kms.azure.shaded`) are switched off, because azure-core logs an HTTP failure's message,
which quotes the response body, before throwing it. The provider's own log lines and failure messages are the
diagnostics.

**Least-privilege RBAC.** Use a vault on the Azure RBAC permission model and assign the node's identity the built-in
**Key Vault Crypto Service Encryption User** role (`e147488a-f6f5-4113-8e2d-b22465e65bf6`) on the one key: its data
actions are exactly `Microsoft.KeyVault/vaults/keys/read`, `.../keys/wrap/action` and `.../keys/unwrap/action`
([Microsoft Learn](https://learn.microsoft.com/en-us/azure/role-based-access-control/built-in-roles/security#key-vault-crypto-service-encryption-user)).
**Key Vault Crypto User** also works but adds encrypt, decrypt, sign, verify, update and backup. With a versioned
`.key.id`, a custom role with only `wrap/action` and `unwrap/action` suffices. Scope the assignment to the key, not the
vault.

**Failure messages** carry the operation (getKey, wrapKey or unwrapKey), the HTTP status, Key Vault's error code and
inner code only if they are ones Key Vault uses (`Forbidden/ForbiddenByRbac`, `KeyNotFound`, `BadParameter`,
`Throttled`, ...), a request id only if it is GUID-shaped, and a fixed explanation. Service, SDK, identity-library and
transport messages are withheld and never chained, because an echoing endpoint or proxy can put K, the wrapped key or
the bearer token in any of them. Configured URLs are quoted as `scheme://host[:port]` only.

**Tested against Lowkey Vault, not real Azure.** The provider's contract suite runs per PR against an in-process fake
(real https, the bearer-challenge handshake, real RSA-OAEP-256 under real RSA keys, versioned key ids) with the
workload-identity step running against an in-process Entra token endpoint, and nightly against
[Lowkey Vault](https://github.com/nagyesta/lowkey-vault) (`nagyesta/lowkey-vault:7.4.30`). Lowkey implements
RSA-OAEP-256 wrap and unwrap, versions and rotation, and answers the bearer challenge; it **accepts any bearer token and
has no RBAC**, so credential and permission failures are not judged by it (the bad-credential case is rejected by the
fake Entra endpoint instead), and it requires `encrypt`/`decrypt` in a key's operations for wrap and unwrap, which Azure
does not. Lowkey's challenge names `localhost`, so the ITs set `.challenge.resource.verification=false`, which real
vaults never need. Managed HSM is untested and refused. Validate against a real vault in a non-production subscription
before relying on it.

A sealed-root carrier (`raft-kms-root`) records the provider that sealed it. Booting with a different
`configd.raft.encryption.kms.provider` - including `local`, or encryption off - is refused before any KMS
is contacted.

## Write admission and public-bind guard

| Property | Default | Meaning |
|---|---|---|
| `configd.write.maxInflightProposals` † | `1024` | Write-admission cap; excess is shed as `429`. `0` disables. Effectively system-property-only — a YAML entry is silently ignored (S) |
| `configd.security.allowInsecurePublicBind` | `false` | The server refuses to boot bound to a non-loopback address with auth off; this acknowledges that posture deliberately (S) |

The global write rate limiter (10 000/s, burst 10 000) is fixed, not tunable.

## Edge fan-out (server side)

| Property | Default | Meaning |
|---|---|---|
| `configd.edge.fanout.filter` | `on` | Server-side prefix filtering for opted-in edges; set `off` when an untrusted relay tier terminates fan-out (S) |
| `configd.edge.preAuthMaxFrameBytes` | `16384` | Pre-auth frame size cap (DoS bound) (S) |
| `configd.edge.maxAuthTokenBytes` | `8192` | Max AUTH-frame token size (S) |
| `configd.edge.authTtlMs` | `3600000` | Static-token edge session lifetime (S) |
| `configd.edge.firstFrameDeadlineMs` † | `10000` | Pre-SUBSCRIBE first-frame deadline (slowloris guard) (S) |
| `configd.edge.authWorkerThreads` † | cpus | Edge-auth (PBKDF2) worker pool |
| `configd.edge.authWorkerQueueDepth` † | threads×8 | Edge-auth queue depth |
| `configd.edge.netty.workerThreads` † | `max(2, cpus)` | Fan-out worker threads |

## Edge node process

| Property | Default | Meaning |
|---|---|---|
| `configd.edge.accept_filtered` † | `off` | Opt this edge into server-side prefix filtering |
| `configd.edge.metricsScrapeToken` † | none = open | Bearer token protecting the edge `/metrics` endpoint (S) |

## HTTP transport tuning

Same knob set on both HTTP servers — replace `<svc>` with `server` (control-plane API) or `edge`
(edge read API). All †.

| Property | Default | Meaning |
|---|---|---|
| `configd.<svc>.netty.workerThreads` | `max(2, cpus)` | HTTP worker threads |
| `configd.<svc>.netty.requestTimeoutMillis` | `30000` | Whole-request arrival deadline |
| `configd.<svc>.netty.idleTimeoutMillis` | `60000` | Idle-connection reaping |
| `configd.<svc>.netty.maxRequestBytes` | `1048576` | Max request size (`413` beyond) |

## Shutdown

| Property | Default | Meaning |
|---|---|---|
| `configd.shutdown.drainQuietMs` | `2000` at N>1, `0` at N=1 | Readiness-drain quiet period before exit on `SIGTERM` |
