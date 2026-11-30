# Known limitations

This is the honest, current statement of what Configd does not do, or does with caveats. These are
deliberate scoping choices and measured gaps, not surprises. Pair this with the
[consistency contract](consistency-contract.md) for the formal guarantees and the
[deployer must-knows](deployer-must-know.md) for the deployment conditions the server does not enforce
for you.

- [Encryption at rest](#encryption-at-rest-is-off-by-default)
- [Watches: ordering, topology, and the security model](#watches-ordering-topology-and-the-security-model)
- [Sharding and leadership](#sharding-and-leadership)
- [The edge node across a topology epoch change](#the-edge-node-across-a-topology-epoch-change)
- [Authorization: LIST is defined but not exposed](#authorization-list-is-defined-but-not-exposed)
- [What's measured, and what isn't](#whats-measured-and-what-isnt)

## Encryption at rest is off by default

Configd can encrypt data at rest, but it is **off by default**. With encryption off, all config
values - including `secure/` (strong-read) keys - are stored as plaintext bytes in the control-plane
HAMT, WAL, and snapshot, protected only by an integrity envelope (HMAC-SHA-256, ADR-0042), which
detects tampering but provides no confidentiality. At edge nodes, `secure/` values are kept in-memory
only and never written to disk, which bounds but does not remove the exposure.

The `secure/` namespace is a *freshness* guarantee, not a security one. `secure/` (the strong-read key
class, ADR-0030 INV-1) means a key is always read fresh - linearizable, fail-closed, never served stale
- for security-critical decisions like ACL/auth revocations, kill-switches, and legal gates. It does not
mean the value is encrypted or confidential. Naming a key `secure/...` buys read freshness, not secrecy.
With encryption off, do not store secret material (passwords, tokens, private keys, PII) in Configd -
use a dedicated secret manager and keep only non-secret references in Configd.

**Turning encryption on.** Set `-Dconfigd.raft.encryption.enabled=true` (or env
`CONFIGD_ENCRYPTION_AT_REST=true`). This encrypts the WAL, snapshot blob, and durable Raft state with
node-local AES-256-GCM at the ADR-0042 seam (an `algId=2` envelope; the GCM tag replaces the HMAC, the
CRC32C corruption layer stays). The default `local` key provider derives the encryption root by HKDF
from the cluster signing key, domain-separated from the integrity/audit keys. Two external KMS
providers also ship for off-host key custody and are discovered via `ServiceLoader`: Vault Transit
(`configd-kms-vault`, select `-Dconfigd.raft.encryption.kms.provider=vault-transit`) and AWS KMS
(`configd-kms-aws`, select `aws-kms`) and Azure Key Vault (`configd-kms-azure`, select `azure-key-vault`). Each seals the per-node custody secret in a versioned
`raft-kms-root` carrier. No wire-format change, no cluster-wide key
distribution. See [`deployer-must-know.md` section 1](deployer-must-know.md) for the full enabling
procedure and operator warnings.

**Enabling is a one-way door.** Once any `algId=2` record is written, encryption cannot be disabled and
the binary cannot be rolled back to a pre-encryption version - recovery fails closed (a non-encrypting
reader refuses the `algId=2` records). There is no supported disable path; treat it as permanent for a
given data directory. Enabling on a node with existing plaintext/HMAC (`algId=0/1`) records does not
rewrite them - they stay plaintext until a snapshot/compaction; enable from first boot or force a
compaction, and use `-Dconfigd.raft.encryption.requireEncrypted=true` to refuse legacy records once the
plaintext prefix is gone.

**Fate-sharing and key rotation.** With the `local` provider, confidentiality fate-shares with the
signing key: a signing-key compromise decrypts all at-rest data. Key rotation is non-destructive by
construction (`NodeKeyring`): the persisted, dual-slot keyring holds independent random per-term roots,
so a term rotation (`rotateTerm`) or a signing-key rotation (`rewrapForNewSigningKey`, which rewraps
every retained root under the new signing key's KEK before the swap) leaves all prior `algId=2` data
readable - old-term data still decrypts. Term rotation has an online trigger: the ADMIN-gated
`POST /v1/admin/keyring/rotate` durably appends a fresh per-term root and advances the active term on
disk (non-destructive - every retained root still loads). It is serialized so only one rotation runs at
a time, and refused while auth is off. New writes adopt the new term after the next restart (do a rolling
restart across the cluster); old-term data keeps decrypting throughout. Signing-key rotation
(`rewrapForNewSigningKey`) remains an offline, operator-serialized maintenance action on a stopped node.
Key loss is still permanent: back up the signing key before enabling encryption, because
losing or destroying it means permanent, unrecoverable loss of all encrypted data. Off-host key custody
is available via the external Vault Transit, AWS KMS and Azure Key Vault providers above; other custody
backends (GCP KMS, Azure Managed HSM, an HSM/PKCS#11 provider) can be added behind the same
`KmsProviderFactory` SPI without a core edit, but none besides `local`, `vault-transit`, `aws-kms` and
`azure-key-vault` ship today. The AWS KMS provider is tested against the moto emulator, not against real
AWS; see [Configuration](../wiki/Configuration.md#aws-kms-provider). The Azure Key Vault provider is tested
against the Lowkey Vault emulator, which accepts any token and has no RBAC, not against real Azure; and
disabling a key version that a carrier names stops that node booting; see
[Configuration](../wiki/Configuration.md#azure-key-vault-provider).

**Not encrypted at rest.** The audit log stays HMAC-only, so audit metadata (config key names,
principals) is integrity-protected but not confidential; encrypting it is a follow-up. On multi-shard
deployments, the GCM AAD binds the artifact-type magic but not the Raft group ID, and one key manager is
shared across all groups - nonce uniqueness is global and safe, but cross-group at-rest *integrity* (a
record spliced from group B's WAL into group A's) is caught only by the Raft log-consistency layer and
the per-shard durability anchor, not the envelope AAD. Binding the group ID into the AAD would be the
tighter belt before a multi-shard deployment relies on envelope-level cross-group integrity.

**Write-path overhead (measured, release SHA `eb9b293`).** Encryption on vs. off, single node, 256 B
values: sustained throughput knee 1210 -> 1180 w/s (-2.5%), commit latency p50 7.65 -> 7.77 ms (+1.5%),
p99 14.6 -> 36.4 ms (+150%). The cost is tail-weighted (per-record AES-GCM plus ciphertext allocation
roughly doubles p99). This is a single loopback node, so it measures the local encrypt-on-write cost
only (no cross-node replication fsync in the path) - a floor. See git history:
`docs/measurement/ec2-drive-to-green-2026-07-02/gate7-final/`.

## Watches: ordering, topology, and the security model

The RFC section 2 driver-protocol watch surface is implemented server-side on the edge endpoint
(`--edge-port`): the `0x02` wire (the `WATCH_*` frames and per-shard cursor vector), the
multiplex/filter veneer, a whole-target authorization gate (`READ` and `WATCH`, reject-not-filter,
fail-closed), per-watch target-filtered delivery with catch-up snapshots, and bounded revocation under
a live ACL reload. Multi-shard (N>1) client-facing watches are served by a server-side aggregating
coordinator: one session core per covered shard behind a single connection, every event tagged
`(gid, S)`, a per-shard cursor vector, coalesced `WATCH_CREATED`/`WATCH_PROGRESS` vectors, and
independent per-shard resume. Every serving node hosts replicas of all N Raft groups, so the
scatter-gather is in-process and leadership-independent.

A conforming Java reference client (`configd-client` plus `-core`/`-http`/`-edge`) and a
`configd-conformance` suite ship and are wired into CI, exercising both planes against golden wire
vectors - watches are consumable out of the box on the JVM. Drivers in other languages are buildable
from the stand-alone RFC (`docs/rfc/driver-protocol/`) and validate against the same goldens, but none
ship yet. The legacy pull pattern (`GET /v1/config/{key}`, optionally linearizable) plus the edge
bounded-staleness read path with version cursors remains a supported read path.

**Guarantees you can rely on:** per-key and per-shard order (never cross-shard or global); batch-atomic
per shard-commit; at-least-once delivery with `(gid, S)` dedup (the driver drops `S <= cursor[gid]`);
bounded staleness on edge-served watches (ordered, not linearizable - use the strong-read path for
read-after-write); bounded revocation latency (at most the edge idle-poll interval after an `_acl/`
reload).

**Ordering is per-shard, never global.** Two events with different `gid` are concurrent - a driver must
not infer order from arrival sequence, from `S` magnitude across shards, or from the commit timestamp (a
per-leader wall clock). An initial snapshot at N>1 is per-shard-current (each covered shard snapshots at
its own sequence, captured at a different instant), not a cross-shard consistent cut - there is no
global clock to take one against. A globally-ordered cross-shard watch is out of scope by design, not
merely deferred.

**Completeness stalls, never lies.** Coverage is driven by the shard set, never inferred from the
client's cursor. A lagging or unreachable shard surfaces as a frozen `WATCH_PROGRESS` component while
the server clock keeps advancing - never a silent gap, and it never fails the whole watch; healthy
shards keep delivering.

**Backpressure is shared across a connection's shards.** The shard substreams behind one connection
share a single connection-level cursor-ack and a single slow-consumer fate, so one slow shard can
demote its siblings. Per-(watch, shard) flow control is not built - segregate latency-sensitive watchers
onto their own connections.

**`GAP_UNRECOVERABLE` recovery is re-list plus re-create.** When a component falls too far behind even
for a snapshot, the server cancels the watch with no `oldest` vector; a driver recovers by re-listing
current state and re-creating the watch from its own last-held cursor vector. A per-shard `oldest`
smart-resume payload is not built yet.

**A snapshot reaches the application as a base: apply it as a replacement.** Whenever a watch starts a shard from a
catch-up snapshot (an initial-state request, a catch-up after falling behind, or a re-bootstrap after a gap or a
corrupt cursor file, including one that happens after a process restart), the Java client emits a `WatchEvent`
whose `isBase()` is true. Its changes are the complete state of the watch's target within that shard; every key of
the target the application holds from that shard and that is not listed has been deleted, including when the list
is empty. Merging a base as ordinary upserts keeps deleted values alive. The events that delivered a key carry its
shard (`gid`), so an application that persists its own copy should persist each key's `gid` with it, and record it
anew whenever an event delivers the key. A shard that holds no data has no snapshot, and its base is an empty one at
version 0. Within one topology epoch a key never changes shard. A reshard (a new topology epoch) can renumber shards
and move a key to another `gid`: the client then sends an empty base for every shard of the old epoch that the new
epoch does not have, and a base for every shard of the new epoch. An application that applies each base to the keys
it holds under that `gid` converges, though a key that moved can be absent between two of those bases. If the
client's own cursor record cannot be read, it no longer knows which shards the old epoch had; an application whose
state outlives the process should then discard its state for any `gid` that the new bases do not cover.

**Every event carries its topology epoch: compare positions as (epoch, sequence).** `WatchEvent.topologyEpoch()` and
`ConfigChange.topologyEpoch()` name the topology epoch an event was served at. A reshard restarts sequences, so a
position of a newer epoch is later whatever its sequence (`comparePosition` compares them). The empty bases a reshard
sends for dropped shards are at the new epoch. An application whose state outlives the process persists, per shard,
the (epoch, sequence) of the last event it applied, ignores a base of that shard below it, and drops a change event
at or below it. The client saves its cursor only after the application has the events before it, so after a crash in
between, the restarted watch resumes from an older cursor, and a serving node that lags behind the application can
serve an older base; without that rule the application would move back until a caught-up node streams the newer
commits again. Passing the application's own persisted position as `WatchOptions.resume` makes it the client's
floor as well.

**A re-hydration never moves the application back.** A watch that asks for its bases again (after a gap, a corrupt
cursor file, a reconnect of a shared connection, or a reconnect while a shard has never been written) keeps every
shard's position as a floor. A base from a serving node that lags behind that position is not applied, and the
client reconnects until a serving node has caught up, so neither the application's state nor `Watch.cursor()`
regresses within a process. Across a restart the client's floor is its persisted cursor, which can trail the
application; the epoch rule above covers that window.

**A subscription's change stream carries every snapshot as a base too.** When a `subscribeFullStore` or
`subscribePrefixes` subscription loads a snapshot (its initial hydration, a catch-up, a re-bootstrap after a gap, a
reconnect the server answers with a snapshot, or the first hydration after a restart), its `ConfigChange` stream
carries a `DELETE` for each key the subscription's view held and the snapshot does not, a `PUT` for every key in the
snapshot, and then one change of kind `BASE`, all at the snapshot's sequence, even when the snapshot is empty. An
application that keeps its state in memory, for no longer than the subscription, converges to `view()` by applying
`PUT` and `DELETE`. An application whose state outlives the process must also handle `BASE`: at a `BASE` at (epoch
`e`, version `s`), drop every key whose latest change is from an older epoch, or from epoch `e` at a version below
`s`. A restarted client starts with an empty view, so it cannot emit a `DELETE` for a key deleted while it was down,
and only the `BASE` removes it. A topology change restarts versions, so a version rule without the epoch keeps a key
the new epoch deleted. Such an application persists each key with the (epoch, version) of its latest change, and the
position of the last change it applied, and ignores a change (a base's own changes and its `BASE` included) below
that position, so a lagging serving node cannot move it back after a restart. A base covers the whole subscription, not one shard. A subscriber sees the changes
applied after it subscribes, so subscribe before hydration to see the initial state on the stream. A prefix
subscription's view and stream hold only keys under its prefixes, whatever the server sends.

**A restarted subscription always re-hydrates from a snapshot.** The view lives only in memory, so a subscription in a
new process subscribes from cursor 0 even when its cursor was persisted (a `dataDir` or a custom `cursorStore`), and
`awaitHydrated` returns only once the view holds the whole state. Every restart therefore transfers one snapshot of
the subscription. The persisted cursor is a floor: the client never hydrates from a server whose state is older than
what it applied before the restart, and keeps retrying (with backoff, across endpoints) until one has caught up. A
server whose store was intentionally reset below that floor never qualifies. To accept it, delete the subscription's
cursor record: with a `dataDir`, the file `cursor-<base64url of the key>.dat`, where the key is `sub:full` or
`sub:` followed by the comma-joined prefixes.

**Shard reach depends on target kind.** A KEY watch resolves to exactly one shard; a PREFIX, FULL, or
whole-chain target scatters to all shards and is authorized over the whole target (it requires the
root-scope grant). `scope` itself carries no authorization isolation today - the gate, store keys, read
path, and filter are uniformly scope-blind over a flat keyspace, so watches are effectively single-scope
(GLOBAL) until scope-aware ACLs land.

**Security model a deployer should know** (the watch path is internally sound; these are
system-boundary and deployment conditions):

- **The legacy whole-store `SUBSCRIBE` feed is co-resident on the same port.** The same `--edge-port`
  also serves the pre-existing whole-store `SUBSCRIBE` fan-out (the trusted server-to-edge backbone,
  ADR-0038). With auth on, it is gated at admission on a whole-store READ cover - a root-prefix `READ`
  grant with no intersecting deny; `WATCH` is not required, since `SUBSCRIBE` is a read feed. A cert
  that completes the mTLS handshake but lacks root READ is refused before any frame flows, so a
  watch-only principal can no longer escalate to the whole store via `SUBSCRIBE`. The edge/hydration
  identity (the edge node's cert DN) must hold READ over the root prefix `""` or edge hydration is
  refused. Authentication is not authorization: the gate is active only when ACL/auth is enabled (an
  `--auth-token` is set), which is decoupled from TLS. With auth off but mTLS on, the authorizer is
  absent, so every valid edge cert still pulls the whole store - per-cert trust plus network
  segregation is the operator's only control in that posture. Over a plaintext edge port with auth on,
  the identity is the literal `"plaintext"`, denied unless `"plaintext"` holds root READ.
  `SUBSCRIBE` is authorized once at admission and never re-checked - revoking an edge identity's root
  READ does not tear down its existing feed; revoke by disconnecting the session or rotating the edge
  cert. At N>1 this legacy plane serves only the primary shard's keys (a partial keyspace view), so the
  server refuses a legacy `SUBSCRIBE` connection per-connection at N>1 unless the operator sets
  `-Dconfigd.edge.allowPartialShardView=true` to accept that partial view explicitly. The flag gates only
  this legacy plane - a multi-shard WATCH is served at N>1 regardless, and at N=1 the flag is never
  consulted.
- **Server-side prefix filtering (ADR-0045), default on, is a trusted-domain posture.** A prefix-scoped
  edge that opts in (`configd.edge.accept_filtered=on`, `0x03` wire) has its stream filtered to its
  prefix set server-side, cutting egress. Whole signed deltas are dropped, never rewritten - per-delta
  Ed25519 authenticity stands - and strong-read (`secure/`) keys are always shipped. The edge trusts the
  server's covered-through assertion on the heartbeat. A genuine data-loss gap is still caught
  server-side and re-snapshotted; a delivered notification whose position regresses below the applied
  version is caught edge-side and resynced; but a well-formed suppression of a matching delta behind a
  correct covered position is not edge-detectable - sound only within the co-located mTLS domain. Set
  `configd.edge.fanout.filter=off` (restore the full chain) the moment a separate or untrusted relay
  tier terminates the fan-out.
- **The always-shipped strong-read prefix set can drift.** It is the hardcoded `secure/` default on the
  edge but config-driven (`--strong-read-prefixes`) on the server. If an operator overrides the server's
  strong-read prefixes, the two could drift, so the edge might not treat a server-strong-read key as
  always-shipped. Not exploitable today, since strong-read reads bypass the edge copy entirely via the
  linearizable root ReadIndex - but this should be closed (thread the configured set to the edge) before
  any edge-local-serve feature for strong-read keys.
- **mTLS plus an explicit grant is required.** A watch needs a verified cert DN and an explicit `READ`
  and `WATCH` grant to that DN; without mTLS, all watches are rejected. The default config grants watch
  only to `root`, so out of the box no edge cert can watch until the operator adds an `_acl/` grant.
- **The reserved-prefix (`_acl/`, `_system/`) ADMIN gate is enforced at the HTTP boundary, not yet
  mirrored in the watch gate.** A KEY or PREFIX watch cannot name a reserved key directly, but a FULL or
  whole-chain watch does span them - it is gated by the root-only full-scope grant, so no non-root
  principal can observe reserved keys via any watch kind today. Moving the reserved-prefix rule into the
  shared ACL service so every gate inherits it directly is a follow-up.

**Per-connection fairness.** All watches on one connection share a single cursor, ack, and backpressure
fate - a slow watch can demote its siblings; per-watch fairness is not built. A connection-level catch-up
snapshot maps to the first (drain-owning) watch on that connection, and every other watch on the shard then gets a
base of its own. So does a watch that joins the connection asking for the existing state, including one the client
re-creates there after a gap, and every watch the client re-creates when the shared connection reconnects: a shared
watch has no resume of its own, so it asks for its bases again, and a commit made while the connection was down (a
delete included) reaches it through them. While such a base is sent, the shard's other watches on that connection
wait for it.

**What a client holds for a slow application is bounded in bytes too.** A watch (both modes) or a subscription stops
reading once 4096 events or changes, or the smaller of `HostileServerLimits.maxSnapshotTotalBytes` (default 512 MiB)
and 64 MiB of them, wait for the application. It then stops acknowledging, and the server's slow-consumer ladder
demotes the connection; nothing is dropped, and reading resumes once the application takes events again. A single
base larger than that bound is still delivered whole. Lowering `maxSnapshotTotalBytes` lowers both bounds. A
reactive subscriber that cancels, or whose `onNext` throws, takes nothing again: the client drops what it held for
it and holds nothing more, so the connection keeps reading (a subscription's `view()` stays current). A watch's
`cursor()` and persisted cursor then never move past an event the subscriber did not take; close the watch to end
it.

**Not built:** the disjoint sharded-edge topology (edges serving shard subsets, with the driver merging
client-side over the same wire, more connections); per-watch flow control; the `prev_value` /
leader-served / long-poll-gateway named extensions; moving the reserved-prefix rule into the shared ACL
service.

### A damaged client replay floor fails closed

A `full_chain_verify` watch and a VERIFY-mode `subscribe` persist a per-shard **signing-epoch high-water** -
the replay floor a signed base or delta must clear (RFC 02 W8-4a/W8-4b) - in small CRC-checked files under the
client data directory: `epoch.lock` and `epoch-<gid>.lock` (the **client-wide** floor, shared by every verifying
stream) and `epoch-w-<base64url(cursorKey)>-<gid>.lock` (one **persisted watch's** own floor). A file that is
**present but unreadable** (wrong size, CRC mismatch, or a negative value) throws `IllegalStateException` naming
the file, and the client **refuses to start that watch and the subscribe plane** rather than read a lost floor as
`0` - which would silently reopen the replay window a keyless relay exploits. The writes are crash-atomic
(fsynced temp + `ATOMIC_MOVE` + directory fsync, `DurableFiles`), so a process or host crash never produces a
damaged file; damage means **out-of-band tampering, media/bit-rot, or a tool that rewrote or truncated the file
non-atomically** (an un-careful backup/restore, `rsync --inplace`, a disk-full partial write by another process).

**This is a deliberate fail-closed, not a bug** - but there is no automatic recovery, so a damaged file is a hard
outage for the affected stream until an operator acts. Recovery, cheapest-and-safest first:

- **A persisted-watch file** (`epoch-w-...-<gid>.lock`): delete it. The watch re-bootstraps from a signed base and
  rebuilds its own floor from the client-wide floor; nothing else is weakened. Safe.
- **A client-wide file** (`epoch.lock` / `epoch-<gid>.lock`): **do not simply delete it.** Deleting resets that
  shard's floor to `0` and reopens the replay window for *every* verifying stream, so a relay that captured an
  older genuine base/delta could roll a fresh watch back onto it until live traffic lifts the floor again. Prefer,
  in order: (1) restore the file from a known-good backup; (2) if the true high-water is known (e.g. from another
  healthy client on the same shard, or the shard's current signing epoch), write a fresh valid file carrying **at
  least** that value; (3) only if neither is possible, and only after confirming no stale signed base/delta for the
  shard can still be presented (rotate the shard's signing epoch, or re-hydrate from a trusted node first), delete
  the file to re-anchor trust and accept the transient replay exposure.

Do **not** run a client data directory that is shared with an edge cache's `DeltaApplier`: the client claims
`epoch.lock` with an owner tag and fails loudly (`configd-client` vs the edge owner) rather than letting the two
overwrite each other's floor.

## Sharding and leadership

The default is a single, region-local Raft group (N=1; ADR-0030, ADR-0023). The multi-Raft sharding
layer is built and server-wired on main (`StaticShardMap` and `shardFor` routing); at N=1 it is
byte-identical to a non-sharded build.

**Measured throughput.** The single-group write knee is about 800 writes/s (m6i.4xlarge; bound by
leadership churn, not CPU or disk). Aggregate throughput across shards scales near-linearly: about
2.45x on 3 machines (656 -> 1075 -> 1607 committed w/s; git history:
`docs/archive/measurement/ec2-horizontal-2026-07-01/02-scaling-curve.md`). No literal sustained 10,000
writes/s has been run - the single-cluster max measured is 1607 w/s, and 10k/s remains a
sharded-aggregate target (about 535 w/s per leader-machine, cross-machine, implying roughly 17-19
machines) rather than a number that has been captured directly.

**Leadership auto-balance ships, on by default at N>1.** After a failover, leadership can drift -
multiple groups' leaders piling onto one box collapses aggregate throughput toward the single-group
plateau. A decentralized auto-balance loop (`LeaderBalanceLoop`, one per node,
`configd.raft.autobalance.*`) runs by default at N>1: base cadence 30 s with about 25% jitter, a 60 s
cooldown between actions, and an imbalance threshold of 2; each cycle it sheds at most one over-owned
leader - it never pulls - converging toward one leader per box without operator action. Turn it off with
`-Dconfigd.raft.autobalance.enabled=false`, or watch without acting via
`-Dconfigd.raft.autobalance.dryRun=true`. The 2.45x scaling number above was captured under manual
one-leader-per-box placement, before the balancer landed - the balancer is built and end-to-end tested
but not yet load-measured at scale, so treat it as the mechanism that maintains the placement the 2.45x
needs, not as itself proven at that throughput.

An operator can also redistribute leadership by hand:
`POST /v1/admin/groups/{groupId}/transfer-leadership?target=<nodeId>` (ADMIN-gated; refused when auth is
off or ADMIN cannot be evaluated). The response is `200` as soon as the transfer is accepted, not once
it completes - the actual move is asynchronous, so a transfer to a far-lagging target can return `200`
without ever taking effect. If the target cannot catch up within about one election timeout, the
transfer auto-aborts and the current leader resumes (Raft dissertation section 3.10); writes are never
blocked while a transfer is pending. There is no dedicated status endpoint - confirm a transfer took
effect by re-reading the leader (`raft_node_leader_count`, `raft_shard_leader_<gid>`, or
`RaftNode.leaderId()`). A request against a node that is not the group's leader returns `503` with an
`X-Leader-Hint` header pointing at the current leader; clients follow that hint to retry against the
right node. The Raft-dissertation transfer-abort event itself only logs to stderr today - there is no
counter yet.

**A slow leader keeps its leadership.** CheckQuorum steps a leader down only when it stops hearing from
a quorum, so a leader that is degraded but still answering heartbeats raises write latency without
triggering an election. Move leadership off it with `transfer-leadership` above.

**Dead-peer detection depends on the transport tier.** On the epoll and io_uring tiers a Raft outbound
connection sets `TCP_USER_TIMEOUT` (10 s), so a peer that stops acknowledging is detected and re-dialled
quickly. The NIO fallback tier cannot set it; there, an unacknowledged connection is only failed by the
kernel's retransmission limit (`net.ipv4.tcp_retries2`, about 15 minutes by default). Run on a native
tier in production.

**What's not built.** Leadership does not transfer proactively on graceful shutdown: `SIGTERM` flips
readiness to draining, so the orchestrator stops routing to the node, but the node does not hand off a
group's leadership first - recovery relies on the normal election after the node leaves. When
multi-shard is enabled, the Raft owner pool needs at least as many threads as shards, or all shards
serialize on one owner thread for no gain; the shard count is capped at 16, and in practice roughly ten
or eleven busy leaders saturate a 16-vCPU box. Chunked snapshot transfer lifts the old total-state
ceiling by streaming a large snapshot as ordered chunks (each at most 4 MiB, default chunk 1 MiB), but
the follower still reassembles the whole snapshot in heap under a fail-closed cap
(`configd.raft.maxReassembledSnapshotBytes`, default 512 MiB); spilling incoming chunks to disk instead
of buffering the whole snapshot in heap is not built. See
[`deployer-must-know.md` section 4](deployer-must-know.md) for the upgrade-ordering requirement this
implies.

## The edge node across a topology epoch change

The edge node (`configd-edge-node`) follows the serving node's topology epoch on the subscribe plane (RFC 06
F5-3). It names its epoch in every `SUBSCRIBE`, starting from 1, and adopts the epoch a snapshot names, so a fresh
edge hydrates from a node at any epoch and then resumes from its cursor across reconnects. When a node refuses a
positioned `SUBSCRIBE` with `STALE_TOPOLOGY`, the edge re-subscribes from cursor 0, and the node's snapshot, which
names its epoch, replaces the edge's view whole. The epoch lives in memory next to the cursor; the edge persists
neither, so a restarted edge always hydrates from cursor 0.

While it re-hydrates, the edge serves the last complete view of the old epoch, read-only, until the new epoch's
snapshot replaces it in one step. It never applies a delta of one epoch to the other's state and never empties
the view first. That view ages like that of any edge cut off from its server: reads carry `X-Configd-Stale` once it
is more than 500 ms behind, and `/health/ready` reports not ready past 5 s.

- **A reader's version cursor carries no epoch.** The new epoch's versions are compared with an
  `X-Configd-Cursor` by number. A reader whose cursor is above the new epoch's version is refused `cursor-behind`
  until the edge passes it, and each such refusal counts a monotonic-read invariant violation; a reader whose
  cursor is below it is served the new epoch's state.
- **The signing-epoch replay floor is not reset.** The edge's `epoch.lock` floor applies across topology epochs. If
  the node serving the new topology signs below the highest signing epoch the edge has seen, its deltas are
  rejected as replays (`edge_verify_rejections_total`) and the edge advances only by the snapshots its ack-lag
  demotions bring.
- **Endpoints at different epochs.** An edge configured with endpoints that serve different epochs, as during a
  rolling topology change, re-hydrates each time it fails over from one epoch to the other.

## Per-key versions after a snapshot restore

A snapshot carries each key's value but not the sequence of the write that set it. A node that restores a snapshot,
by InstallSnapshot or by restarting from its on-disk snapshot, gives every key it restored the snapshot's sequence
as its version. An edge that hydrates from a snapshot, as every fresh or restarted edge does, does the same. So the
version a read returns (`X-Config-Version` from a server, `X-Configd-Version` from an edge) is at least the sequence
of the key's last write, and can be higher (RFC 04 D6-2a).

- **Replicas can disagree on a key's version.** Two nodes holding the same value for a key can report different
  versions for it, and a key's version can rise with no write when a restored node starts serving reads or becomes
  leader. Compare values, not versions, to detect that a key changed.
- **Read-your-writes still works.** A read whose version is at least a write's `seq` reflects that write, because the
  restored state includes every write up to the snapshot's sequence.
- **No conditional writes until this is fixed.** Version 1 has no CAS or `If-Match` write (RFC 04 D11-4). One must not
  ship until snapshots carry per-key versions under a new, gated snapshot format version: the frozen v1 snapshot
  trailer is capped at 64 KiB, which cannot hold a version per key for a large store, and a larger trailer would be
  refused by every node that predates it (`upgrade-capability.md` C6 and C7, OQ-1).

The state hash (`configd_state_machine_hash`) does not cover per-key versions, so it agrees across replicas whose
values agree.

## Authorization: LIST is a reserved capability

The authorization model keeps a `LIST` value in `AclService.Permission` alongside `READ`, `WRITE`,
`WATCH`, and `ADMIN`, but `LIST` is formally reserved and not grantable. The policy parser rejects any
`_acl/` policy that tries to grant or deny `LIST`, so an operator cannot write it into a role. There is
deliberately no list or enumerate operation on the API for it to gate, and nothing in the request path
enforces `LIST`. The enum value is retained only to keep the frozen wire ordinal stable; it is not an
inert-but-grantable footgun.

## What's measured, and what isn't

**Soak.** A full **72-hour fault-injected soak completed clean** (commit `a93eae8`, 2026-07-23,
m6id.xlarge single-box three-node, 100/s, 8258 post-warmup samples over 72h; results
`docs/measurement/2026-07-23/soak/`). No resource leak on any definitive signal: jstat heap-used
second-half-median vs first-half-median +0.6% (flat), file descriptors 144->143, threads 116->111,
commit p99 median 4.5 ms / worst-window 10.8 ms. RSS rose from 1.47 GB to 2.80 GB but heap-used stayed
flat — that is ZGC making the committed `-Xms1g` heap resident as GC touches pages (confirmed by NMT:
native categories flat, Java-heap committed = exactly 1 GB), bounded at ~1.2 GB/node (~3.6 GB for three
nodes vs 16 GB box), not a leak. **11 fault events were injected during the run** (4 leader-kills, 4
follower-restarts, 3 clock-skews, one every ~6h) and **every one recovered to 3/3 healthy in under 60
seconds** with writes never dropping below the target rate. This supersedes the earlier 6-hour clean run
and the 24-hour attempt that ran out of box capacity at 3.45 hours (an undersized box, not a leak). The
soak ran plaintext-loopback at a single-box-sustainable rate; endurance beyond 72h and cross-region
behaviour remain the [burn-in contract](burn-in-contract.md).

**Disaster recovery.** Four fault modes were run on real hardware (single-box, three-co-located-node,
commit `a93eae8`, 2026-07-23): leader-loss under load, WAL-replay restart, InstallSnapshot catch-up of
a follower that fell behind a leader compaction, and a same-id wipe-rejoin. Failover was 371 ms (one
bounded election, no storm) with zero committed-write loss out of 1000 seeded writes; WAL-replay
recovery RTO was 3.8 s and InstallSnapshot catch-up RTO 7.0 s, both with zero loss and zero
snapshot-install failures. A follower whose disk is wiped and restarted under the **same node-id** is
deliberately **refused** at boot by the peer-quorum anchor witness (Gate 3c R-a', `halt(71)`):
surviving peers still witness its prior `anchorSeq`, so a within-term re-vote could double-vote and
split-brain. The supported recovery for a lost-disk node is therefore whole-cluster snapshot restore
([`restore-from-snapshot`](../../ops/runbooks/restore-from-snapshot.md)) or membership add-server under
a new node-id — not same-id wipe-rejoin. This ran on a single-box topology; cross-machine failover adds
network RTT, but the correctness (no loss, bounded election, anchor-rollback refusal) is
topology-independent. (These supersede the earlier 372 ms / 4.2 s / 5.9 s June-30 figures, which were
measured before ~30k lines of consensus/storage/auth change and before the R-a' witness existed.)

**Snapshot restore.** A restore was run end-to-end (commit `a93eae8`, 2026-07-23): a node was genuinely
restored from a snapshot and `ops/scripts/restore-conformance-check.sh` returned PASS on all four checks,
including the two metrics added for this — the restored node's `configd_raft_last_applied_index` reached
the snapshot's index and its `configd_state_machine_hash` matched the snapshot payload hash byte-for-byte
(evidence `docs/measurement/2026-07-23/restore/`). One tooling gap remains: there is **no first-class
command to export a raw snapshot file** in the `ConfigStateMachine#snapshot()` format the conformance
check consumes — the durable on-disk `raft-log.snapshot.dat` is integrity-envelope-wrapped/keyed and
cannot be fed to the check directly, so the reference `.snap` must come from out-of-band backup tooling
(the K8s runbook flow) or be reproduced in-process. `restore-snapshot.sh` itself was corrected in this
pass (it no longer requires `kubectl` for a dry-run, and it now runs the conformance check against the
scaled-back-up cluster rather than while it is scaled to zero).

**Faulted linearizability.** An adversarial matrix drives a real cluster under process kills and
restarts, network partitions (including multi-node quorum-breaking partitions), process pauses, packet
loss, clock skew, and overlapping combinations of these, across N=3 and N=5, and across
encryption/auth/clock-skew/multi-shard postures, checked by the trusted Porcupine linearizability
checker. This matrix found a real bug on pre-fix code: a phantom-absent linearizable read (a 404 for a
committed-and-acknowledged key) served by a fresh leader whose ReadIndex omitted the current-term no-op
gate required by Raft section 6.4. It's fixed (`RaftNode.readIndex()` now gates on
`noopCommittedInCurrentTerm`; regression test `ReadIndexNoOpBeforeServeTest`), and the full matrix
re-ran with every history linearizable on the fixed code. Results are pinned in git
history under `docs/measurement/e1-faulted-linz-2026-07-10/`. Asymmetric (one-way) and partial
(non-transitive) partitions are checked for safety and progress in the deterministic simulation
(`PartitionMatrixTest`), but not in this live matrix: per-pair, source-addressed cuts need more than the
single-host loopback substrate it runs on. Endurance beyond 72 hours has not been measured.

**Edge staleness.** The staleness mechanism (the edge's `StalenessTracker`, measuring against the
covered frontier of commit timestamp and cursor-matched heartbeat) is implemented and load-bearing. A
release-SHA re-run met the contract bound with large margin: at 4 edges / 500 w/s / 180 s, p99 was 24 ms
and p9999 117 ms; at 1 edge / 100 w/s / 30 min, p99 was 13 ms, p9999 212 ms, max 232 ms (the bound is
p99 < 500 ms, p9999 < 2 s - met with 10-38x margin). A deeper-tail measurement at high multi-edge density
wants dedicated edge hardware, since single-box co-location occasionally starves an edge JVM; the
clean per-edge steady-state distribution above is representative and the bound is met. See git
history: `docs/measurement/ec2-drive-to-green-2026-07-02/gate7-final/`.

**Residuals.** No literal sustained 10,000 writes/s or 100,000-write burst has ever run (single-cluster
max measured is 1607 w/s). No cross-region or WAN measurement exists - Configd is single-region by
design, and both measurement runs were same-AZ. Separately,
a measured server-sink allocation reduction of about 176 bytes per operation is understood but not yet
folded into the code.
