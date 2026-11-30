# ADR-0028: Snapshot On-Disk / On-Wire Format

## Status
Accepted

> **Where the current bytes live.** This ADR records the *decision* for the durable snapshot body
> (`ConfigStateMachine.snapshot()`: the Raft InstallSnapshot payload and the on-disk snapshot data) and
> its magic-and-length trailer. The frozen byte layout is
> [`frozen-format-v1.md`](../architecture/frozen-format-v1.md) §2.9. The edge snapshot body that a driver
> receives in `SNAPSHOT_CHUNK` frames is a related but separate serializer, described in
> [`rfc/driver-protocol/06-wire-framing.md`](../rfc/driver-protocol/06-wire-framing.md) §7 (F7-2). Where a
> document and the code disagree, the code wins.

## Context

`ConfigStateMachine.snapshot()` / `restoreSnapshot()` produce and
consume the byte sequence transferred during Raft `InstallSnapshot`
RPCs and persisted on followers as the recovery base. Three things
motivated writing this ADR:

1. Three runbooks (`ops/runbooks/snapshot-install.md`,
   `ops/runbooks/restore-from-snapshot.md`, plus the conformance
   template) cited `adr-0009-snapshot-format.md`. That file does not
   exist - `adr-0009-...` is the JDK runtime ADR (superseded by
   ADR-0022). The snapshot format itself had no ADR.
2. A trailing `signingEpoch` long was added to keep the monotonic
   Ed25519 epoch alive across `InstallSnapshot`.
3. The `remaining() >= 8` probe originally used to detect that trailer
   is non-extensible: any second trailer field would silently corrupt
   N-1 readers.

This ADR documents the format that addresses all three.

## Decision

The snapshot byte sequence is:

```
  [8-byte sequence counter]                  (long, big-endian)
  [4-byte entry count]                       (int, big-endian)
  for each entry:
    [4-byte key length][key bytes (UTF-8)]
    [4-byte value length][value bytes]
  [trailer: magic, length, payload]
```

The trailer starts with a magic, so a reader can tell it from entry bytes, and carries a length, so it
can grow without breaking older readers:

```
  [4-byte magic   = 0xC0FD7A11]
  [4-byte length  = number of payload bytes that follow, 0 to 65,536]
  [8-byte signing epoch, big-endian long]      (present when length >= 8; always written)
  [length - 8 bytes reserved for later fields]
```

The payload is untagged. Its first 8 bytes are the signing epoch. A reader takes them and skips the rest of
the `length` bytes without interpreting them, so a later release can append a field there and a reader that
predates it still loads the snapshot. `snapshot()` always writes `length = 8`. A reader refuses a trailer
whose magic is missing, whose length is negative or above 65,536, or whose length runs past the buffer.
The 65,536 cap also bounds what a later field can add: a trailer longer than that is refused by every reader
that predates it.

The edge snapshot body that drivers receive ([RFC 06](../rfc/driver-protocol/06-wire-framing.md) F7-2) uses
the same magic with tagged records instead. It is a separate serializer (`EdgeSnapshotCodec`); the durable
snapshot never carries tagged records.

### Earlier forms

Two earlier trailer forms existed before the frozen v1 format: no trailer at all, and a bare 8-byte epoch
with no magic. The frozen v1 reader refuses both
([`frozen-format-v1.md`](../architecture/frozen-format-v1.md) §2.9), because a snapshot must identify its
trailer rather than be parsed by guessing from how many bytes remain. The regression tests
`snapshotTrailerLegacyEmptyRejected`, `snapshotTrailerRaw8Rejected` and
`snapshotTrailerUnknownTailTolerated` in
`configd-config-store/src/test/java/io/configd/store/ConfigStateMachineTest.java` pin the three behaviours.

### Determinism / signing contract

Entries are serialized in ascending order of their unsigned UTF-8 key
bytes (`SnapshotEntries`), so the bytes are a function of the logical
map contents alone. `HamtMap.forEach` order is not: keys whose
`String.hashCode()` collide iterate in insertion order, so two nodes
with the same state could otherwise write, and hash, different bytes.
The reader accepts entries in any order. Keys are
length-prefixed with `int` (not `short`); a 2-byte short would silently
truncate keys longer than 65535 bytes.

Snapshot bytes are not themselves Ed25519-signed (the signature lives
on the per-delta `ConfigDelta` payload via `ConfigSigner`, see
ADR-0027 sign-or-fail-close). The trailer carries the
`signingEpoch` so a follower restored via `InstallSnapshot` resumes
strictly-monotonic epoch issuance and an offline edge cannot replay
pre-snapshot deltas under a re-issued low epoch.

### Bounds

To bound allocation under adversarial or corrupted input,
`restoreSnapshot()` rejects:

- `entryCount < 0` or `> MAX_SNAPSHOT_ENTRIES` (1e8)
- `keyLen < 0` or `> MAX_SNAPSHOT_KEY_LEN` (1 MiB)
- `valueLen < 0` or `> MAX_SNAPSHOT_VALUE_LEN` (1 MiB, matches
  `CommandCodec.MAX_VALUE_SIZE`)
- a trailer length that is negative, above 65,536, or runs past the buffer end

A rejected snapshot increments
`configd_snapshot_install_failed_total` (via `StateMachineMetrics`).

### Chunking

A large snapshot streams to a lagging follower as ordered chunks rather
than one `InstallSnapshot` RPC payload - see
[`adr-0029-wire-format-v1.md`](adr-0029-wire-format-v1.md) and
`RaftNode.MAX_SNAPSHOT_CHUNK_BYTES`. Chunking is a transport-level
concern: this trailer format is unaffected, since it rides at the end
of the last chunk and is decoded once, after the follower reassembles
the full byte sequence.

### CRC

A trailer CRC is **deferred**. The frame carrying the snapshot
(`configd-transport/FrameCodec`) already CRC-protects the wire bytes.
A separate snapshot-level CRC would be redundant for in-flight
corruption and would not catch the at-rest corruption case (the
signing trailer + the legacy `signingEpoch` already detect torn
trailers - a corrupted magic decodes as "no trailer"). If the on-disk
snapshot store ever moves out of an integrity-checking filesystem, a
CRC field will be appended to the trailer payload, after the signing
epoch, under this ADR's evolution rule.

## Influenced by

- The need for signing-epoch durability across InstallSnapshot.
- The realization that a non-extensible 8-byte probe corrupts future
  readers once a second trailer field is added.
- Key-length and envelope bound checks against adversarial input.
- Etcd's snapshot v3 format - TLV-with-magic is the standard
  forward-compat pattern.

## Reasoning

The magic-and-length envelope is the smallest change that lets us add
fields (CRC, chunk index, format version, signing-key fingerprint)
without breaking N-1 readers, as long as the trailer stays within the
65,536-byte cap those readers enforce. The two earlier forms were
refused when the format was frozen, so that no reader guesses a
trailer from its length.

## Rejected alternatives

- **Bump a leading format-version byte.** Forces every reader to
  branch up-front; once chunking enters the picture, the version-byte
  approach conflates wire and content versioning. TLV is more local.
- **Sign the entire snapshot bytes with Ed25519.** Doubles the
  signing-key surface (state-machine snapshot vs per-delta) without
  adding integrity over the per-delta path. Deferred until an at-rest
  threat model demands it.
- **Move to Protobuf / FlatBuffers.** Pulls in a build-time codegen
  dependency, conflicts with the "zero external deps" choice
  documented in the inventory.

## Consequences

- **Positive:** Format is forward-compatible. Small new fields (CRC,
  chunking metadata, signing-key fingerprint) can be appended to the
  trailer payload without a wire-version bump.
- **Negative:** A field whose size grows with the store, such as a
  per-key version for every entry, does not fit: past the 65,536-byte
  cap a reader that predates it refuses the snapshot. Such data needs a
  new snapshot format version, gated as the upgrade contract requires
  (`docs/architecture/upgrade-capability.md` C6, OQ-1).
- **Risks and mitigations:** A bug in trailer parsing could silently
  drop `signingEpoch` and reopen the window where a stale edge replays
  pre-snapshot deltas under a re-issued low epoch. Mitigated by the
  three regression tests above and by
  `configd_snapshot_install_failed_total` emission on any structural
  reject.

## Verification

- **Testable via:** `configd-config-store/src/test/java/io/configd/store/ConfigStateMachineTest.java`
  - specifically `snapshotTrailerLegacyEmptyRejected`, `snapshotTrailerRaw8Rejected`,
  `snapshotTrailerUnknownTailTolerated`. The
  `configd-consensus-core/src/test/java/io/configd/raft/SnapshotInstallSpecReplayerTest.java`
  cross-checks against the TLA+ `SnapshotInstallSpec` traces.
- **Invalidated by:** any new field landing in the snapshot body
  outside the trailer payload, or any reader that probes
  `buf.remaining() >= N` for a hard-coded N instead of checking the
  magic prefix.
- **Operator check:** after an `InstallSnapshot` round-trip, confirm
  the new leader's first signed delta carries an epoch strictly
  greater than the highest pre-snapshot epoch the edge has stored.
  See `ops/runbooks/snapshot-install.md`.
