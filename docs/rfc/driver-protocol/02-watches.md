# Configd Driver Protocol RFC — §02: The Watch Protocol

**Status: DRAFT (2026-06-29). Docs-only; normative.** Second section of the Configd driver-protocol RFC.
This section specifies the **watch** surface: the change-subscription model (targets, persistence,
streaming, multiplexing), the **per-shard cursor vector** that makes resumption correct under sharding,
the **wire frames**, the **delivery and ordering guarantees** (stated honestly — what holds and what does
**not**), the **watch-authorization contract** (a streaming read, restating §1 §6), the **served-from**
model, and the **transport**. It is written so a driver in **any** language (Rust / Go / Python / Java)
implements watches **identically** — most critically, **vector-native and per-key-ordered from the first
draft**.

This section **formalizes** the watch research recorded in git history under
`docs/archive/research/watches/` (`recommendation.md`, `configd-analysis.md`; removed from
the tree). Where this RFC says MUST/SHOULD/MAY, the research explains *why*. This
section is **normative**; the research is explanatory.

It **composes with**:

- [`01-paths-and-access.md`](01-paths-and-access.md) (§1) — the **address model** (`(scope, path)`,
  subtree scatter), the **capability model** `{READ, LIST, WRITE, WATCH, ADMIN}`, the **shared cursor
  vector** ([A9-1](01-paths-and-access.md#9-forward-compatibility-and-composition-with-the-watch-section),
  [A4-4](01-paths-and-access.md#42-the-list-operation)), the **shared ordering contract**
  ([A4-2](01-paths-and-access.md#41-a-subtree-scatters-subtree-ops-are-scatter-gather),
  [A9-2](01-paths-and-access.md#9-forward-compatibility-and-composition-with-the-watch-section)), and the
  **watch-authorization contract** ([§6](01-paths-and-access.md#6-the-watch-authorization-contract-normative),
  clauses A6-1..A6-5). §1 already names this file and cross-references it. §2 **restates §1 §6 normatively
  and MUST NOT weaken it.**
- [`03-authentication.md`](03-authentication.md) (§3) — the **mTLS handshake** on the binary edge, the
  **authenticate-before-data** order ([AU4-1](03-authentication.md#4-the-connection-lifecycle--authenticate-before-any-data)),
  and the **authn → authz → stream** sequence on the watch path
  ([AU8-2](03-authentication.md#8-composition-with-1-and-2)). §3 owns the **401** (authentication) side;
  §2 owns neither the 401 nor the 403 *definitions* (those are §3 and §1 respectively) — it specifies how
  they surface **as terminal stream frames**.

Clauses in this section are referenced as **`W<n>-<m>`** (the watch-section clause prefix, parallel to §1's
`A<n>-<m>` and §3's `AU<n>-<m>`), so the composed RFC has **no clashing identifiers**.

---

## 1. Conventions, scope, versioning

### 1.1 Requirement keywords

The keywords **MUST**, **MUST NOT**, **REQUIRED**, **SHALL**, **SHALL NOT**, **SHOULD**, **SHOULD NOT**,
**MAY**, and **OPTIONAL** are to be interpreted as in RFC 2119 / RFC 8174.

### 1.2 Scope of this section

This section specifies the **client-facing watch protocol**: how a driver creates, resumes, and cancels a
watch; how change events, bookmarks, catch-up snapshots, and terminal closes arrive on the wire; the
**guarantees** a driver may and may not rely on; and the **authorization** gate at subscription. It does
**not** redefine the address model or capability evaluation (§1), nor authentication (§3); it **composes
with** both.

**W1-1 (the load-bearing property of this section).** The watch **resume token is a per-shard cursor
vector**, and the **only** ordering guarantees are **per-key** and **per-shard** — **never** cross-shard /
global. A driver **MUST** be **vector-native and per-key-ordered from the first implementation, even at
N = 1** (a one-element vector). A scalar-cursor or global-order assumption is **FORBIDDEN** even at N = 1.
*(Rationale: a single shard happens to have a total order, so a driver written against N = 1 that assumes a
scalar cursor and global order will compile, pass its tests, and then **silently corrupt its view the
moment the cluster shards.** This is the single most important rule in this section;
`docs/archive/research/watches/recommendation.md` §12.)*

### 1.3 Versioning and the wire-version bump

**W1-2 (the watch frames extend the edge wire; they require a version bump).** The watch frames in §5 are
**new frame types and one new error code** on the **existing** edge wire format (the `EdgeFrameCodec`
length-prefixed, CRC32C-checked, version-byte framing — the wire-format-v1 discipline of
[`adr-0029-wire-format-v1.md`](../../adr/adr-0029-wire-format-v1.md); the concrete edge byte layout is
[`06-wire-framing.md`](06-wire-framing.md) §F2, the `EdgeFrameCodec` edge transport). Adding them
is a wire-format change and **MUST** bump the edge wire version from `0x01` to **`0x02`** (§5.9). The version
is **pinned by the first frame** of the connection — there is **no** negotiation handshake
([`00-overview.md`](00-overview.md) §4, [`06-wire-framing.md`](06-wire-framing.md) §F4; §1
[§1.3](01-paths-and-access.md#13-versioning), §3 [§1.3](03-authentication.md#13-versioning)); a wire-version
bump is **operator-gated**, exactly as every prior Configd wire bump (the operator-gated wire-bump rule).

**W1-3 (per-connection version; existing frame payloads unchanged — design-A; fail-closed on unknown).** The
edge wire version is **pinned per connection by the first frame** (*"negotiated"* here = first-frame-pinned,
**not** a handshake; [`06-wire-framing.md`](06-wire-framing.md) §F4) and stamped on **every** frame of that
connection (the `EdgeFrameCodec` version byte). A `0x02` connection stamps `0x02` on **every** frame it carries, **including**
a reused `NOTIFY` (W5-2); a `0x01` connection stays entirely `0x01`. §2 **MUST NOT** change the **payload
byte layout** of any existing frame type (`SUBSCRIBE`, `SUBSCRIBE_OK`, `NOTIFY`, `SNAPSHOT_{BEGIN,CHUNK,END}`,
`CURSOR_ACK`, `HEARTBEAT`, `ERROR_CLOSE`) — only the version byte differs between a `0x01` and a `0x02`
connection. Consequently **"byte-identical to the built plane" is scoped to `0x01` connections**: the
existing `0x01` golden fixtures stay valid **unchanged**, and §2 **adds new `0x02` golden fixtures** rather
than rebaselining the `0x01` ones. The codec's current accept-only-`EDGE_WIRE_VERSION` decode check becomes a
**negotiated-version** check that accepts the connection's agreed version. A peer that negotiated only `0x01`
**MUST** fail closed on any `0x02` frame (an unknown version surfaces as `BAD_WIRE_VERSION`, an unknown type
as `FRAME_CORRUPT`; §1
[A9-4](01-paths-and-access.md#9-forward-compatibility-and-composition-with-the-watch-section), §3
[AU7-1](03-authentication.md#7-forward-compatibility)). A driver **MUST NOT** assume a watch capability it
has not negotiated. *(This is the per-connection "design-A" wire-version model; W5-11 restates it for the
frame layer, W9 reflects it in the EXISTS/ADDS split.)*

---

## 2. The watch model

**W2-1 (definition).** A **watch** is a long-lived, client-initiated subscription to the stream of changes
of a **target** within one `ConfigScope`, delivered as an ordered stream of change events, **resumable**
from a client-held **cursor vector** (§3), and **multiplexed** with other watches over one connection by a
client-assigned **`watch_id`** (§5).

### 2.1 Watch targets

**W2-2 (the three target forms — consistent with §1's path model).** A watch target is exactly one of:

| Target | Form (§1 [§3.4](01-paths-and-access.md#34-patterns-for-acl-rules-list-and-watch-targets--never-for-stored-paths)) | Shard reach | Authorized over |
|---|---|---|---|
| **KEY** | a concrete path `/a/b` | **exactly one** shard `shardFor(scope, /a/b)` | the exact path |
| **PREFIX** (subtree) | `/a/` ≡ `/a/**` | **scatter-gather across all N shards** (§4) | the whole subtree |
| **FULL** | the root `/**` (whole store within `scope`) | **all N shards** | the whole scope (root) |

**W2-3.** A KEY watch addresses **one** shard and therefore has a **single** cursor component; a PREFIX or
FULL watch **scatters across all shards** (§1
[A2-4 / INV-PATH](01-paths-and-access.md#22-no-path-segment-is-a-routing-input-the-invariant-drivers-must-respect),
[A4-1](01-paths-and-access.md#41-a-subtree-scatters-subtree-ops-are-scatter-gather)) because `shardFor`
hashes the **entire** `(scope, path)` — keys sharing a prefix are **not** co-located. A driver **MUST NOT**
assume a PREFIX watch is served by a single shard, and **MUST NOT** route, shard, or order by path prefix.

**W2-4 (target syntax).** A KEY or PREFIX target path **MUST** satisfy the §1 path grammar and
normalization (§1 [§3](01-paths-and-access.md#3-path-syntax): absolute, `seg-char`-only, UTF-8, canonical,
≤ 1024 B). A driver **MUST** reject a non-conforming target **client-side** (§1
[A3-4](01-paths-and-access.md#32-normalization-required--paths-have-one-canonical-form)); a server **MUST**
reject one with a `400`-class terminal close (W7-5a). `scope` is a typed field, **never** a path segment
(§1 [A2-1](01-paths-and-access.md#21-an-address-is-scope-path)); an out-of-range `scope` or `target_kind`
byte (§5.2) **MUST** likewise be rejected with a `400`-class (`BAD_SUBSCRIBE`) terminal close (W7-5a).

### 2.2 Persistent, resumable, streaming, multiplexed

**W2-5 (persistent, not one-shot).** A watch **MUST** be **persistent** — it fires repeatedly for every
matching change until canceled (§5, `WATCH_CANCEL`) or terminally closed (W6-4). A driver **MUST NOT**
assume one-shot semantics. *(Rationale: ZooKeeper's one-shot watch "cannot reliably see every change"
because of the re-registration gap. ZooKeeper 3.6+ added PERSISTENT / PERSISTENT_RECURSIVE watches that
remove the re-registration burden but still deliver a **signal-then-reread**, not a resumable event log
(`prior-art.md` §3). Configd's differentiator is therefore **resumability** — a replayable, cursor-keyed
history (W2-6) — not merely persistence; `docs/archive/research/watches/recommendation.md` §1.)*

**W2-6 (resumable with no-miss-in-window).** A watch **MUST** be **resumable** from its cursor vector
(§3) with a **no-missed-events** guarantee while each component stays within that shard's retained history
window (W6-3 governs the fallen-behind case). Resumption is by **re-sending the cursor vector** on a fresh
`WATCH_CREATE` (§5.2, W6-3).

**W2-7 (streaming, not long-poll).** A watch **MUST** be delivered over the **streaming** mTLS edge session
(§8), server-pushed. A driver **MUST NOT** implement a watch as a polling re-read. *(Rationale: the edge
plane is already a streaming session; long-poll is a redundant transport that cannot express snapshot
catch-up and whose index can reset; `docs/archive/research/watches/configd-analysis.md` §9,
`prior-art.md` §2. A long-poll/HTTP compatibility gateway is a named v2 extension, W10-7, not the canonical
watch.)*

**W2-8 (multiplexed by `watch_id`).** Many watches **MUST** be multiplexable over **one** connection,
demultiplexed by a **client-assigned `watch_id`** (a `uint64`). The server **MUST** tag **every**
server→client watch frame with the `watch_id` it belongs to. A `watch_id` **MUST** be **unique per
connection for the connection's lifetime** — a driver **MUST NOT** reuse a `watch_id` on the same
connection even after the prior watch is canceled or closed (so a late frame from a canceled watch can
never be mis-attributed to a new one). *(The `watch_id` multiplex is etcd's mechanism; `prior-art.md` §1.2
— a 500-watch process opens **one** connection, not 500. The **no-reuse** rule is Configd's own hardening,
**not** an etcd guarantee: it removes the late-frame-misattribution hazard the multiplex would otherwise
admit.)*

**W2-9 (rejected models — normative summary).** A driver **MUST NOT** model a Configd watch as any of:

| Rejected model | Why (RFC-normative) |
|---|---|
| **One-shot** (ZK) | misses intermediate changes (W2-5) |
| **Level-triggered re-read / long-poll** (Consul) | not an event log; resume index can move backwards / reset; redundant transport (W2-7) |
| **Scalar global cursor** (etcd revision) | no global revision exists under sharding and one **MUST NOT** be synthesized (§3; `configd-analysis.md` §1.2) |
| **Globally-ordered event stream** | cross-shard order does **not** hold (§6, W6-2) |

---

## 3. The resume cursor — the per-shard vector

This is the heart of §2. **Read W1-1 first.**

**W3-1 (the cursor is a per-shard vector).** A watch's resume position is a **cursor vector**:

```
WatchCursor := { gid_0 : S_0, gid_1 : S_1, …, gid_{N-1} : S_{N-1} }
```

where `S_i` is the **applied-mutation sequence `S`** (ADR-0033) of shard `gid_i` that the client has
**already processed**. A driver **MUST** represent the cursor as a vector keyed by shard id, **MUST NOT**
collapse it to a scalar, and **MUST NOT** assume N is 1 (W1-1).

**W3-2 (`S` is deterministic and leader-independent — why resume is safe).** `S` increments **only on
mutating applies** (PUT/DELETE/BATCH), not on Raft no-ops or reconfigurations, and **every replica of a
shard assigns the same `S` to the same committed mutation** (it applies the identical committed log in the
identical order). Therefore a cursor component **names the same point in that shard's history on every
replica and every leader** — which is exactly what makes resume **safe across a shard leader change**
(W6-5). `S` is the **per-shard analogue of etcd's global revision** (`configd-analysis.md` §1.1).

**W3-3 (do not confuse `S` with the freshness clock).** Resume/identity rides on **`S`** (deterministic).
**Freshness** rides on the **commit timestamp** (`commitTimestampMillis`, leader wall-clock; ADR-0035), is
**not** deterministic across leaders, and is used **only** for the staleness frontier (§8, W8-3) — **never**
as a cursor. A driver **MUST NOT** use a timestamp as a resume cursor.

**W3-4 (the "from-now per shard" rule — the etcd footgun, closed).** A fresh watch starts with all
components at **`0`** (equivalently, the component is **omitted** from the vector). A cursor component of
`0` on the wire means **"start at this shard's current `S`, and deliver only mutations after it"** — it does **NOT**
mean "replay all history." A driver that wants the **existing** state **MUST** request a snapshot
explicitly (it sets `with_initial_snapshot` and receives `SNAPSHOT_FIRST` for that shard, §5.2 / §5.8).

**W3-4a (position `0` is not from-now).** A shard can also be **at** `0`: it has never been written, the watch was
created there, or a signed statement put it there. That position and from-now share the wire value `0`, and the
server reads a `0` as from-now, so resuming a shard held at `0` with a `0` component skips every commit that landed
while the driver was away. A driver therefore keeps the two apart itself:

- **from-now** is the **absence** of a position: the empty vector of a fresh watch that has not been created yet,
  or of an application's explicit from-now request. It is never written to a durable cursor or reported as the
  watch's cursor once the watch has been created;
- once a watch has been created, every covered shard has a position, `0` included, and that is what the driver
  persists and reports;
- a `WATCH_CREATE` that would resume any shard held at `0` (on a reconnect, a restart from a persisted cursor, or an
  explicit resume) **MUST** instead set `with_initial_snapshot` and send the from-now vector, so the shard's base
  states its true position. `with_initial_snapshot` applies to every covered shard (W5-4b), so such a reconnect
  re-fetches every shard's base; the cost ends with the shard's first observed commit;
- a watch that shares its connection cannot resume any position, since the drain's first watch positions it
  (W8-6a), so every re-create of such a watch once it has been created **MUST** likewise set
  `with_initial_snapshot` and send the from-now vector, whatever its positions; it is never re-sent as a plain
  from-now watch, which would skip every commit made while its connection was down;
- a re-fetched base can come from a serving node that lags behind the position the driver already held (replication
  lag). So in both modes, before it drops its cursor to ask for the bases, the driver keeps every shard's position
  as that shard's floor, and it never applies a base below the floor, nor treats a shard served `TAIL` at `0` as empty
  when its floor is above `0`. It reconnects instead, keeping the floors, so neither the application's state nor the
  reported cursor ever moves back (W3-6, W6-5). The serving node is honest and catching up, so the driver keeps
  reconnecting until one has caught up: it **MUST** back off between these attempts and **MUST NOT** count these
  refusals toward giving up. A refused connection lives only milliseconds, so a bound on connections lost before
  they are stable would end the watch after seconds of lag. Each attempt costs the lagging node a snapshot
  transfer, so the driver backs off up to its regular maximum delay, with jitter: the reference driver doubles the
  delay per consecutive refusal up to its retry policy's maximum (30 s by default), applies full jitter, and moves
  to the next endpoint each time. Refusals stay consecutive however long each refused connection lived (a large base
  takes seconds to arrive); only a connection that stayed up and was not refused starts the count again. A refusal
  also shows the endpoint set alive, so it clears the driver's count of connections lost before they were stable: a
  down endpoint beside a lagging one does not end the watch, while endpoints that never answer still do. A
  `full_chain_verify` driver does this under W8-4a rule 10 and W8-4b.
  A trusted-edge driver that resumes a position with `with_initial_snapshot` (an explicit resume, or a restart from a
  persisted cursor) owes each `SNAPSHOT_FIRST` shard its base and holds the shard's events until it lands, so it
  refuses a base below the resumed position the same way, rather than ignore it and leave the shard waiting for a
  base that never lands.

This needs no wire change: the server's reading of `0` is unchanged, and only the driver decides when to send it.
*(This is etcd's `start_revision = 0` ⇒ "now" rule; `prior-art.md` §1.3. A driver that assumes `0` means
"replay all history" silently gets "watch from now" instead and **misses the existing state** — which is
exactly why existing state **MUST** be requested as an explicit snapshot.)* The re-fetch itself cannot be narrowed to
the shards at `0` without a wire change: `with_initial_snapshot` belongs to the whole `WATCH_CREATE`, and a server
answers it for every covered shard whatever the cursor says, so the only way to ask one shard for its base is to ask
all of them. A per-shard request would need a new flag bit under the upgrade contract.

### 3.1 Wire encoding (shared with §1's list cursor)

**W3-5 (encoding — identical to §1 A9-1 / A4-4).** The cursor vector **MUST** be encoded on the wire as a
`topologyEpoch:u64` prefix followed by a **length-prefixed list of `(uint32 gid, uint64 S)` pairs, ordered by
`gid` in UNSIGNED ascending order** (`gid` is a `uint32`; a driver **MUST** sort and compare it as unsigned,
not signed):

```
cursor_vector := [ topologyEpoch:u64 ] [ count:u32 ] ( gid:u32  S:u64 )*count   # pairs ordered by gid UNSIGNED ascending
                  count == 0  ⇒  "from now per shard"  (W3-4)
```

**The leading `topologyEpoch:u64` is REQUIRED and binds the whole resume token to the
topology generation that minted it** (the server's `ShardMap.epoch()`; §06 F5-3 / F8). The wire floor is
therefore **12 bytes** (`topologyEpoch:u64 + count:u32`), even for the `count == 0` from-now cursor. A driver
**MUST**:

- emit the server-supplied epoch verbatim; a driver with no epoch yet (a fresh watch) uses **`1`**
  (`INITIAL_TOPOLOGY_EPOCH`) and learns the server's from a `STALE_TOPOLOGY` refusal, which names it (W5-9);
- treat epoch **`0`** as **reserved-illegal** — encoding `0` produces a frame the server rejects as
  `FRAME_CORRUPT` (3), and a decoded `0` is `FRAME_CORRUPT`;
- carry the epoch as part of the durable cursor and re-send it on resume — if the server's epoch differs, it
  responds with **`STALE_TOPOLOGY`** (12, §07 E3-1): drop the whole cursor and re-hydrate (do **not** merely
  resume from an earlier `S`) at the epoch the refusal names, with `with_initial_snapshot`. No position of one epoch
  is ever sent at, or applied to the shards of, another: a reshard can renumber shards. A named epoch lower than
  the one the driver already holds is a node behind the topology; the driver does not follow it.

This is the **same type** as the `list` continuation cursor (§1
[A4-4](01-paths-and-access.md#42-the-list-operation)) and is declared shared in §1
[A9-1](01-paths-and-access.md#9-forward-compatibility-and-composition-with-the-watch-section). A driver
**MUST** implement **one** cursor-vector type and reuse it for both `list` and `watch`. **At N = 1 the
vector has exactly one element** (`gid = 0`); a driver **MUST** still treat it as a vector (W1-1).

**W3-6 (the three driver operations on a cursor — REQUIRED).** A driver **MUST** be able to:

1. **update one component** — on a delivered event for shard `gid`, set `cursor[gid] = S` (W6-1 dedup);
2. **component-wise max-merge** two vectors — `merge[g] = max(a[g], b[g])` for every `g` (resume / failover,
   W6-5); a driver **MUST NOT** regress any component;
3. **serialize / deserialize** the vector (W3-5) for durable resume across process restarts.

**W3-7 (resume re-sends the full vector; shards resume independently).** To resume, a driver **MUST**
re-send the **full** cursor vector on a new `WATCH_CREATE` (§5.2). The server resumes **each** shard
substream from its component via the buffer's `readSince(S_i)` boundary **independently** — a `readSince`
returns either a contiguous run (`Ok`) or a `Gap` (W6-3). The **per-shard-independence** obligation — one
shard's gap or failover **MUST NOT** perturb another shard's substream or cursor component (W6-3, the vector
payoff) — is a **v1 server obligation, delivered by the server-side aggregating coordinator**: it is trivial at
N = 1 (one shard, one `readSince`, one substream — the built single-session `FanOutSessionCore`) and is
enforced at N > 1 by one `FanOutSessionCore` per shard + an independent `readSince` per shard (one shard's
gap or failover never perturbs another's substream or component; W9-3). The **driver** contract is
vector-native from v1 regardless (W1-1).

---

## 4. Multi-shard and prefix watches

**W4-1 (single-key ⇒ one shard; prefix/full ⇒ scatter-gather).** A KEY watch addresses exactly
`shardFor(scope, key)` and has **one** cursor component. A PREFIX or FULL watch spans **all N shards**
(W2-3); the server-side aggregator **MUST** scatter-gather across the shards it materializes and deliver
**one** multiplexed stream, **tagging every event with its `(gid, S)`** (§5.4).

**W4-2 (the driver merge algorithm — UNION, normative).** A driver handling a PREFIX/FULL watch **MUST**
implement the following merge:

```
on WATCH_CREATED(watch_id, [ (gid, latestSeq, mode) … ]):
    record the covered shard set; for each gid in SNAPSHOT_FIRST, expect a catch-up substream (§5.8)

on WATCH_EVENT(watch_id, gid, S, commit_ts, changes[]):
    if S <= cursor[gid]:  drop                      # at-least-once dedup by (gid, S)  (W6-1)
    else:                 cursor[gid] = S
                          for change in changes: deliver(change) to the application   # per-key order

on WATCH_PROGRESS(watch_id, [ (gid, S) … ], server_now):
    for (gid, S): cursor[gid] = max(cursor[gid], S) # advance idle cursors with no events  (W4-4)

merge across shards is a UNION, not a sorted merge  # there is no global key to sort on  (W6-2)
```

**W4-3 (present per-key order, never cross-shard order).** A driver **MUST** present **per-key order** to
the application and **MUST NOT** present or imply cross-shard / global order (W6-2). A driver **SHOULD**
expose the per-event `(gid, S)` stamp (or an opaque equivalent) so applications can dedup and reason about
per-shard progress.

**W4-4 (idle watchers MUST advance on bookmarks).** A cursor component advances over **all** of a shard's
commits, but a filtered watcher receives **only matching** events. A driver **MUST** advance the relevant
cursor component on a `WATCH_PROGRESS` bookmark (§5.5), **even with no delivered events** — except on a
`full_chain_verify` watch, whose cursor advances **only** by a verified delta's signed `toVersion` or an
attested base (W8-4a): the bookmark is unsigned, and every commit of a covered shard arrives as a signed
delta anyway, so nothing is lost by ignoring it. *(Rationale: an
idle prefix-watcher on a **busy** shard receives no matching events; if its component does not advance over
the non-matching commits, the shard compacts past it and forces an avoidable snapshot resync on reconnect.
This is etcd's `progress_notify`/"Bookmarkable" property — and it matters **more** under sharding because
each shard compacts independently; `configd-analysis.md` §8.1.)*

**W4-5 (topology).** Two server-side topologies satisfy W4-1:

- **Aggregating endpoint (v1; serves N ≥ 1 shards):** the driver sends **one** `WATCH_CREATE` to an
  endpoint that materializes **all** shards; that endpoint scatter-gathers internally and returns **one**
  `(gid, S)`-tagged stream. The driver does **no** cross-endpoint merge. **This is the v1 path** — the
  server-side aggregating coordinator materializes one `FanOutSessionCore` per covered shard over the node's N **local**
  buffers (every node hosts all N groups), so a single connection serves a full multi-shard watch.
- **Sharded endpoints (v2):** if edges each serve only a **subset** of shards, the driver opens enough
  substreams to cover all N shards and unions them client-side per W4-2. This is the v2 sharded-edge work
  (W9-3); the protocol is **identical** — only the number of transport connections differs.

---

## 5. The watch frames

The watch protocol is a **client-facing multiplex/filter veneer over the existing edge session**
(`EdgeFrame` family + `EdgeFrameCodec`; mTLS; cert-DN identity). §5 defines the **new** frames; they are
encoded by the **same** length-prefixed, CRC32C-checked codec and obey the **same** bounds discipline
(`peekLength` before allocation; CRC before type/version; explicit caps) as every existing frame.

### 5.1 Frame vocabulary and direction

**W5-1 (the §2 frame set).** §2 adds the following frame types. The next free `FrameType` code at the time
of writing is `0x0A`; §2 assigns `0x0A`..`0x12`.

| Frame | Code | Direction | Purpose |
|---|---|---|---|
| `WATCH_CREATE` | `0x0A` | client→server | create/resume a watch (target + cursor vector + flags) |
| `WATCH_CANCEL` | `0x0B` | client→server | cancel a watch by `watch_id` |
| `WATCH_CREATED` | `0x0C` | server→client | acknowledge a created watch; per-shard initial mode vector |
| `WATCH_EVENT` | `0x0D` | server→client | a per-shard change batch, tagged `(gid, S)` |
| `WATCH_PROGRESS` | `0x0E` | server→client | bookmark: advance idle cursor components, no events |
| `WATCH_CANCELED` | `0x0F` | server→client | terminal per-watch close (authz reject, gap-unrecoverable, …) |
| `WATCH_SNAPSHOT_BEGIN` | `0x10` | server→client | per-`(watch_id, gid)` catch-up snapshot header |
| `WATCH_SNAPSHOT_CHUNK` | `0x11` | server→client | per-`(watch_id, gid)` catch-up snapshot chunk |
| `WATCH_SNAPSHOT_END` | `0x12` | server→client | per-`(watch_id, gid)` catch-up snapshot trailer |

**W5-2 (reused existing frames).** §2 also **reuses** these existing frames unchanged: `ERROR_CLOSE`
(`0x09`) for **connection-level** (not per-watch) terminal close; and, **only in `full_chain_verify` mode**
(W8-4), `NOTIFY` (`0x03`) to deliver the signed chain (the client then verifies and filters locally). For a
`full_chain_verify` watch the server **MUST** deliver every commit of every covered shard as `NOTIFY` and
**MUST NOT** translate it into a `WATCH_EVENT` (an unsigned, edge-filtered frame the driver cannot verify;
W8-4a rejects it). Each delta is first checked by the serving node (the leader signature verifies, `epoch > 0`)
and then re-signed over its `gid` (`shard_bound`, W5-4a bit4 / W8-4a) — the `NOTIFY` byte layout (F6-3) is
unchanged. The server additionally carries two signed statements in `WATCH_SNAPSHOT_CHUNK` frames at reserved
indices, on bit5 connections only (upgrade contract C3a): the coverage statement (W8-4d, index `0x7FFFFFFE`, once per
connection, right after `WATCH_CREATED`) and the signed progress statements (`signed_progress`, W8-4c, index
`0x7FFFFFFF`). All other existing frames remain the
connection-level fan-out vocabulary and are not part of the client-facing watch surface.

**W5-3 (why §2 adds watch-scoped snapshot frames rather than reusing `SNAPSHOT_*`).** The existing
`SNAPSHOT_{BEGIN,CHUNK,END}` (`0x04`..`0x06`) are **connection-level** and carry **no** `watch_id`/`gid`.
A multiplexed connection may interleave catch-up substreams for **different** `(watch_id, gid)` pairs
concurrently, so the catch-up frames **MUST** carry the multiplex tag to be disambiguated. Because the
existing `SNAPSHOT_*` frames are golden-fixture-pinned and **MUST NOT** be mutated (W1-3), §2 adds
`WATCH_SNAPSHOT_*` (`0x10`..`0x12`) — structurally the existing snapshot frames **plus** a leading
`(watch_id, gid)`, **reusing the same chunked, backpressure-paced, cutover-after-END mechanism**.
*(This is the one place where "reuse `SnapshotBegin/Chunk/End`" must mean "reuse the mechanism," not "reuse
the literal frame": multiplexing forces the tag, and byte-stability of the built plane forbids editing the
existing frame.)*

### 5.2 `WATCH_CREATE` (client→server)

```
WATCH_CREATE payload:
  [ watch_id:u64 ]
  [ scope:u8 ]                    # 0=GLOBAL, 1=REGIONAL, 2=LOCAL  (§1 A2-1)
  [ target_kind:u8 ]             # 0=KEY, 1=PREFIX, 2=FULL
  [ path_len:u32 ][ path:bytes ] # UTF-8 canonical path (§1 §3); path_len==0 for FULL
  [ cursor_vector ]              # W3-5 encoding; count==0 ⇒ "from now per shard"
  [ flags:u8 ]                   # bit0=full_chain_verify, bit1=prev_value, bit2=with_initial_snapshot,
                                 # bit3=signed_base, bit4=shard_bound, bit5=signed_progress (W5-4a);
                                 # bits 6-7 undefined
```

**W5-4.** `WATCH_CREATE` creates a new watch, or **resumes** an existing logical watch after reconnect (a
resume is just a `WATCH_CREATE` carrying the saved cursor vector — there is no separate resume frame). The
server **MUST** authorize it at subscription (W7) **before** emitting any `WATCH_CREATED`, snapshot, event,
or progress frame for it. `watch_id` **MUST** be unique per connection (W2-8). For a KEY/PREFIX target the
`path` **MUST** be a canonical §1 path; for FULL the `path` **MUST** be empty.

**W5-4a (the `WATCH_CREATE` flags).** The `flags` byte carries:

- **`bit0 = full_chain_verify`** — selects the untrusted-edge mode (W8-4): the server streams the verbatim
  signed chain and the client verifies + filters locally. Requires root-scope grant (W7-3).
- **`bit1 = prev_value`** — requests the pre-image of each change (etcd `prev_kv`, `prior-art.md` §1.2). A
  server **MAY** leave this **unsupported in v1** (the snapshot/delta model carries the post-image; the
  pre-image is a named v2
  extension, W10-2) — if unsupported, the server **MUST** ignore the bit, **MUST NOT** populate a `prev`
  field, and a driver **MUST NOT** require it unless it has negotiated it.
- **`bit2 = with_initial_snapshot`** — requests the **existing state** before tailing (W3-4): the server
  puts each covered shard into `SNAPSHOT_FIRST` (W5-5) and transfers a prefix-filtered catch-up snapshot
  (§5.8) **before** the first tail event, then resumes tailing. This is the **only** way to request existing
  state; **cursor `0` alone means "from now per shard," not "replay"** (W3-4). A driver that wants a
  watch-plus-current-state **MUST** set this bit (the v1-mandated snapshot-then-tail path).
- **`bit3 = signed_base`** — a `full_chain_verify` sub-mode (W8-4b): every catch-up snapshot the server sends
  to the watch (initial, gap, or demotion) **MUST** carry a base attestation in snapshot-trailer TLV `0x0002`
  (§06 F7-2). Requires bit0. `full_chain_verify` **with** `with_initial_snapshot` **MUST** set it — a server
  **MUST** reject bit0 + bit2 without bit3 with `BAD_SUBSCRIBE` (an unsigned base cannot be verified).
- **`bit4 = shard_bound`** — a `full_chain_verify` sub-mode (W8-4a): the serving node verifies and then re-signs
  every forwarded delta over its shard `gid` (a verbatim `NOTIFY` carries no `gid`, and one key signs every
  shard). Requires bit0.
- **`bit5 = signed_progress`** — a `full_chain_verify` sub-mode (W8-4c, W8-4d): right after `WATCH_CREATED` the
  serving node sends a signed statement of exactly which shards it covers, and then each covered shard a periodic
  signed progress statement, both bound to the `watch_id`, which the driver chooses at random as its client nonce.
  Requires bit0.

A server **MUST** reject (`BAD_SUBSCRIBE`): bit3, bit4 or bit5 without bit0; bit0 + bit2 without bit3; bit0
**without all of bit3, bit4 and bit5** — the bit0-only legacy mode has none of the W8-4a/W8-4b/W8-4c guarantees,
so it is **refused by default**, and no in-repo caller uses it, so no legacy opt-in exists; and bit0 when it holds
no signing key. A reference driver in `full_chain_verify` mode **always** sets bit3, bit4 and bit5.

**Mixed-version compatibility (normative).** "Old" means before W8-4a (known-flags mask `0x07`).

| Client sends | Old server | New server |
|---|---|---|
| no bit0 (trusted-edge mode) | served, unchanged | served, unchanged (byte-identical) |
| bit0 only (an old client) | served as unsigned `WATCH_EVENT`s — **none** of the W8-4a/b/c guarantees (the defect this revision fixes) | **refused** `BAD_SUBSCRIBE` — the old client fails loudly instead of being told it is verified |
| bit0 + bit3 + bit4 + bit5 (a new client) | **refused** `BAD_SUBSCRIBE` (unknown bits, W1-3) — the new client fails loudly, never runs unprotected | served with W8-4a + W8-4b + W8-4c |

An **unrecognized** flag bit — one outside the six defined above — is a **fail-closed reject, not an
ignore**: the server **MUST** reject a `WATCH_CREATE` carrying an **undefined** bit with **`BAD_SUBSCRIBE`**
(W1-3). This is what lets bit3/bit4/bit5 be assigned without a wire-version bump: upgrade contract **C3a**
(`docs/architecture/upgrade-capability.md`) — every shipped server rejects them, the fields they scope (the nonce
hint, the two reserved `WATCH_SNAPSHOT_CHUNK` indices, trailer TLV `0x0002`) reach only connections that set them,
and the driver enforces each mode itself. The earlier "reject **or** ignore" phrasing was ambiguous; it conflated two distinct cases — a
**defined** bit the server does not **support** (only `prev_value` today) is **ignored** per its own rule
above, whereas an **undefined** bit is **rejected**. This fail-closed check is enforced at the **session
layer**, **not** the wire codec: `WatchTargetValidator` rejects `(flags & ~KNOWN_FLAGS_MASK) != 0` as
`BAD_SUBSCRIBE`, while the codec (`EdgeFrame.WatchCreate`) accepts any `flags` byte `[0,255]`. The same session
layer — not the codec — enforces the path grammar (`MAX_PATH_BYTES = 1024`, canonical segments; W2-4) and the
`scope` / `target_kind` range checks, all as `BAD_SUBSCRIBE`. A driver **MUST NOT** set a flag it has not
negotiated; and because a driver only ever **sends** `WATCH_CREATE` flags (it never receives a flags byte), it
validates its own request **client-side** before sending and needs no receive-side flag handling.

**W5-4b (multi-shard initial snapshot is per-shard, not a consistent cut).** With `with_initial_snapshot`
at N > 1, each covered shard delivers its state as of its **own** `snapshot_seq`, captured independently
at different instants, then tails from that `snapshot_seq`. The union is **NOT** a global point-in-time
cut. A driver **MUST NOT** treat the assembled initial state as a cross-shard consistent snapshot; it is
per-shard-current, then per-shard-tailed. *(There is no cross-shard consistent snapshot to take — no
global clock, cross-shard atomicity DISCLAIMed; §6 W6-1. Each covered shard's `SNAPSHOT_FIRST` is seeded
independently, W5-5 / W5-10.)*

### 5.3 `WATCH_CREATED` (server→client)

```
WATCH_CREATED payload:
  [ watch_id:u64 ]
  [ shard_count:u32 ]
  ( gid:u32  latest_seq:u64  mode:u8 )*shard_count     # mode: 0=TAIL, 1=SNAPSHOT_FIRST
```

**W5-5.** A successful, **authorized** `WATCH_CREATE` is acknowledged by exactly one `WATCH_CREATED`, which
**MUST** be the **first** frame the server emits for that `watch_id`. It carries the **per-shard initial
mode vector**: for each covered shard, the shard's current `latest_seq` and whether that shard's substream
starts in `TAIL` (cursor recoverable from the buffer) or `SNAPSHOT_FIRST` (the cursor is **behind the
buffer**, **or** the `with_initial_snapshot` flag is set — W5-4a — a catch-up snapshot follows for that
`(watch_id, gid)`, §5.8). A cursor component of `0` **alone** yields `TAIL`/from-now (W3-4); it does **not**
by itself select `SNAPSHOT_FIRST`. A driver **MUST** treat `WATCH_CREATED` as the "authorized and live"
signal, **except** on a `full_chain_verify` watch: there the frame is unsigned, a relay can forge or edit it, and the
driver treats the watch as authorized and live only once the signed coverage statement that follows it verifies and
lists exactly the shards `WATCH_CREATED` lists (W8-4d). A `full_chain_verify` driver also **MUST** treat a second
`WATCH_CREATED` for the watch on one connection as a terminal verification failure (W8-4a rule 4), since an honest
server sends exactly one. *(The per-shard mode vector is why the
connection-level `SUBSCRIBE_OK(latestSeq, Mode)` — a single scalar mode — cannot serve a multi-shard watch:
shards resume independently, so one may `TAIL` while another needs `SNAPSHOT_FIRST`.)*

The server's outbound queue is bounded, so it can be full when a `WATCH_CREATED` or a `WATCH_CANCELED` is due. The
server **MUST NOT** drop either for that reason: it holds the frame and sends it ahead of every later data frame of the
connection, and sends the frames it held in the order it produced them. A server that cannot hold any more closes the
connection with `ERROR_CLOSE(SERVER_SHUTDOWN)` instead; the reference server does so once it holds twice its
per-connection cap of live watches.

### 5.4 `WATCH_EVENT` (server→client)

```
WATCH_EVENT payload:
  [ watch_id:u64 ]
  [ gid:u32 ]
  [ S:u64 ]                       # the shard's applied-mutation seq for THIS shard-commit
  [ commit_ts:u64 ]               # leader commit wall-clock (ADR-0035); freshness only, NOT a cursor (W3-3)
  [ change_count:u32 ]
  ( key_len:u32  key:bytes  kind:u8  val_len:i32  val:bytes )*change_count
                                  # kind: 0=PUT, 1=DELETE
                                  # val_len is i32 — the sole signed length width among the §2 watch frames
                                  #   (all others are u32); a driver MUST read it signed (a u32 read misparses
                                  #   the -1 sentinel as 4294967295):
                                  #     val_len >= 0  ⇒ value PRESENT (val_len == 0 ⇒ empty value present)
                                  #     val_len == -1 ⇒ NO value (a DELETE)
                                  # (the pre-image `prev` is NOT a v1 field; it is the W10-2 v2 extension)
```

**W5-6 (one event = one shard-commit; batch-atomic; ascending within `(watch_id, gid)`).** A `WATCH_EVENT`
carries the **matching changes of exactly one shard-commit** (one Raft entry = one `CommitNotification`).
The server **MUST NOT** split one shard-commit across multiple `WATCH_EVENT` frames (batch atomicity, W6);
**MUST NOT** coalesce multiple commits into one `WATCH_EVENT`; and **MUST** emit events in **ascending `S`
order within a `(watch_id, gid)`**. `changes` contains **only** the keys of that commit that match the
watch's target filter (trusted-edge filtered mode; W8-4). A commit with no matching keys produces **no**
`WATCH_EVENT` (the cursor still advances via the next event or a `WATCH_PROGRESS`; W4-4). *(An explicit
**fragmentation** flag for a single oversized commit that cannot fit one frame is a named v2 extension,
W10-3; out of scope for v1. The existing `NOTIFY` batch caps —
`MAX_NOTIFY_BATCH`/`MAX_NOTIFY_BATCH_BYTES` — and the 2 MiB frame cap bound a single `WATCH_EVENT`.)*

### 5.5 `WATCH_PROGRESS` (server→client — the bookmark)

```
WATCH_PROGRESS payload:
  [ watch_id:u64 ]
  [ cursor_vector ]               # W3-5 encoding: per covered shard, its current S (no events)
  [ server_now_millis:u64 ]       # for the staleness frontier (W8-3)
```

**W5-7.** `WATCH_PROGRESS` is the **bookmark** (etcd `progress_notify` analog). It carries, with **no
events**, the current per-shard `S` for the watch's covered shards, so an **idle** watcher can advance its
cursor components (W4-4) and so the driver can compute the per-shard staleness frontier (W8-3). The server
**MUST** emit `WATCH_PROGRESS` **periodically** for an otherwise-idle watch. The reference server owes a watch a
bookmark once, for one of its covered shards, it has sent the watch nothing that names its position there (its
`WATCH_CREATED`, a `WATCH_EVENT`, a base's `WATCH_SNAPSHOT_END`, or a bookmark) for `heartbeatMs`, whatever that
shard's drain is doing: a watch whose keys see no commits on a busy shard is bookmarked like one on a quiet shard. It
sends a bounded number of bookmarks per session sweep, after that sweep's data, taking the due watches in turn: a
connection with more watches than its outbound queue holds gets every bookmark over a few sweeps, and a bookmark the
queue refuses waits for a later sweep; it never closes the connection.

A bookmark component is bounded on **both** sides:

- **Lower bound (monotonic).** A `WATCH_PROGRESS` component **MUST NOT** be lower than one the client could
  already have derived from a delivered `WATCH_EVENT` on a live stream — a bookmark only advances. (Combined
  with the W6-5 component-wise max-merge, this also handles etcd's node-local-progress caveat: a lagging
  replica's lower bookmark never regresses the client's cursor.)
- **Upper bound (the no-silent-gap clamp — normative).** A `WATCH_PROGRESS` component for shard `gid`
  **MUST NOT exceed the serving tier's verified-and-filtered frontier** for that shard — the edge's applied
  cursor over commits it has **actually received, verified, and filtered**. A bookmark **MUST NOT** advance
  the client past commits the serving tier has **not itself examined**, because the client would then skip a
  matching change that arrives later for an `S` it has already passed — a **silent gap** that violates W6-1.
  In particular, when a bookmark rides the connection-level `HEARTBEAT`, the server **MUST** apply the same
  `latestSeq == cursor` clamp `StalenessTracker.recordFrontier` already encodes (it advances the frontier
  only where the edge's applied cursor has caught up to `latestSeq`) — it **MUST NOT** forward the raw
  `HEARTBEAT.latestSeq`, which can be **ahead** of what the edge verified and filtered.
- **Owed bases.** A component is a position the watch holds. While the watch is owed a shard's base (a
  `SNAPSHOT_FIRST` shard, or a catch-up of that shard sent to or owed to the watch) and its `WATCH_SNAPSHOT_END` has
  not been sent, the server **MUST NOT** include a component for that shard; the frame carries the watch's other
  shards.

*(`WATCH_PROGRESS` MAY ride the connection-level `HEARTBEAT` for an all-idle connection under the clamp
above; the per-watch `WATCH_PROGRESS` is the normative bookmark. The clamp machinery already exists —
`StalenessTracker.recordFrontier` — so this is one clause, not new machinery.)*

### 5.6 `WATCH_CANCEL` (client→server)

```
WATCH_CANCEL payload:
  [ watch_id:u64 ]
```

**W5-8.** Cancels the watch. The server **MUST** stop emitting frames for that `watch_id` after it
processes the cancel, including the rest of a catch-up substream it was sending under that `watch_id`; the client
**MUST** tolerate in-flight frames for a just-canceled `watch_id` until it observes a quiescence (which is why a
`watch_id` is **not** reused, W2-8). The connection and other watches are unaffected. A server-initiated terminal
close is `WATCH_CANCELED` (§5.7), not `WATCH_CANCEL`.

### 5.7 `WATCH_CANCELED` (server→client — terminal per-watch close)

```
WATCH_CANCELED payload:
  [ watch_id:u64 ]
  [ code:u8 ]                      # an ErrorCode (W7-5 / W6-4)
  [ has_oldest:u8 ]                # 0 or 1
  [ cursor_vector ]                # present iff has_oldest==1: per-shard oldestRetainedSeq (GAP case), or the
                                   # server's current topology epoch (STALE_TOPOLOGY case)
  [ msg_len:u32 ][ msg:bytes ]     # diagnostic only
```

**W5-9.** `WATCH_CANCELED` terminates **one** watch (not the connection). It carries an `ErrorCode` (the
existing taxonomy plus the §2 addition, W7-5) and, for the `GAP_UNRECOVERABLE` case (W6-4), the per-shard
`oldestRetainedSeq` vector so the driver knows where a re-list must land. For `STALE_TOPOLOGY` the server sets
`has_oldest = 1` with a `cursor_vector` whose `topologyEpoch` is its current epoch (and no components), so a driver
that holds no cursor of that epoch learns where to re-hydrate (W3-5). A driver that predates this ignores the field,
as W5-9a requires of every driver. The frame is unsigned: a `full_chain_verify` driver uses the named epoch only to
choose the epoch of its next `WATCH_CREATE`, and moves to it only once that connection's signed coverage statement
verifies at it (W8-4d). The connection and other watches survive. *(A connection-level fatal error uses
`ERROR_CLOSE`, W5-2.)*

**W5-9a (v1 deferral — the `oldest` vector is not yet populated).** In v1 the server emits
`WATCH_CANCELED(GAP_UNRECOVERABLE)` with **`has_oldest = 0`** (no `oldest` vector) at **both** N = 1 and
N > 1. The frame is wire-complete (the `oldest` field is optional by construction, §5.7); the per-shard
`oldestRetainedSeq` smart-resume payload is a **v1.x follow-up**. A v1 driver receiving
`GAP_UNRECOVERABLE` **MUST** recover by re-listing current state (§1 `list`) and re-creating the watch
from its own last-held cursor vector — it **MUST NOT** depend on a server-supplied `oldest`. *(The wire and
codec already carry `has_oldest`; only the server-side population is deferred. W6-4 cross-refs this
deferral.)*

### 5.8 The catch-up substream (`WATCH_SNAPSHOT_*`)

```
WATCH_SNAPSHOT_BEGIN payload:  [ watch_id:u64 ][ gid:u32 ][ snapshot_seq:u64 ][ chunk_count:u32 ][ total_bytes:u64 ]
WATCH_SNAPSHOT_CHUNK payload:  [ watch_id:u64 ][ gid:u32 ][ index:u32 ][ bytes:bytes ]      # bytes ≤ 1 MiB
WATCH_SNAPSHOT_END   payload:  [ watch_id:u64 ][ gid:u32 ][ snapshot_seq:u64 ]
```

**W5-10 (per-shard inline catch-up — reuses the chunked snapshot-transfer mechanism).** When a shard component is in
`SNAPSHOT_FIRST` (fresh-with-existing-state, or fallen behind the buffer — W6-3), the server **MUST**
transfer a **prefix-filtered snapshot of that one shard** as a `WATCH_SNAPSHOT_BEGIN` → `*_CHUNK` →
`*_END` substream tagged `(watch_id, gid)`, backpressure-paced, with **cutover only after `END`** — then
resume **tailing that shard from `snapshot_seq`**. The snapshot is **prefix-filtered** to the watch's
target (ADR-0020), so a watcher receives only its target's keys, not the whole shard. A substream is sent only to a
watch that covers the shard (W2-8). When the watches of one connection share a drain per shard, the drain's own
catch-up goes to the watch that started the drain, if that watch is live and covers the shard, and every other watch
that covers the shard is sent a base of its own. So is a watch that joins while the catch-up is in progress, if the
catch-up lands past the position its `WATCH_CREATED` named, since the drain resumes from the catch-up's position.
**Only the lagging
shard's substream snapshots; the other shards' substreams MUST continue uninterrupted** (the cursor-vector
payoff vs etcd's whole-watch cancel; W6-3, `configd-analysis.md` §8). A driver **MUST** apply the chunks
in order, **MUST NOT** act on a partial snapshot before `END`, and on `END` **MUST** set
`cursor[gid] = snapshot_seq` and resume. **`full_chain_verify` carve-out (W8-4b):** on a `full_chain_verify`
watch the snapshot is **not** prefix-filtered (the target is match-all; the driver filters locally), and the
driver **MUST** first verify its base attestation — a missing or invalid attestation, or any
`WATCH_SNAPSHOT_*` on a watch that did not negotiate `signed_base`, is a terminal verification failure with
nothing applied. A driver **MUST** also bound, in bytes as well as in count, what it holds for the application and
what waits to be verified, and a replayed base cannot be counted against it (W8-4b discards a base that is not newer
than the live position). It applies the bound as backpressure, never by dropping an event: past it the driver stops
reading, so its acks stop and the server's slow-consumer ladder acts (W8-6). An application that cancels its
subscription to the stream takes nothing again, so the driver **MUST** then hold nothing more for it: otherwise the
bound parks the reader for good, and on a shared connection every sibling watch stops with it. What the driver
drops for it is never covered by a persisted or reported position (W6-1). The reference driver, in both modes,
stops reading once 4096 events, or the smaller of its per-snapshot cap and 64 MiB of them, wait for the application;
a single event larger than that (a large base) is still delivered, and the driver stops reading after it. What it
sends is bounded the same way: only the latest `CURSOR_ACK` matters, so acks coalesce, and the reference driver fails a connection whose socket write stays blocked past the read-idle deadline
(a peer that stopped reading). A driver **MUST** bound the bytes it holds for **all** of one connection's in-flight transfers
together, not only per transfer, since one connection may run a transfer per covered shard; the reference driver
holds them to its per-snapshot cap and treats a breach like the per-snapshot cap (a protocol violation that ends
the watch).

**W5-10a (a base replaces the shard's state — both modes, normative).** A completed catch-up snapshot is the
**complete** state of the watch's target within that shard as of `snapshot_seq`; it is not a list of upserts. A
driver **MUST** hand it to the application as exactly that: a signal that carries every key of the target present in
that shard and that says every other key of the target in that shard is gone. It **MUST** deliver the signal even
when the snapshot holds no key of the target (that is how the application learns the keys it held there were
deleted), and **MUST NOT** depend on remembering which keys it delivered before, because the application's state
can outlive the driver (a process restart resumes from a persisted cursor, then re-bootstraps). This covers every
snapshot: an initial-state request, a W6-3 catch-up, and every re-bootstrap after `GAP_UNRECOVERABLE`,
`STALE_TOPOLOGY`, a broken snapshot or an unreadable cursor. Without it a deletion that falls in a gap is lost: the
newer snapshot simply omits the key and an upsert-only delivery leaves the deleted value in place. Within one
topology epoch a key maps to one shard (W2-3), so an application identifies the keys a base replaces by the `gid` of
the events that delivered them. The reference driver emits a `WatchEvent` of kind `BASE`. The connection-level
`SUBSCRIBE` plane (W5-12) follows the same rule for the whole subscription
([`06-wire-framing.md`](06-wire-framing.md) F6-6b).

A driver **MUST** hand every event, a base included, to the application with its position `(topologyEpoch, S)`: the
topology epoch the watch was served at (W3-5; a `STALE_TOPOLOGY` refusal or, in `full_chain_verify` mode, the
signed coverage names it) and the shard's sequence within it. Positions of one shard compare lexicographically,
epoch first: a reshard restarts every shard's sequence, so a position of a newer epoch is later whatever its `S`.
A driver persists its cursor only once the application has every event before it (W6-1), so the durable cursor
trails the application, and after a crash between the two the restarted watch resumes from the older cursor, the
only floor the driver has (W3-4a). A serving node that lags behind the application, and that no longer holds that
cursor in its buffer, then serves an older base; applying it moves the application back until a caught-up node
streams the newer commits again. An application whose state outlives the process therefore:

- persists, with that state, the position of the last event it applied for each shard;
- applies a base of shard `gid` at `(e, S)` by replacing every key it holds from shard `gid`, unless the base's
  position is below the one it holds for `gid`, in which case it ignores the base: the commits that follow the base
  on the stream are then at or below its own position until the stream passes it, and it drops those as
  redeliveries;
- drops a change event at or below the position it holds for its shard (the at-least-once dedup, W6-1).

The driver cannot apply this rule for the application across a restart: what it persists is behind what the
application applied, by design, and it cannot persist a position before the application has its events without
breaking W6-1. Within one process the driver never delivers a base below a position it has handed over (the
floors of W3-4a). An application may also pass its own persisted position back as the watch's resume cursor, which
makes it the driver's floor.

A shard with no data has no snapshot to send: asked for its base, it is served `TAIL` at `latest_seq = 0`, and its
base is the empty state at `0`. A trusted-edge driver delivers that empty base when `WATCH_CREATED` names the shard,
whenever its `WATCH_CREATE` set `with_initial_snapshot` (the application's initial-state request or the driver's own
re-bootstrap). Whether a shard holds data is its store's answer, not its buffer's: a buffer that has recorded nothing
and does not yet know where its history starts (just after a restart, or a snapshot install that moved the store)
proves nothing, so a shard whose store is at `V > 0` is `SNAPSHOT_FIRST` at `V`, never `TAIL` at `0`. A
`full_chain_verify` driver cannot take an unsigned `TAIL` as proof, so a shard that owes a base with floor `0` (W8-4a
rule 10) has it from the first verifying proof that its state at `0` was empty: a verified delta from version `0` (the
empty base is delivered before the delta), or a verified signed progress statement at `latestSeq = 0` (W8-4c), which a
serving node signs only for a shard it holds at version `0` and which no one can replay to another connection. A shard
whose floor is above `0` never takes an empty base: its serving node is behind it (W3-4a).

A topology change (W8-4d) can renumber shards and move a key to another `gid`. When the driver moves to a new epoch,
it delivers an empty base for every shard it held in the old epoch that the new epoch does not have, at the new
epoch (so it is above any position of the old one and an application that ignores an older base still applies it),
and it delivers these before it persists or reports any position of the new epoch, so a restart that loses them
re-hydrates from the old epoch and delivers them again.
Every shard of the new epoch then gets its own base. An application that applies
each base to the keys it holds under that `gid`, and records a key's `gid` anew whenever an event delivers the key,
converges; a key that moved can be absent between the base that removes it from its old `gid` and the one that adds
it under its new `gid`.

### 5.9 Wire version and negotiation

**W5-11.** Per W1-2, the §2 frames require edge wire version **`0x02`**. A connection speaks **exactly one**
edge wire version for its lifetime, **pinned by the first frame** — *agreed* here means first-frame-pinned,
**not** a negotiation handshake (no hello/capabilities frame; [`06-wire-framing.md`](06-wire-framing.md) §F4) —
the per-connection "design-A" model (W1-3).
On a `0x02` connection **every** frame — including a reused `NOTIFY` (W5-2) — carries the `0x02` version
byte; on a `0x01` connection every frame carries `0x01`. A `0x02`-capable server **MUST** still serve a
`0x01` connection (the existing fan-out plane) **byte-identically** — the `0x01` golden fixtures stay valid,
and §2 adds separate `0x02` fixtures (W1-3). A `0x01`-only peer **MUST** fail closed on a `0x02` frame
(`BAD_WIRE_VERSION`). A driver **MUST NOT** send a `WATCH_*` frame on a connection that negotiated `0x01`.

### 5.10 Naming reconciliation: `SUBSCRIBE` vs `WATCH_CREATE`

**W5-12 (normative reconciliation — read with §3 AU4-1).** The RFC uses two subscription concepts; a driver
**MUST** keep them distinct:

- **`SUBSCRIBE` / `SUBSCRIBE_OK`** (`0x01`/`0x02`) is the **connection-level** edge fan-out subscription
  (one per connection; the built plane; carries a **scalar** `resumeCursor` + `failoverResumeCursor`). It is
  **not** the client-facing watch.
- **`WATCH_CREATE` / `WATCH_CANCEL`** (`0x0A`/`0x0B`) is the **per-watch** subscription (many per
  connection; carries a `watch_id` and the **cursor vector**).

§3's generic word **"SUBSCRIBE"** in the connection lifecycle
([AU4-1](03-authentication.md#4-the-connection-lifecycle--authenticate-before-any-data),
[AU8-2](03-authentication.md#8-composition-with-1-and-2)) refers, **on the watch path**, to
**`WATCH_CREATE`**: authentication (the mTLS handshake) completes first, then the **`WATCH_CREATE`** is
authorized as a streaming read **before any data frame** (W7, W8-2). The scalar `SUBSCRIBE.resumeCursor` is
the **N = 1 degenerate** of the `WATCH_CREATE` cursor vector; a driver **MUST** treat the client-facing
cursor as a vector regardless (W1-1).

---

## 6. Delivery and ordering guarantees

This is the **honesty** section: a driver **MUST** rely on exactly the guarantees that hold, and **MUST
NOT** rely on the ones that do not. This surface is the cross-shard consistency contract
(ADR-multiraft-cross-shard / ADR-0019) projected onto a change stream; it is **identical** to §1's subtree
ordering contract (§1 [A4-2](01-paths-and-access.md#41-a-subtree-scatters-subtree-ops-are-scatter-gather),
[A9-2](01-paths-and-access.md#9-forward-compatibility-and-composition-with-the-watch-section)).

**W6-1 (the guarantee table — normative).**

| Guarantee | Holds? | Basis / driver obligation |
|---|---|---|
| **Per-key order** — one key's PUT/DELETE events arrive in commit order | ✅ | a key → one shard → one monotonic `S` |
| **Per-shard order** — one shard's events arrive in ascending `S`, gap-free within the window | ✅ | one Raft log per shard; `readSince` contiguity |
| **Atomic per shard-commit** — all matching keys of one shard `BATCH` arrive together | ✅ | one Raft entry = one `CommitNotification` = one `WATCH_EVENT` (W5-6) |
| **No silent gap within the window** — no committed change to a watched key is skipped while the component stays in-window | ✅ | `readSince` ⇒ `Ok` (contiguous) **or** `Gap` (W6-3); never a silent skip. A shard's buffer holds only what it recorded: after a restart (its store restored at `V`, its buffer empty) or a snapshot install that moved its store past it, it answers every cursor below that version with `Gap` |
| **At-least-once + `(gid, S)` dedup** — resume/failover MAY redeliver from the cursor | ✅ | a driver **MUST** dedup: **drop a `WATCH_EVENT` iff `S ≤ cursor[gid]`** (W4-2); in `full_chain_verify` mode **drop a `NOTIFY` delta iff `S ≤ cursor[gid]`, before verifying it** — a redelivery is never a verification failure (W8-4a). A driver **MUST** make a position durable, and report it as the watch's cursor, only once it has handed the application every event up to it (the subscriber's `onNext` returned, or a blocking poll took it); a position whose events were dropped (the subscriber cancelled or failed, the watch ended) is never made durable. A shard whose base is owed (`SNAPSHOT_FIRST`) gains no position from the connection until the application has that base: the driver ignores a `WATCH_PROGRESS` component for it, hands the application no `WATCH_EVENT` of it before the base (the shard's tail resumes after the base, W5-10), and persists and reports only the position it held before it asked for the base (`0` for an initial-state request) |
| **Bounded-staleness freshness, per shard** | ✅ | exposed via the frontier (W8-3); a watch is **ordered, not linearizable** |
| **Cross-shard / global total order** | ❌ | **no** cross-shard log/sequencer (§3, W3-2); driver **MUST NOT** assume it (W6-2) |
| **Cross-shard atomicity** — a multi-shard change is all-or-nothing | ❌ | DISCLAIMed for writes; watches inherit it |
| **Linearizable / read-after-write via the watch** | ❌ | a watch may lag the leader; use the strong-read path for freshness (W8-1) |
| **A single scalar resume token** | ❌ | resume is a **vector** (§3, W1-1) |

**W6-2 (the cross-shard-order prohibition — restate to the application).** A driver **MUST NOT** present or
imply cross-shard / global order. Concretely: if a client PUTs `A` (shard 0) then `B` (shard 1), a PREFIX
watch covering both **MAY** deliver the `B` event before the `A` event. A driver's public API **MUST**
surface **per-key** and **per-shard** order only, and **SHOULD** document this explicitly so application
authors do not encode a false global-order assumption.

**W6-2a (the orderedness predicate — how a client reads the tags).** Two delivered events e1, e2 are
**ORDERED** iff they carry the same `gid`, and then their order is ascending position `(topologyEpoch, S)`,
compared epoch first (e1 before e2 iff `e1.topologyEpoch < e2.topologyEpoch`, or the epochs are equal and
`e1.S < e2.S`, W5-10a); this relation is transitive and is the **only** order the stream asserts. Two events for
the same key within one topology epoch are always same-`gid` (a key maps to one shard until a reshard, which is a
new epoch the watch re-hydrates at, W2-3 / INV-PATH / W3-5) and hence always ordered — this **is** per-key order. Two events with different `gid` are **CONCURRENT**:
no order in either direction, ever. A driver **MUST NOT** infer order from arrival sequence, from `S`
magnitude across gids, or from `commit_ts` (a per-leader wall clock, W3-3). A driver **MUST** surface
exactly this to the application: per-gid / per-key order only; the cross-gid interleaving it presents is
an arbitrary, non-normative merge (W4-2).

**W6-3 (compaction / too-old ⇒ inline per-shard snapshot resync, not whole-watch cancel).** When a
component `S_i` has fallen behind shard `i`'s retained window, the buffer's `readSince(S_i)` returns
`Gap(oldestRetainedSeq)`. The window starts no lower than the version the shard's store held when the buffer began
recording, so a component from before a serving node's restart is behind the window even though nothing was
evicted. The server **MUST** then put **only that shard's** substream into
`SNAPSHOT_FIRST` and perform an **inline per-shard catch-up snapshot** (§5.8), then resume tailing. That the
**other shards' substreams continue uninterrupted** is a **v1 obligation delivered by the coordinator**:
each shard has its own core + buffer + `FilteringReplaySource`, so only the lagging shard goes
`SNAPSHOT_FIRST` while the others keep tailing (per-shard isolation is structural; W3-7, W9-3). A driver
**MUST** handle a mid-stream `WATCH_SNAPSHOT_*` substream for one `gid`
without tearing down the whole watch — **except** on a `full_chain_verify` watch, where the substream is
accepted only with a verifying base attestation (W8-4b) and an unattested one ends the watch. *(Contrast for implementors: etcd cancels the **whole** watch on
compaction (`ErrCompacted`) and the client re-lists everything — `prior-art.md` §1.4; Configd re-lists
**one shard, inline**, and keeps the rest streaming; `configd-analysis.md` §8.)*

**W6-4 (the genuinely-unrecoverable case ⇒ terminal `WATCH_CANCELED(GAP_UNRECOVERABLE)`).** If the replay
source cannot cover the needed range **at all** (not even via snapshot), the server **MUST** terminate that
watch with `WATCH_CANCELED(watch_id, GAP_UNRECOVERABLE, oldest=<per-shard oldestRetainedSeq>)` (in v1 the
`oldest` vector is **not yet populated** — the server sends `has_oldest = 0`; W5-9a). The driver
**MUST** then **rebuild its baseline and re-create the watch from the new frontier**, by **one** of two
equivalent means:

- **(a) the watch-plane-native path** — re-`CREATE` the watch with `with_initial_snapshot` set (a fresh
  per-shard catch-up snapshot, §5.8) and tail forward from it, presenting each snapshot to the application as a base
  that replaces the shard's state (W5-10a). A **watch-only** driver (no HTTP plane) **MUST** use this path; it stays
  entirely on the edge plane and needs no `list` op.
- **(b) the HTTP-plane path** — re-`list` current state (per §1's paginated `list`, §1
  [§4.2](01-paths-and-access.md#42-the-list-operation), using the **same** cursor-vector type) and re-`CREATE`
  the watch from the listed frontier. **Not for `full_chain_verify`:** a listed baseline is not signed, so a
  `full_chain_verify` driver **MUST** use (a), whose snapshot carries a base attestation (W8-4b).

Both rebuild the identical baseline (the current committed state) and re-establish the watch; a driver
implementing both planes **MAY** use either. This is the only case where a driver rebuilds its baseline
(the etcd `ErrCompacted` fallback, `prior-art.md` §1.4) — the common too-old case is self-healing (W6-3).
*(`WATCH_CANCELED(GAP_UNRECOVERABLE)` is a **new per-watch terminal**: the connection and sibling watches
survive. The built plane has only a **connection-level** `ERROR_CLOSE(GAP_UNRECOVERABLE)`, so this is new
session-layer state-machine work, recorded in W9-2.)*

**W6-5 (failover — no-miss / no-dup, per shard independently).** On an endpoint or shard-leader change, a
driver **MUST** resume each shard substream at its cursor component and **MUST NOT** regress a component
(it **MUST** component-wise max-merge any failover cursor — the scalar `effectiveResumeCursor =
max(resumeCursor, failoverResumeCursor)` of the built plane, generalized to a vector; W3-6). Because `S` is
deterministic and leader-independent (W3-2), resume against a freshly elected leader yields the contiguous
run `S > S_i` (or a `Gap` → W6-3) — **no missed events, no duplicates beyond the resume boundary** (the
driver dedups by `S`, W6-1). **Shards fail over independently** — a failover on one shard **MUST NOT**
perturb another's cursor or stream (the vector payoff vs a single global cursor, which would rebuild
wholesale; `configd-analysis.md` §7). This cross-shard failover-independence is, like W3-7 and W6-3,
**delivered in v1** by the per-shard cores; shards fail over independently because each drains its own
group's local replica buffer with deterministic leader-independent `S` (trivial at N = 1, where there is
one shard and one failover timeline). The driver's per-component max-merge is vector-native from v1
regardless (W1-1).

**W6-6 (per-shard read-your-writes, not cross-shard).** A write ack returns the `(gid, S)` of the commit
(ADR-0033/0019). A driver that wants to observe its **own** write on a watched key **MUST** ensure its
watch cursor for that `gid` starts **≤ `S`**. This is **per-shard** read-your-writes (INV-RYW), **not**
cross-shard; a driver **MUST NOT** generalize it to a global guarantee.

---

## 7. The watch-authorization contract

> *The full streaming `ErrorCode` reaction table — including `NOT_AUTHORIZED` (the `403`-class per-watch reject
> this section defines, carried in `WATCH_CANCELED`) and the catch-up ladder — is consolidated in
> [§07](07-errors.md) (the single source of truth); §07 and this section **MUST** agree.*

A watch is authorized as a **streaming read**. This section **restates §1
[§6](01-paths-and-access.md#6-the-watch-authorization-contract-normative) normatively**; both **MUST
agree**, and **§2 MUST NOT weaken §1** (§1
[A9-3](01-paths-and-access.md#9-forward-compatibility-and-composition-with-the-watch-section)). The clauses
below are the §1 A6 clauses bound to the §2 wire.

**W7-1 (authorize at subscription, before any data — = §1 A6-1).** A watch on target `T` **MUST** be
authorized **at `WATCH_CREATE` time, before any payload-bearing server→client frame is emitted** for it —
specifically before any `WATCH_CREATED`, `WATCH_SNAPSHOT_*`, `WATCH_EVENT`, `WATCH_PROGRESS`, **or, in
`full_chain_verify` mode, any connection-level `NOTIFY`** (W5-2 / W8-4) — as a streaming read: the principal
(the mTLS cert-DN identity,
§3 [AU3-2](03-authentication.md#3-credential-presentation-on-the-wire)) **MUST** hold **`READ(T) ∧
WATCH(T)`** under §1's evaluation rule (§1
[A5-4](01-paths-and-access.md#53-evaluation-normative--identical-across-drivers-and-server): union of ALLOW
minus DENY, deny-precedence, default-deny) — **both** capabilities, covering **all** of `T`.

**W7-2 (whole-target coverage; reject over-broad, do not filter — = §1 A6-2).** If `T` extends beyond the
principal's authorized region, the server **MUST reject** the `WATCH_CREATE` (W7-5) and **MUST NOT**
silently narrow it to the authorized subset. A PREFIX/FULL watch requires the grant to cover the **whole**
subtree — **not** a single-key `isAllowed` check. *(Silent narrowing would give the client a
false-completeness view indistinguishable from "no changes"; a client wanting the authorized subset **MUST**
request that narrower target explicitly.)*

**W7-2a (whole-subtree coverage evaluation — the universal-quantifier lift of §1 A5-4).** §1
[A5-4](01-paths-and-access.md#53-evaluation-normative--identical-across-drivers-and-server) evaluates a
**single concrete path**. Lifting it to a PREFIX/FULL target `T` requires a **universal quantifier**: a
watch on `T` is authorized for capability `C` (here each of `READ` and `WATCH`) **iff for every key
`k ∈ T`: `C ∈ allow(k)` AND `C ∉ deny(k)`** — i.e. the union of matching ALLOW rules covers the **entire**
subtree **AND no DENY rule intersects it**. An intersecting **interior DENY** — e.g. ALLOW `READ,WATCH` on
`/a/` but DENY `READ` on `/a/secret`, target PREFIX `/a/` — **MUST** cause the subscription to be
**rejected** (W7-5), **never** silently filtered to the allowed remainder (false-completeness, W7-2). A
server **MUST NOT** discharge this by evaluating A5-4 once at the target root — that misses the interior
hole. *(Forward note: §1 §6 carries the same whole-target requirement (A6-2 / A6-4) and **may mirror this
explicit universal-quantifier phrasing** in a future §1 touch-up; this PR does **not** edit the merged §1.)*

**W7-3 (`full_chain_verify` / `FULL` requires root scope — = §1 A6-3).** A `WATCH_CREATE` with
`full_chain_verify = true`, or whose `target_kind = FULL`, streams the **entire signed chain verbatim with
no edge filtering** (W8-4) and therefore **MUST** require the principal to hold **`READ ∧ WATCH` over the
root `/**`** for that `scope`. **The full signed chain MUST NOT stream to a principal lacking the
full-scope grant.** A principal with only a subtree grant that sets `full_chain_verify`/`FULL` **MUST** be
rejected (W7-5) — it **MUST NOT** receive other subtrees' data under the guise of local verification.

**W7-4 (INV-WATCH-READ — = §1 A6-4).** For every key `k` a watch could deliver, if `READ k` would be denied
to the principal, the watch **MUST** be denied. A watch **MUST NEVER** deliver a change for a key the
principal could not read. The whole-target check at subscription (W7-2 / W7-2a) discharges this **as of
subscription, and as of each resume (W5-4),** without per-event re-checks. **But this sufficiency is scoped
to that instant:** Configd ships **live, atomic ACL reload** (the Increment-5/6 monotonic policy-version
snapshot), so a principal's grant **can be revoked while a persistent watch (W2-5) is mid-stream** on an
otherwise-healthy connection. The subscription-time check alone is therefore **not** sufficient for the
watch's whole lifetime — **W7-7** mandates bounded revocation to close that window.

**W7-5 (error surface + the mandatory negative test — = §1 A6-5; the 401/403 streaming taxonomy).** An
unauthorized `WATCH_CREATE` **MUST** be terminated by a `WATCH_CANCELED` carrying the **`403`-class**
`ErrorCode` `NOT_AUTHORIZED` (W7-5a), with **no data frame emitted first** — specifically **zero**
`WATCH_CREATED`, `WATCH_SNAPSHOT_*`, `WATCH_EVENT`, `WATCH_PROGRESS`, **or (in `full_chain_verify` mode)
`NOTIFY`** frames for that watch precede the close (i.e. **no payload-bearing server→client frame**, W7-1).
A failed **authentication** (the mTLS handshake / identity) is the **`401`-class** `AUTH_FAIL`,
surfaced at the **connection** level: the **TLS handshake fails / the connection is reset** — `AUTH_FAIL` is a
server-side close-reason/metric, **not** a wire frame a driver receives (§3
[AU4-1](03-authentication.md#4-the-connection-lifecycle--authenticate-before-any-data),
[AU5-1](03-authentication.md#5-error-taxonomy-the-401-side-composes-with-1-7); §07 E3-1). A conforming server
implementation **MUST** have a regression test proving that **(a)** an over-broad-target watch and **(b)** a
non-root-scope `full_chain_verify`/`FULL` watch are **each** rejected with a `403`-class `WATCH_CANCELED`
and **zero** preceding data frames — and case **(b) MUST explicitly assert zero `NOTIFY` frames** precede
the reject (the `full_chain_verify` carrier is the connection-level `NOTIFY`, W8-4; a test that checks only
the `WATCH_*` frames would pass while a `NOTIFY` firehose leaks the full chain to a non-root principal —
defeating the one test this contract mandates for the `full_chain_verify` gate).

**W7-5a (the 403-class error code — a REQUIRED §2 addition to the taxonomy).** §1
[A6-5](01-paths-and-access.md#6-the-watch-authorization-contract-normative) requires the streaming
authorization reject to be a **`403`-class code, distinct from the `401`-class**. The existing closed
`ErrorCode` taxonomy has `AUTH_FAIL` (the `401`/identity case) but **no distinct authorization code**.
Therefore §2 **adds one** `ErrorCode` — **`NOT_AUTHORIZED` (code `11`)**, the `403`-class authorization
reject — distinct from `AUTH_FAIL` (`4`, the `401`-class authentication failure). `11` is the **next free**
`ErrorCode` (the built taxonomy is codes `1`..`10`, with `PROTOCOL_VIOLATION = 10` — parallel to the
next-free `FrameType` `0x0A`, W5-1). This is a closed-taxonomy change and rides the same `0x02`
wire-version bump (W1-2). The mapping a server **MUST** use:

| Streaming condition | `ErrorCode` | HTTP-equivalent class (§1 [§7](01-paths-and-access.md#7-error-taxonomy)) |
|---|---|---|
| identity / credential unacceptable (authentication) | `AUTH_FAIL` (4) | **401** |
| authenticated but not granted (over-broad watch, non-root `full_chain_verify`, `DENY`, missing `WATCH`/`READ`) | `NOT_AUTHORIZED` (11) | **403** |
| malformed target / path / cursor at subscription | `BAD_SUBSCRIBE` (5) | **400** |

**W7-6 (driver reaction).** A driver **MUST** treat a `403`-class `WATCH_CANCELED` (`NOT_AUTHORIZED`) as
**permanently forbidden for this principal and target** — it **MUST NOT** retry the same `WATCH_CREATE`
unchanged (§1 [A7-2](01-paths-and-access.md#7-error-taxonomy), §3
[AU5-4](03-authentication.md#5-error-taxonomy-the-401-side-composes-with-1-7)). A driver **MUST** treat a
`401`-class connection close as **(re)authenticate**. A driver **MUST NOT** attempt a
`full_chain_verify`/`FULL` watch unless it expects the root-scope grant (W7-3; §3
[AU6-3](03-authentication.md#6-the-authenticated-principal-feeds-authorization-the-seam-driver-visible-consequences)),
to avoid a predictable `403`.

**W7-7 (bounded revocation under live ACL reload — normative).** A persistent watch (W2-5) outlives the
instant it was authorized, and Configd applies ACL policy changes **atomically at runtime** (the
Increment-5 monotonic ACL-snapshot version, observable at the serving tier). The server **MUST** therefore
**re-authorize every live watch** (per W7-1 / W7-2 / W7-2a / W7-3) on an **ACL policy-version change**, and
**MUST** force-close — `WATCH_CANCELED(watch_id, NOT_AUTHORIZED)` (W7-5) — any watch whose principal **no
longer** holds `READ ∧ WATCH` over its whole target, **within a bounded latency** of the policy-version
advance. **The bound is the property this clause fixes; the trigger is left to the veneer** (poll the
monotonic policy version, or subscribe to a policy change-notify — either satisfies the property). This is
**session/edge-layer** work, **not** consensus-tier: it composes with the **same monotonic ACL-snapshot
version the serving tier observes** (the edge has no authz today — this is part of the new watch-authz ADDS
work, W9-2), with the same monotonic discipline as `StalenessTracker`'s frontier (a
version only advances; a revocation is observed at or after the version that removed the grant). A driver
**MUST** treat a mid-stream `NOT_AUTHORIZED` `WATCH_CANCELED` as a revocation (W7-6 — do not retry
unchanged). *(This **strengthens** the contract; it does not weaken §1. Forward note: §1 A6-4's "without
per-event re-checks" carries the same implicit "as of subscription" scope and **should mirror this
bounded-revocation clause** in a future §1 touch-up; this PR does **not** edit the merged §1.)*

---

## 8. Served-from and transport

**W8-1 (edge-served is the v1 model; bounded-stale; not for read-after-write).** A watch **MUST** be
servable from the **edge fan-out plane** — replicas that already receive every committed change as a
per-shard `CommitNotification` stream — and **SHOULD** be served there by default. An edge-served watch is
**bounded-stale** relative to the leader (the fan-out latency; budget < 500 ms p99, ADR-0019; exposed via
the frontier, W8-3). A client needing **read-after-write freshness** on a specific key **MUST** use the
**linearizable strong-read path** for that key, **NOT** the watch (a watch is *ordered*, not
*linearizable*; W6-1). *(Rationale: the edge tier is the hardened, horizontally-scalable read/watch tier;
serving watches there offloads the scarce consensus plane — the etcd "any member serves a watch" precedent;
`configd-analysis.md` §4, `prior-art.md` §1.6.)*

**W8-2 (the connection lifecycle — authn → authz → stream).** A watch session **MUST** follow: **(1)**
authenticate — the mTLS handshake completes **before** any frame (§3
[AU3-2](03-authentication.md#3-credential-presentation-on-the-wire),
[AU4-1](03-authentication.md#4-the-connection-lifecycle--authenticate-before-any-data)); **(2)** for each
`WATCH_CREATE`, authorize the subscription as a streaming read **before any data frame** (W7); **(3)**
stream events / bookmarks / catch-up; **(4)** resume on reconnect by re-sending the cursor vector (W6-5).
A driver **MUST NOT** send any frame before the handshake completes, and **MUST** expect a terminal
`401`-class close for an unacceptable identity and a `403`-class `WATCH_CANCELED` for an over-grant
subscription — **with no data frame first** in either case (§3
[AU8-2](03-authentication.md#8-composition-with-1-and-2)).

**W8-3 (staleness frontier).** A driver **MAY** compute a per-shard staleness frontier from the
`commit_ts` on `WATCH_EVENT` (W5-6) and the `server_now_millis` on `WATCH_PROGRESS` (W5-7), mirroring the
edge `StalenessTracker` (frontier `= max(commit_ts of last applied, server_now where the cursor is caught
up)`; ADR-0039). This frontier is **freshness**, not identity — it **MUST NOT** be used as a cursor (W3-3).
Both inputs are **unsigned**: the frontier is trustworthy only on the trusted-edge path. On a `full_chain_verify`
watch the driver discards `WATCH_PROGRESS`, and the **only** freshness evidence is the signed progress of W8-4c.

**W8-4 (trust modes — trusted-edge filtered default vs `full_chain_verify`).** Two delivery modes, selected
by the `full_chain_verify` flag (W5-4a):

- **Trusted-edge filtered (default, `full_chain_verify = false`).** The edge **verifies** the leader-signed
  chain and **then** filters to the watch target, delivering matching changes as `WATCH_EVENT` (W5-6). **A
  malicious or compromised edge CAN selectively suppress a matching change undetectably in this filtered
  mode** (`configd-analysis.md` §5): the client sees only what the edge forwards and cannot, from a filtered
  stream alone, prove completeness. The property that "the residual risk is **wholesale stream-stall**
  (detected by the staleness frontier, W8-3), **not** selective suppression" therefore holds **ONLY under
  the trusted-edge assumption** — client ↔ its **own** edge/sidecar, in the operator's trust domain, over
  mTLS. A conforming deployment **MUST** document this trust boundary. An **untrusted** edge **MUST** use
  `full_chain_verify` (below) or the v2 signed-skip-evidence path (W10-5). *(This is a completeness/honesty
  property, not a confidentiality bypass — suppression shows the client **less**, never **more**. ADR-0038:
  server-side filtering would break the signed chain, so the edge filters **post-verification**;
  `configd-analysis.md` §4.3, §5.)*
- **`full_chain_verify = true` (untrusted edge).** The server streams the **full signed chain** of every shard
  (reusing `NOTIFY`, W5-2) with **no** edge filtering; the **client** verifies the signatures and filters
  locally — at the cost of receiving the whole write firehose (ADR-0038 ≈ write-stream rate). This mode
  **MUST** require root-scope grant (W7-3). It suits a client watching a **broad** prefix on an untrusted
  edge; it is inappropriate for a thin one-key watcher.

**The adversary `full_chain_verify` defends against (normative scope).** Every Configd server node holds the
cluster signing key (threat model T0: each node's state machine signs at apply, and the serving node signs the
W8-4a/W8-4b/W8-4c statements). The mode therefore does **not** defend against a compromised Configd node — such a node
can sign anything. It defends against a **relay, proxy, or TLS-terminating intermediary that does not hold the
key**: including an "edge" that is itself the client's mTLS endpoint, which mTLS authenticates as *the relay*,
not as the leader. Against that adversary the driver obligations of W8-4a/W8-4b guarantee: no value reaches the
application unless a key holder signed it for that shard and position; no skip, splice, reorder, or cross-shard
substitution goes undetected; no covered shard can be hidden, because the covered set itself is signed (W8-4d); a
redelivery never wedges the watch; every base replaces the application's state of its shard, so a deletion cannot be
hidden behind a forced re-bootstrap (W5-10a); and no shard is presented as current for longer than the configured
maximum staleness after the last signed progress statement it caught up with (W8-4c). A relay
can still **withhold** or **delay** the stream — that is **detected** within that bound (the watch ends,
`StaleStreamException`), not prevented — and it cannot replay recorded history to a new watch as current,
because every progress statement is bound to that watch's random nonce.

**W8-4a (the `full_chain_verify` driver contract — normative MUSTs).** A driver serving a `full_chain_verify`
watch **MUST**:

1. hold a verification key (VERIFY mode); a trust-unverified configuration **MUST** refuse to create the watch;
2. run the watch on **its own connection** (never shared, W8-6a) — and a server **MUST** refuse with
   `BAD_SUBSCRIBE` a `full_chain_verify` `WATCH_CREATE` on a connection that already carries a watch, and any
   further `WATCH_CREATE` on a connection whose first watch was `full_chain_verify`;
3. set `signed_base` (bit3), `shard_bound` (bit4) and `signed_progress` (bit5), and choose its `watch_id` at random
   (it is the W8-4c client nonce) (W5-4a);
4. reject — terminally (`ChainVerificationException` in the reference driver, the watch ends, **zero** events
   emitted from the offending delta or snapshot; the deltas of the same `NOTIFY` that precede the offending one
   verified, so they are emitted and their progress persisted) — any `WATCH_EVENT`, any `WATCH_SNAPSHOT_*` /
   `SNAPSHOT_FIRST` without a
   negotiated `signed_base`, any snapshot that breaks the W8-4b trailer rules or whose attestation is missing or invalid (a
   verified base below a W8-4b floor is not terminal: it is never applied and the watch re-bootstraps), any signed progress that
   fails W8-4c, any coverage statement that fails W8-4d, a second `WATCH_CREATED` for the watch on one connection
   (W5-5), and any `NOTIFY`, snapshot or signed progress that arrives before the connection's verified coverage
   statement or for a `gid` that statement does not cover — including, on a connection where the driver has not
   sent its `WATCH_CREATE` yet (its reader runs before it authenticates), any watch-plane frame at all, since an
   honest server sends none there;
5. for each delta in a `NOTIFY`, in this order: read the `gid` from the shard hint (below; a delta without one is
   rejected); **drop it, without verifying, iff `S ≤ cursor[gid]`** (a redelivery — W6-1; not terminal);
   verify the serving node's shard-bound signature for that `gid`; require `epoch > 0` and
   `epoch > epoch_hw[watch, gid]` (and, when the delta anchors a from-now component, also
   `epoch > epoch_hw[client, gid]`; rule 7); require `toVersion == S` (the unsigned `NOTIFY.seq`) and
   `fromVersion == cursor[gid]` — a component still at `0` on a watch that did **not** set
   `with_initial_snapshot` is **from-now** (W3-4) and is anchored by its first verified signed progress statement
   (its `latestSeq` is the signed "now", W8-4c) or its first verified delta. Such a component exists only on a
   from-now watch's creating connection: after it, a shard at `0` is at position `0` (W3-4a), and every later
   `WATCH_CREATE` asks for its base. A signed base
   (`with_initial_snapshot`) gives an **authenticated** start, **not** a **fresh** one: it proves the state was
   attested by a key holder, not that it is current — freshness comes only from signed progress (W8-4c). Once
   `with_initial_snapshot` was set
   (including a forced re-bootstrap, rule 9) a component starts at the attested base, or at version `0` for an
   empty shard, and a delta can **never** stand in for the base — after a forced re-bootstrap no delta at all is
   accepted for a shard until its base is;
6. advance `cursor[gid]` **only** by a verified delta's signed `toVersion`, a verified base's `snapshotSeq`, or
   (to anchor a from-now component only) a verified signed progress `latestSeq` — never by `WATCH_PROGRESS`
   (W4-4), `WATCH_CREATED.latest_seq`, or any other unsigned field;
7. keep the epoch high-water **per `gid`** (each shard's state machine counts signing epochs independently;
   one shard's epoch says nothing about another's), and **per watch**: cursors are per watch, so a watch whose
   cursor lags another watch's (or the subscribe plane's) **MUST NOT** be held to the other's high-water — after a
   restart it would reject its own genuine redelivery, permanently. The reference driver persists a watch's
   per-gid high-water under its cursor key and keeps a client-wide per-gid high-water that bounds only where a
   from-now component may be anchored;
8. persist the cursor **before** the epoch high-water — a high-water durable ahead of its cursor would make every
   redelivered delta after a crash fail the epoch check and end the connection on every retry; with this order
   and the drop-before-verify of rule 5 the persisted high-water is never ahead of the persisted cursor;
9. treat a persisted cursor that exists but cannot be read as a forced re-bootstrap (from-now **plus**
   `with_initial_snapshot`, i.e. a signed base) — never a silent from-now resume (W3-6, W6-1) — and treat a
   persisted per-watch epoch high-water that exists but cannot be read as terminal (never as `0`). The position of
   every shard is then unknown, so until every covered shard's base has been accepted the driver **MUST NOT**
   persist the cursor (any value it could write is one it never held) nor,
   by rule 8, the epoch high-water ahead of it: the unreadable record is what makes a restart re-bootstrap
   again;
10. on **any** forced re-bootstrap (an unsigned `WATCH_CANCELED(GAP_UNRECOVERABLE | STALE_TOPOLOGY)`, a
   structurally broken snapshot, an unreadable cursor), keep `floor[gid] = max(live cursor, persisted cursor)` for
   every shard and enforce it in W8-4b: those triggers are unsigned, so they must never be a way to roll the watch
   back onto an older genuine base. While a shard's floor is pending (its base not yet accepted), the driver
   **MUST** persist that shard, and report it as the watch's cursor, at `max(cursor[gid], floor[gid])`: its
   in-memory `0` is not its position, and a restart or resume from a `0` would start the shard over with a floor
   of `0`, where any older genuine base could roll it back. The driver also **MUST** ask for the base again (`with_initial_snapshot`) on any reconnect while a
   re-bootstrap or a floor is pending, or while any covered shard is at position `0` (W3-4a). The owed re-bootstrap belongs to the **watch**, not to the
   connection that decided it: it survives any number of connections that end before their base arrives (including
   one whose reader ends before authentication, on which the driver **MUST NOT** create the watch at all) and is
   discharged only by verified bases — once a connection that asked for them has a verified coverage statement,
   every covered shard without a known position owes its base with floor `0`. So does every such shard on a
   connection whose `WATCH_CREATE` set `with_initial_snapshot` for the application's own initial-state request. An
   owed shard with floor `0` whose first verified delta starts at version `0`, or that a verified signed progress
   statement puts at `latestSeq = 0`, has its empty base in that proof (W5-10a).

**The shard-bound delta (bit4).** The leader's delta signature (§06 F6-3) does not cover the shard, and one key
signs every shard, so a verbatim leader-signed delta proves nothing about **which** shard it belongs to — and
`NOTIFY` carries no `gid` at all. Under bit4 the serving node, which holds the key, replaces each forwarded
delta's `signature` and `nonce` (layout unchanged, F6-3):

```
nonce     := BE32(0x47494431 "GID1") || BE32(gid)                      # 8 bytes: the routing hint
signature := Ed25519(K, "configd/shard-delta/v1\0" || BE32(gid) || BE64(topologyEpoch)
                        || BE64(commitTimestampMillis) || BE64(fromVersion) || BE64(toVersion)
                        || BE64(epoch) || encodeBatch(mutations))
```

`topologyEpoch` is the epoch of the cursor the driver sent in `WATCH_CREATE` (the server refuses any other,
W3-5); `seq`, `commitTimestampMillis`, `fromVersion`, `toVersion`, the mutations and `epoch` are carried
unchanged. The hint is only a hint: the driver verifies with the `gid` it read, so a rewritten hint fails
verification. The domain prefix (ASCII, NUL-terminated, first byte `0x63`) cannot collide with a leader delta
payload (first byte `0x03`, the `BATCH` type) or with another domain. The serving node **MUST** verify the leader
signature (and `epoch > 0`) of each delta before re-signing it — otherwise it would launder whatever reached its
buffer — and **MAY** cache the deterministic re-signature per `(gid, seq, topologyEpoch)`. A delta it refuses to
re-sign breaks the verifiable chain at that position, so the watch cannot be served from its cursor: the serving
node **MUST** end the watch with `WATCH_CANCELED(GAP_UNRECOVERABLE)` (W6-4), never `SERVER_SHUTDOWN` (the cancel-ack,
§07 E3-3), and the driver re-bootstraps from a signed base (rule 10) rather than retrying the same cursor into the
same refusal. A serving node that cannot shard-bind at all refuses the watch at creation (`BAD_SUBSCRIBE`, W5-4a).

**W8-4b (the signed base — normative).** The base state of a `full_chain_verify` watch is a catch-up snapshot.
Under `signed_base` (bit3) the serving node appends to the trailer-less snapshot body (F7-2) a TLV trailer
holding tag **`0x0002`** with this 100-byte value:

```
[4 u32] gid  [8 u64] topologyEpoch  [8 u64] snapshotSeq  [8 u64] signingEpoch
[8 u64] commitTimestampMillis  [64] Ed25519 signature over
    "configd/base-attest/v1\0" || BE32(gid) || BE64(topologyEpoch) || BE64(snapshotSeq)
    || BE64(signingEpoch) || BE64(commitTimestampMillis) || SHA-256(body[0, trailerStart))
```

`trailerStart` is the offset just past the last entry. `signingEpoch` is the signing epoch of the delta that
produced `snapshotSeq` when the serving node still retains it, else `0` (never a value above the true one); so a
non-zero value is exact. `commitTimestampMillis` is the serving node's store timestamp of the snapshot (its
`ConfigSnapshot.timestamp`, wall-clock ms at which that store version was applied) — freshness information only,
never a cursor (W3-3), and not the leader's commit time of any one delta. The attestation is defined **only** for a match-all
(unfiltered) snapshot — always the case for `full_chain_verify` (W5-10 carve-out). The attestation rides **only**
the edge serializer path (`EdgeSnapshotCodec`), never the Raft/at-rest snapshot (whose format is unchanged).

**Trailer rules for a `full_chain_verify` base (normative).** A driver **MUST**, at `WATCH_SNAPSHOT_END`:

- require the **TLV** trailer form (F7-2 magic) — **no** trailer and the legacy **8-byte raw-epoch** form are
  terminal here, whatever they would mean elsewhere;
- require `payloadLen` to equal exactly the bytes that remain after it, and every TLV's `valueLen` to fit;
- require tag `0x0002` **exactly once**, with `valueLen == 100`; skip every other tag, including `0x0001`; an
  unsigned trailer TLV **MUST NOT** affect any state;
- require its `gid` = the substream's `gid`, its `topologyEpoch` = the sent cursor's, and its `snapshotSeq` = the
  body's `sequenceCounter` = the `WATCH_SNAPSHOT_BEGIN` and `_END` `snapshot_seq`, and verify the signature.

Any other trailer shape, or a missing or invalid attestation, is terminal (W8-4a rule 4).

**Base floors (normative).** A verified base is still not necessarily a *current* one: it proves the state
**authentic** (a key holder attested it for this shard and position), not **fresh** — freshness comes only from
signed progress (W8-4c). The cursor alone cannot catch a captured older base, because every re-bootstrap path (rule
9, a `GAP_UNRECOVERABLE` / `STALE_TOPOLOGY` the relay can forge since `WATCH_CANCELED` is unsigned, a broken
snapshot, a fresh watch) starts it at `0`. So:

- a base that is not newer than a live position (`snapshotSeq <= cursor[gid]`), with no re-bootstrap pending, is
  discarded. An older one would be a regression; one at exactly the live position tells the application nothing
  its verified chain did not, and since the attestation carries no nonce a relay could otherwise replay it at will
  to fill the delivery buffer with copies of the shard. It is not terminal, because an honest node's W6-3 catch-up
  of an idle shard can land exactly at the live position;
- otherwise the driver **MUST** require `snapshotSeq >= floor[gid]`, where `floor[gid] = max(cursor[gid], the
  pre-re-bootstrap position of W8-4a rule 10)`, **and** `signingEpoch >= max(epoch_hw[watch, gid],
  epoch_hw[client, gid])`, re-reading the client-wide value from the shared store (another watch in the process
  may have raised it). A `signingEpoch` of `0` ("not determined") is therefore accepted only while both high-waters
  are `0`; an honest serving node takes the epoch from its state machine, so it reports `0` only for a shard with
  no signed delta yet;
- a base that fails a floor is **not** applied and is **not** a verification failure, since a lagging serving node
  sends one honestly: the driver re-bootstraps on a new connection, keeping the floors (`UnavailableException` in
  the reference driver). A relay that keeps offering it never gets it applied. The reconnect budget does not end
  the watch, because these refusals never count toward giving up (W3-4a). The W8-4c staleness bound
  does: the shard is never caught up, so the watch ends with `StaleStreamException` within `maxStaleness`;
- only then set `cursor[gid] = snapshotSeq`, raise `epoch_hw[gid]` to `max(epoch_hw[gid], signingEpoch)`, clear the
  floor, filter the entries locally, and persist (cursor first).

Without bit3 the body is byte-identical to before
(no trailer), and a non-`full_chain_verify` driver decodes it exactly as before.

**W8-4c (signed progress — the only freshness claim in `full_chain_verify` mode, normative).** Signatures prove a
value genuine, not current: without a fresh signed statement a relay could feed a new watch recorded history
forever, and an idle shard would look exactly like a frozen stream. Following the TUF timestamp role and the
Certificate Transparency signed tree head, under `signed_progress` (bit5) the serving node sends, for **every**
covered shard and at a configurable interval (`configd.edge.signedProgressIntervalMs`, default 1000 ms — idle
shards included), a `WATCH_SNAPSHOT_CHUNK` with `index = 0x7FFFFFFF` (reserved; no transfer can reach it) whose
`bytes` are exactly 88 bytes:

```
[8 u64] latestSeq  [8 u64] signingEpoch  [8 u64] serverNowMillis  [64] Ed25519 signature over
    "configd/shard-progress/v1\0" || BE32(gid) || BE64(topologyEpoch) || BE64(latestSeq)
    || BE64(signingEpoch) || BE64(serverNowMillis) || BE64(clientNonce)
```

`gid` is the frame's; `clientNonce` is the frame's `watch_id`, which the driver chose at random. `latestSeq` is the
shard's **drained** cursor: every delta with `S <= latestSeq` was already put on the wire ahead of the statement
(the W5-7 no-silent-gap clamp); a shard mid catch-up is skipped until its snapshot is fully sent. `signingEpoch` is
the epoch of the delta at `latestSeq`, or `0` if not retained. `serverNowMillis` is the serving node's wall clock.

A driver **MUST**: verify the signature with its own nonce and topology epoch (a statement from any other watch
or connection never verifies); require `latestSeq` never to decrease and `serverNowMillis` to strictly increase
per shard on a connection (else terminal: a replay); anchor a from-now shard at `latestSeq` (W8-4a rule 5); count
the shard **fresh until `serverNowMillis + maxStaleness`** once its cursor has reached that statement's
`latestSeq` (each statement on its own: a cursor that reaches an older statement is fresh from it while a newer one
is still ahead; the reference driver holds up to 16 such statements per shard and gives up the oldest beyond that); and **fail closed** — end the watch with a distinct, application-visible error
(`StaleStreamException` in the reference driver; terminal, not retried) — as soon as any covered shard is past its
deadline, checking on every frame **and** on a timer so a silent stream is caught. "Covered" means the signed
coverage set (W8-4d), never the unsigned `WATCH_CREATED` list. Until the first verified coverage statement the
deadline is creation + `maxStaleness`; each shard of the signed set then gets the arrival of the statement that first
named it + `maxStaleness`, and no unsigned frame moves a deadline. `maxStaleness` is
configurable (reference default 30 s) and is measured on the client's wall clock against `serverNowMillis`, so it
**MUST** also cover the clock skew between the client and the serving node.

What this guarantees, exactly: an application never sees a shard's state presented as current more than
`maxStaleness` after the last moment the serving node signed that the client had everything up to `latestSeq`.
What it does not: it does not make the stream un-stoppable (a relay can always end it, visibly), and it says
nothing about commits the serving node itself has not yet applied (the node's own replication lag).

**W8-4d (signed coverage — which shards the watch covers, normative).** Staleness is judged per covered shard, so the
covered set must not be the relay's to choose: from an unsigned `WATCH_CREATED` list a keyless relay removes a shard
and drops its frames, every remaining shard stays fresh, and the removed shard's changes are withheld forever while
the watch looks healthy. A `full_chain_verify` watch covers every shard (it is match-all), but the driver does not
know the deployment's shard count, so a key holder states it. Under `signed_progress` (bit5) the serving node sends,
on every connection and immediately after `WATCH_CREATED` (before any other frame of the watch), exactly one
`WATCH_SNAPSHOT_CHUNK` with `gid = 0` and `index = 0x7FFFFFFE` (reserved; no transfer can reach it) whose `bytes` are:

```
[4 u32] gidCount  ( [4 u32] gid )*gidCount  [64] Ed25519 signature over
    "configd/watch-coverage/v1\0" || BE64(topologyEpoch) || BE32(gidCount) || BE32(gid)*gidCount
    || BE64(clientNonce)
```

The gids are strictly ascending as unsigned values (one encoding per set) and `gidCount >= 1`; `topologyEpoch` is the
epoch of the cursor the driver sent and `clientNonce` is the frame's `watch_id`, so a statement recorded on another
watch or connection never verifies. The serving node signs with the same key as signed progress and refuses the watch
(`BAD_SUBSCRIBE`) if it cannot sign. A driver **MUST**: require the statement to arrive while it awaits it (after
`WATCH_CREATED`, at most once per connection), with `gid = 0`, its own `watch_id`, the exact length its count implies
and a verifying signature; require the signed set to equal the `WATCH_CREATED` gids; require it to equal the set an
earlier connection of the same watch was signed to cover; require every cursor and floor component to name a shard
in it; and treat any failure as terminal (rule 4). Only then is the watch created (the reference driver completes
`awaitCreated`): it accepts data for the signed shards only, starts their freshness deadlines (W8-4c), and turns an
owed re-bootstrap into per-shard floors (rule 10). A withheld statement leaves the watch uncreated until the W8-4c
deadline ends it.

**Topology changes.** The statement binds the topology epoch, and the server refuses a cursor of any other epoch
(`STALE_TOPOLOGY`, W3-5), so a statement always describes the topology the driver asked about. Within one epoch the
covered set is a deployment constant, which is why a changed set between connections is terminal. A shard split or
merge is a new epoch, and its gids, positions and floors do not carry over from the old one: a driver must not apply
one epoch's floors or cursor to another epoch's shards. A driver follows a topology change like this:

- a `STALE_TOPOLOGY` refusal names the serving node's epoch (W5-9). It is unsigned, so it changes only the epoch the
  next `WATCH_CREATE` names, and only upward: an epoch at or below the one the watch holds is not followed;
- a `WATCH_CREATE` at an epoch other than the watch's sends the from-now vector with `with_initial_snapshot`,
  never a position of the old epoch;
- only when that connection's coverage statement verifies at the new epoch (a key holder signed it) does the watch
  move: it delivers an empty base for every shard it held in the old epoch (a position, a floor, or the old signed
  covered set) that the signed set does not include (W5-10a), drops the old epoch's cursor, floors and covered set,
  takes the signed set as its new covered set, and owes every shard of it a base with floor `0`. Until then the old
  epoch's positions stay as they were, so a forged refusal that sends the driver to an epoch no node serves costs a
  reconnect and never loses a floor;
- the signing-epoch high-waters (rule 7) are replay floors rather than positions and are kept. A serving tier that
  moves to a new topology epoch therefore **MUST** have every shard of the new epoch sign above the highest signing
  epoch any shard of the old epoch reached: a driver holds the new epoch's `gid` to the high-water it kept for the old
  epoch's `gid` and refuses every delta (rule 5) and base (W8-4b) signed below it, so the watch would never catch up
  on that shard;
- until the new coverage verifies, the cursor the driver reports and persists stays the old epoch's, so a resume from
  it is refused `STALE_TOPOLOGY` again and re-hydrates, rather than resuming from-now. From then on it is the new
  epoch's, with every shard that still owes its base at `0`, which a resume re-hydrates too (W3-4a); the empty bases
  of the dropped shards are delivered before it.

A watch is never silently narrowed to a subset of the new shards: the new set comes only from the signed statement.

**W8-5 (leader-served is out of scope for v1).** A **leader-served** watch (a session on the shard owner
thread, freshest, no extra hop) **MAY** be offered as a **v2** latency fast-path for latency-critical
watchers, with the explicit understanding that it **loads the consensus plane**. It is **out of scope for
§2 v1** (W10-4).

**W8-6 (transport).** The watch session **MUST** run over the streaming **mTLS edge session** (§3
[AU3-2](03-authentication.md#3-credential-presentation-on-the-wire)); the cert-DN identity is
**authoritative** and any self-asserted identity field (e.g. an `edgeId`) is **advisory** (§3
[AU3-2](03-authentication.md#3-credential-presentation-on-the-wire)). Backpressure and abuse control reuse
the existing `CURSOR_ACK` flow-control and `SlowConsumerGovernor` ladder
(HEALTHY→SLOW→CATCHUP→QUARANTINED→UNHEALTHY) and the existing `ErrorCode` taxonomy unchanged (plus W7-5a).

The reference server demotes a shard's drain (`DEMOTED_TO_CATCHUP`, then a catch-up) when what it has delivered runs
more than `ackLagDemoteSeqs` (default 8192) ahead of the connection's `CURSOR_ACK`. A commit that no watch on the
connection matches puts nothing on the wire: the drain moves past it, but it is neither delivered nor in flight, and
the watches learn the new position from their bookmarks. A catch-up moves what has been
delivered to the shard's position in one step, and no client can acknowledge it before it has received and applied
it, so until the client acknowledges a position at or past the catch-up's, only what was delivered after the catch-up
counts against that bound. A catch-up that stays unacknowledged for `catchUpAckDeadlineMs` (default 10 s), counted
from when its last frame was queued, is treated as lost: the drain demotes and sends it again. A base the server
sends a watch of its own (W8-6a) counts as such a catch-up, from when its last frame was queued. The reference drivers
acknowledge a base as soon as they have applied it. A client that stops reading is a consumer that does not keep up
whatever its shards are doing, so the reference server counts a stalled transport as distress too. It judges the
client by the bytes its transport writes to it, not by the frames that leave its outbound queue: the queue is bounded in
frames and a frame leaves it only once fully written, so a client reading a 1 MiB snapshot chunk over a slow link frees
no slot for many seconds while it reads without pause. The server sees those bytes only as the kernel takes them, and
a blocked socket write resumes only once a good share of the send buffer is free again, so a slow reader's progress
arrives in bursts that can be farther apart than a window (about 10 s at 80 KB/s over loopback). The rule is
therefore: once the transport, while refusing frames, has written nothing and accepted no frame for the slow-consumer
policy's `queueWarnWindowMs` (default 10 s) plus as long as it last kept refused frames waiting before it progressed,
but never more than one further window, that is one more distress demotion of the connection, and so is each further
window it stays so. A client that reads nothing is therefore quarantined at any shard count, on a watch connection or a
legacy SUBSCRIBE one, at most four windows after it stops; a client that keeps reading at a steady pace, with bursts
less than two windows apart, is counted at most once, for its first wait, before the server has seen how far apart its
bursts are, and is never quarantined for it. A client whose pauses keep growing is counted on every window of a pause
past two windows, so it is quarantined too.

**Backpressure and abuse control are per-CONNECTION in v1.** `CURSOR_ACK(seq)` is a **connection-level
scalar** (it carries **no** `watch_id`), and `SlowConsumerGovernor` acts **per connection / identity** — so
**all** multiplexed watches on one connection **share fate**: a single slow or greedy watch can demote
(`DEMOTED_TO_CATCHUP`) or quarantine (`QUARANTINED`) **every** sibling on that connection (head-of-line
blocking, inherent to one shared mTLS transport). A driver **MUST** tolerate a `DEMOTED_TO_CATCHUP` notice
(its session moved from streaming to snapshot catch-up) and a `QUARANTINED` close (re-bootstrap after
cooldown), and **MUST NOT** assume per-watch isolation of flow-control or fairness in v1. The mismatch — a
**scalar** `CURSOR_ACK` vs the per-watch cursor **vector** — is real and acknowledged; **per-watch
flow-control / fairness is a named v2 extension (W10-8)**.

**W8-6a (the single shared DRAIN — one connection per independently-resumed watch; a normative MUST, not a
footnote).** Beyond the shared *backpressure* fate (W8-6), the v1 fan-out connection has a **single shared
drain**: only the **first** authorized watch/subscription's resume cursor positions that drain; **every
subsequent watch created on the same connection is started TAIL-from-the-current-frontier and its requested
resume cursor is silently DISCARDED** (§06 F10-1b; `FanOutConnectionDriver`). **Consequence — a silent
data-loss footgun:** a driver that re-`CREATE`s N **independently-resumed** watches (each carrying its own
persisted cursor) on **one** reconnected connection resumes **only watch #1**; watches #2…N start at "now" and
**drop every event between their cursor and the live frontier**. Therefore a driver that needs **independent**
per-watch resume/backfill **MUST** open **one connection per independently-resumed watch**. Two clarifications
keep this tractable:

- a **single multi-shard watch** (one `watch_id`, one vector cursor spanning gids) **is** the drain-positioning
  watch and resumes correctly on **one** connection — the multi-shard fan-in (§4) happens **within** that one
  watch (the aggregating endpoint scatter-gathers; the driver UNION-merges the `(gid, S)`-tagged events, W4-2),
  so it is **not** the footgun;
- watches that share a single **live tail** with **no** independent backfill (all from-now, empty cursor) **MAY**
  share a connection — **except** a `full_chain_verify` watch, which never shares one (W8-4a rule 2);
- a base is not a resume, so a subsequent watch that sets `with_initial_snapshot` still gets one: its
  `WATCH_CREATED` names every covered shard that holds data `SNAPSHOT_FIRST` (a shard never written is `TAIL` at
  `0`, its empty base), and the serving node sends it a `WATCH_SNAPSHOT_*` substream of its own per such shard,
  filtered to its target. The node does not drain that shard while the base is on its way and takes it at or past
  the shard's drained position, so the watch then gets exactly the shard's commits past the base. The same holds
  when a shard's drain re-snapshots for the watch that positioned it (W6-3): every other watch covering the shard
  is sent a base of its own, since the drain jumps past the commits the re-snapshot folds in. A from-now watch that
  its driver re-bootstraps on its shared connection after `GAP_UNRECOVERABLE` or `STALE_TOPOLOGY` (W6-4 path (a))
  therefore gets the base W5-10a requires. So does every shared watch when its connection reconnects: a driver
  **MUST** re-create each watch it had already created on that connection with `with_initial_snapshot`, keeping its
  positions as floors (W3-4a), and **MUST NOT** re-create it from-now without one, which would silently skip every
  commit, a delete included, made while the connection was down. While a base is on its way the other watches on
  the connection wait for that shard too: the shared backpressure fate of W8-6.

A conforming driver **MUST NOT** silently place a second **cursored** (non-from-now) watch on a drain-positioned
connection; it either opens a fresh connection or **refuses the share loudly** (a clean error, never a silent
frontier-resume). **This is a REQUIRED negative conformance case:** the suite (§00 OV5-5) **MUST** assert that a
driver re-`CREATE`ing a second independently-cursored watch on an already-positioned connection either uses a
distinct connection or fails loudly — it **MUST NOT** silently resume that watch from the live frontier.

**W8-7 (metadata side-channel — acknowledged; not an INV-WATCH-READ violation).** The per-shard sequence
`S` exposed in `WATCH_CREATED.latest_seq` (W5-5), `WATCH_PROGRESS` (W5-7), and `WATCH_CANCELED.oldest`
(W5-9) reveals a shard's **write volume and timing** even to a watcher authorized for only a narrow key on
that shard. This is an inherent **metadata side-channel** of any cursor/revision model (etcd's revision is
identical) and is **NOT** an INV-WATCH-READ violation (W7-4) — it discloses **aggregate count/timing**,
never another key's identity or value. The RFC acknowledges it; a deployment that treats per-shard
write-volume as sensitive **MUST** isolate such tenants onto separate shards/edges.

---

## 9. Implementability over the built fan-out plane

This section grounds §2 in the **built** substrate so the future veneer assumes no machinery that does not
exist. §2 **MUST NOT** require anything in the "ADDS" column to be invented elsewhere; it is the §2 work
item.

**W9-1 (what EXISTS — reused unchanged).**

| Capability | Built mechanism (HEAD `3e651ba`) |
|---|---|
| Change stream unit | `CommitNotification{seq = S, commitTimestampMillis, delta}` (ADR-0034) |
| Cursor + replay boundary | `CommitNotificationSource.readSince(cursor) → Result.Ok(run) \| Result.Gap(oldestRetainedSeq)` |
| Hot buffer (drop-oldest, GAP-signalling) | `FanOutBuffer` — bounded ring, single-writer, lock-free readers, `lastEvictedSeq` watermark (ADR-0036) |
| Per-shard fan-out | one `FanOutBuffer` **per shard** on its owner thread (Seam G1) |
| Wire codec | `EdgeFrame` family + `EdgeFrameCodec` (`EDGE_WIRE_VERSION 0x01`, length-prefixed, CRC32C, golden-pinned) |
| Connection-level subscribe | `Subscribe{fullStore, prefixes, resumeCursor (scalar), failoverResumeCursor, edgeId}`; `effectiveResumeCursor()` |
| Resume-mode decision | `SubscribeOk{latestSeq, Mode∈{TAIL, SNAPSHOT_FIRST}}` |
| Chunked catch-up | `SnapshotBegin/Chunk/End` (backpressure-paced, cutover-after-END) |
| Freshness frontier | `StalenessTracker` (ADR-0039) |
| mTLS endpoint + admission | `FanOutServer` (cert-DN identity, `maxSessions`, bounded per-conn queue) |
| Backpressure / abuse | `SlowConsumerGovernor` ladder + 10-code `ErrorCode` taxonomy |

**W9-2 (what §2 ADDS — the veneer work item).**

| Addition | Where in §2 |
|---|---|
| Per-shard cursor **vector** on the wire (today `Subscribe.resumeCursor` is a **scalar**) | §3 (W3-5) |
| `watch_id` **multiplex** (many watches per connection; today one full-store stream per connection) | §2.2 (W2-8), §5 |
| Per-event **`(gid, S)` tagging** (today single-group; no `gid` on the wire) | §5.4 (W5-6) |
| Per-watch **prefix filter** at the edge (today the edge streams the full chain, ADR-0038) | §8 (W8-4) |
| The **`WATCH_*` frames** (`0x0A`..`0x12`) + `WATCH_SNAPSHOT_*` multiplex-tagged catch-up | §5 |
| The **`NOT_AUTHORIZED` (11)** 403-class error code | §7 (W7-5a) |
| The **`0x02`** wire-version bump | §1 (W1-2), §5.9 |
| The **`with_initial_snapshot`** request flag (watch-plus-current-state) | §5.2 (W5-4a) |
| **Per-watch terminal-close** state machine — `WATCH_CANCELED(GAP_UNRECOVERABLE \| NOT_AUTHORIZED)` per watch (built plane has only **connection-level** `ERROR_CLOSE`) | §5.7 (W5-9), §6 (W6-4) |
| **Bounded watch revocation** on an ACL policy-version change (composes with the Increment-5 monotonic ACL-snapshot version; session/edge-layer) | §7 (W7-7) |
| The **bookmark upper-bound clamp** (`WATCH_PROGRESS` ≤ verified+filtered frontier; reuses `StalenessTracker.recordFrontier`) | §5.5 (W5-7) |

Every ADDS row above is **delivered server-side** (the multiplex/filter veneer + the server-side multi-shard
aggregating coordinator, at N ≥ 1) on the `--edge-port` endpoint; a **conforming client driver** consuming
them now **ships** — a Java reference client (`configd-client` + `-edge`) plus a CI-wired `configd-conformance`
suite (W9-3, §11). Additional-language drivers remain buildable on demand from this RFC.

**W9-3 (multi-shard watches are v1-delivered by the aggregating endpoint; only the disjoint sharded-edge
topology is v2).** The built per-shard `FanOutBuffer` and the **server-side aggregating endpoint** (W4-5)
serve N > 1 multi-shard watches in **v1**: one `FanOutSessionCore` per covered shard behind **one**
connection, every frame `(gid, S)`-tagged, coalesced `WATCH_CREATED` / `WATCH_PROGRESS` vectors, and
per-shard demuxed resume (mixed TAIL / SNAPSHOT_FIRST). The v1 capability is this aggregating endpoint over
the node's N **local** buffers — every node hosts replicas of all N Raft groups, so the scatter-gather is
in-process and leadership-independent
(`configd-analysis.md` §4). What remains **v2** is
only the **disjoint sharded-edge topology** (edges serving shard subsets, the driver merging substreams
client-side, W4-5 bullet 2) — the **same** wire, only more transport connections. At N = 1 the aggregating
endpoint is a one-element cursor vector (a single shard even has a total order, so the cross-shard caveats
are dormant); **the wire and the drivers are vector-native from v1** (W1-1) so nothing breaks when the
cluster shards. The **legacy whole-store SUBSCRIBE** edge-hydration plane (W5-12; the connection-level
fan-out) is a **separate, unbuilt** lift and remains **primary-shard-only at N > 1**;
`-Dconfigd.edge.allowPartialShardView=true` now gates **that legacy plane only** (accepting its
primary-shard-only partial view), **not** watches — a legacy SUBSCRIBE at N > 1 without the opt-in is
refused per-connection (`BAD_SUBSCRIBE`), while a multi-shard WATCH is served regardless.

---

## 10. Forward-compatibility and composition with §1 and §3

**W10-1 (composition — the shared types and contracts).** §2 composes with §1 and §3 as follows; a driver
implements each **once** and reuses it:

- **The cursor vector is shared with §1.** The watch resume cursor (W3-5) and the §1 `list` continuation
  cursor (§1 [A4-4](01-paths-and-access.md#42-the-list-operation),
  [A9-1](01-paths-and-access.md#9-forward-compatibility-and-composition-with-the-watch-section)) are the
  **same** `(uint32 gid, uint64 S)[]` type; a driver **MUST** implement **one** cursor-vector type and use
  it for both — **vector even at N = 1** (W1-1).
- **The ordering contract is shared with §1.** §2's per-key/per-shard/never-cross-shard surface (W6-1) is
  **identical** to §1's subtree ordering (§1
  [A4-2](01-paths-and-access.md#41-a-subtree-scatters-subtree-ops-are-scatter-gather),
  [A9-2](01-paths-and-access.md#9-forward-compatibility-and-composition-with-the-watch-section)). A driver
  **MUST** present the same semantics for `list` and `watch`.
- **The authorization contract lives in §1; §2 restates and MUST NOT weaken it.** §7 ≡ §1
  [§6](01-paths-and-access.md#6-the-watch-authorization-contract-normative) (A6-1..A6-5), bound to the §2
  wire; the `full_chain_verify`/`FULL` root-scope gate (W7-3) is §1 A6-3.
- **Authentication is §3; §2 places it before authorization.** The watch order is authn (handshake) → authz
  (subscription) → stream (W8-2; §3 [AU8-2](03-authentication.md#8-composition-with-1-and-2)). §2 does
  **not** redefine the 401/403 *definitions* (§3 owns 401, §1 owns 403); it specifies how they surface as
  terminal frames (W7-5/W7-5a) and reconciles the `SUBSCRIBE`/`WATCH_CREATE` naming (W5-12).

**W10-2..W10-8 (named forward extensions — fail closed on the unrecognized).** The following are **named**
forward extensions; a driver **MUST** fail closed (not assume) any it has not negotiated (§1
[A9-4](01-paths-and-access.md#9-forward-compatibility-and-composition-with-the-watch-section), §3
[AU7-1](03-authentication.md#7-forward-compatibility)):

- **W10-2 — `prev_value` / pre-image** on `WATCH_EVENT` (etcd `prev_kv`; the `prev_value` flag, W5-4a).
- **W10-3 — single-commit fragmentation** for an oversized atomic shard-commit that cannot fit one
  `WATCH_EVENT` (etcd `fragment`, `prior-art.md` §1.5; W5-6).
- **W10-4 — leader-served fast-path** for latency-critical watchers (W8-5), accepting consensus-plane load.
- **W10-5 — signed-skip-evidence** (leader-signed per-range Merkle summaries) for
  **selective-suppression-proof filtered watches against an untrusted edge** without the full firehose
  (ADR-0038's named v2+ path; supersedes the W8-4 `full_chain_verify` cost).
- **W10-6 — a v2 `filtered-watch` mode** that returns the authorized subset of an over-broad target **with
  an explicit "narrowed" signal** (distinct from the W7-2 reject; §1
  [A9-4](01-paths-and-access.md#9-forward-compatibility-and-composition-with-the-watch-section)).
- **W10-7 — a long-poll / HTTP gateway** for HTTP-only clients (à la etcd's gRPC-gateway), **not** the
  canonical watch (W2-7).
- **W10-8 — per-watch flow-control / fairness** (a per-`watch_id` `CURSOR_ACK` / credit scheme) so a single
  watch no longer shares backpressure fate with its connection siblings (W8-6). v1 backpressure is
  **per-connection** (`CURSOR_ACK` is a connection-level scalar); this lifts it to per-watch.

A driver **MUST NOT** encode an assumption that ties it to any extension above; new server-emitted event
fields the driver does not recognize **MUST** be ignored, not rejected (forward-compat).

---

## 11. Summary of normative requirements (driver checklist)

- [ ] The resume cursor is a **per-shard vector** `(uint32 gid, uint64 S)[]` ordered by `gid`; **vector even
      at N = 1**; a scalar cursor or global-order assumption is **FORBIDDEN** (W1-1, W3-1, W3-5).
- [ ] One cursor-vector type, **shared** with §1's `list` cursor; support update-one, **component-wise
      max-merge**, serialize (W3-6, W10-1).
- [ ] Cursor `0`/omitted = **"from now per shard"**, not "replay all"; request existing state with the
      **`with_initial_snapshot`** flag (cursor `0` alone ⇒ TAIL/from-now) (W3-4, W5-4a, W5-5).
- [ ] Watches are **persistent, resumable, streaming, `watch_id`-multiplexed**; `watch_id` unique per
      connection, **never reused** (W2-5..W2-8).
- [ ] Targets are **KEY / PREFIX / FULL**; PREFIX/FULL **scatter across all shards**; never route/order by
      prefix (W2-2..W2-4).
- [ ] Merge multi-shard substreams as a **UNION**; present **per-key order only**; **advance idle cursors on
      `WATCH_PROGRESS` bookmarks** (W4-2..W4-4). A server's bookmark **never exceeds** the serving tier's
      verified+filtered frontier (no silent gap, W5-7).
- [ ] **Dedup**: drop a `WATCH_EVENT` iff `S ≤ cursor[gid]`; delivery is **at-least-once** (W6-1).
- [ ] Guarantees: per-key ✅, per-shard ✅, batch-atomic-per-shard-commit ✅; cross-shard/global order ❌,
      cross-shard atomicity ❌, linearizable ❌ (W6-1, W6-2).
- [ ] Too-old ⇒ **inline per-shard `WATCH_SNAPSHOT_*` resync** (others keep streaming); only
      `GAP_UNRECOVERABLE` forces a re-list + re-create (W6-3, W6-4).
- [ ] Failover: resume each component, **never regress**; shards fail over **independently** (W6-5). A base
      below a floor is refused and retried with backoff, never counted toward giving up (W3-4a).
- [ ] A watch is authorized **at subscription** as `READ ∧ WATCH` over the **whole** target, **before any
      data frame**; whole-subtree coverage with an **interior `DENY` ⇒ reject** (not filter); over-broad
      targets **rejected, not filtered**; `full_chain_verify`/`FULL` needs **root scope**; INV-WATCH-READ
      (W7-1..W7-4, W7-2a).
- [ ] Re-authorize/force-close a live watch within a **bounded latency** on an ACL policy-version change
      (revocation is not subscription-time-only) (W7-7).
- [ ] `403`-class `NOT_AUTHORIZED` `WATCH_CANCELED` with **zero preceding data frames** (incl. **zero
      `NOTIFY`** in `full_chain_verify` mode) on an unauthorized watch; `401`-class `AUTH_FAIL` at the
      connection; **mandatory negative test** (W7-5, W7-5a).
- [ ] **Edge-served, bounded-stale**; use the **strong-read** path for read-after-write, not the watch
      (W8-1); compute staleness from `commit_ts`/`server_now`, never as a cursor (W8-3).
- [ ] Trust modes: **trusted-edge filtered** (default) vs **`full_chain_verify`** (root-scope, client filters
      the signed chain) (W8-4); in `full_chain_verify`: own connection, bit3 + bit4, reject `WATCH_EVENT` and
      unattested snapshots, drop `S ≤ cursor[gid]` before verifying, require `fromVersion == cursor[gid]` and
      `toVersion == S`, advance only by signed positions, per-`gid` epoch high-water, persist cursor before
      epoch, keep the re-bootstrap floor and the owed re-bootstrap across every connection (W8-4a); verify the base
      attestation and the trailer rules (W8-4b); verify signed progress and fail closed past the maximum staleness
      (W8-4c); take the covered set only from the verified coverage statement, accept nothing before it, and refuse
      a second `WATCH_CREATED` (W8-4d, W5-5).
- [ ] **Deliver every base as a replacement** of the target's state in its shard, even an empty one (W5-10a).
- [ ] **Fail closed** on the `0x02` wire version you have not negotiated and on any unknown frame/extension
      (W1-3, W5-11, W10-2..W10-8).
