# Frozen snapshot fixtures, format v1 (Configd 1.0)

**These bytes must never be regenerated or edited.** They are a compacted shard as Configd 1.0 writes
it. The at-rest formats are frozen permanently (`docs/architecture/frozen-format-v1.md`,
`docs/architecture/upgrade-capability.md` C0), so every future release must restore these files
unchanged. A format change never touches `v1/`. It adds a new version directory next to it, and the
`v1` restore test stays in place. The `wire-compat` CI job fails any change that modifies, renames or
deletes a file under a version directory.

Restored by `configd-consensus-core/src/test/java/io/configd/raft/SnapshotWireCompatTest.java`.

## Layout

One directory per at-rest posture (`keyless/` algId 0, `hmac/` algId 1, `gcm/` algId 2), each holding
the three files a compacted shard consists of:

- `raft-log.snapshot.dat`: the snapshot blob, an IntegrityEnvelope v3 (`RSNP`) over
  `[lastIncludedIndex:8][lastIncludedTerm:8][dataLen:4][data][configLen:4][config]`.
- `raft-log.wal`: the WAL suffix after the snapshot, as compaction rewrote it.
- `raft-anchor`: the 1032-byte dual-slot `RANC` anchor binding the snapshot boundary and the durable head.

`data` and `config` are opaque at this layer. Their own formats belong to the state machine and the
config-change codec.

## How they were generated

By `io.configd.raft.FrozenAtRestFixtures.main`, in the same run that wrote `wal-fixtures/v1/`. The exact
command, the shard (`gid = 1`), the keyring roots, the node key id and the GCM segmentId scheme are in
`../../wal-fixtures/v1/README.md`. They are identical here.

History, through the production `RaftLog` in the order `RaftNode` uses:

1. Vote for node 1 in term 1, then append entries 1-3 (term 1) under key term 1.
2. Rotate the key to term 2, vote for node 2 in term 2, then append entries 4-5 (term 2).
3. `persistSnapshot` at index 4, term 2, then `compact(4, 2)`. The blob is durable before the WAL prefix
   is dropped, and the anchor's snapshot boundary is advanced last.
4. Append entries 6-7 (term 2).

| Index | Term | Command (UTF-8) |
| --- | --- | --- |
| 1 | 1 | empty (no-op) |
| 2 | 1 | `PUT cfg/alpha v-alpha-1` |
| 3 | 1 | `PUT cfg/beta v-beta-1` |
| 4 | 2 | empty (no-op) |
| 5 | 2 | `PUT cfg/alpha v-alpha-2` |
| 6 | 2 | `PUT cfg/gamma v-gamma-1` |
| 7 | 2 | `PUT cfg/alpha v-alpha-3` |

Snapshot: `lastIncludedIndex = 4`, `lastIncludedTerm = 2`, data = UTF-8
`state-machine@4 {cfg/alpha=v-alpha-1}`, config = UTF-8 `cluster-config@4 voters=[1,2,3]`.

## The state restore must reach

That snapshot exactly, `snapshotIndex = 4`, `snapshotTerm = 2`, the suffix entries 5-7 exactly as above,
`lastIndex = 7`, `lastTerm = 2`, `currentTerm = 2`, `votedFor = 2`, `lastDurableIndex = 7` and
`anchorSeq = 7`. Every keyed record and the blob carry key term 2 (compaction re-sealed entry 5 after the
rotation). Restore leaves every file byte-identical.

## SHA-256 of each file

```
dc7876f764a8bbe506f56a30f66d5954aab411b4fdbca46d4a46df0804b2fd88  keyless/raft-anchor
06c07b733f740e2184c6290f55899573843e36e829d0c268c29e3c7d3c483ff1  keyless/raft-log.snapshot.dat
775794b05a0d65d98f1cbad6934b133debf1f03eaf12a20767b2b23521818c1a  keyless/raft-log.wal
b0185f7889ad88e711148c6b8ec6ad89aebb8a2aaacdb198bb60cf029e34b67a  hmac/raft-anchor
569e5bc7b291690b527370f89a44e21c0569cef58830db90822d0485f9cc4400  hmac/raft-log.snapshot.dat
1ed86076e4bcc83ebd3c6085182d306e61e4b1fa1cb0436e39deb56c9d5b06b7  hmac/raft-log.wal
b3e7668367321d6e9c039911da4f3c46276db1e5e7a31bcf061102cd1451ebeb  gcm/raft-anchor
58ff24567a741afbba43c7e30a9ffe18ba291201aa73de40975d36012880a04e  gcm/raft-log.snapshot.dat
a4da6d97abe97e238c03e6e75f9c531af4fcdba50bb5ac3fb84976ca21aef5ef  gcm/raft-log.wal
```
