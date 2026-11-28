# Frozen WAL fixtures, format v1 (Configd 1.0)

**These bytes must never be regenerated or edited.** They are the WAL that Configd 1.0 writes. The
at-rest formats are frozen permanently (`docs/architecture/frozen-format-v1.md`,
`docs/architecture/upgrade-capability.md` C0), so every future release must replay these files
unchanged. A format change never touches `v1/`. It adds a new version directory next to it, and the
`v1` replay test stays in place. The `wire-compat` CI job fails any change that modifies, renames or
deletes a file under a version directory.

Replayed by `configd-consensus-core/src/test/java/io/configd/raft/WalWireCompatTest.java`.

## Layout

One directory per at-rest posture, each holding the two files a shard's WAL consists of:

| Directory | Posture | Envelope `algId` |
| --- | --- | --- |
| `keyless/` | no at-rest key (authentication off) | 0 `NONE` |
| `hmac/` | term-versioned HMAC-SHA-256 integrity (encryption off) | 1 `HMAC_SHA256` |
| `gcm/` | AES-256-GCM encryption | 2 `AES256_GCM` |

- `raft-log.wal`: the `RWLF` container header, then one `[length:4][record][CRC32C:4]` frame per entry.
  Each record is an IntegrityEnvelope v3 over `[index:8][term:8][prevHash:32][command]` (keyed) or
  `[index:8][term:8][command]` (keyless).
- `raft-anchor`: the 1032-byte dual-slot `RANC` anchor.

## How they were generated

By `io.configd.raft.FrozenAtRestFixtures.main`, which drives the production `RaftLog` over a real
`FileStorage`. It was run once on JDK 25, in the commit that added this directory:

```sh
# from the repository root
./mvnw -pl configd-consensus-core test-compile dependency:build-classpath \
    -Dmdep.outputFile="$PWD/target/core-cp.txt" -Dmdep.includeScope=test
cd configd-consensus-core
java -cp "target/test-classes:target/classes:$(cat ../target/core-cp.txt)" io.configd.raft.FrozenAtRestFixtures \
    src/test/resources/wal-fixtures/v1 src/test/resources/snapshot-fixtures/v1
```

`main` refuses to write into a directory that already exists. A second run into a scratch directory
produced identical bytes.

Every input is fixed, and nothing reads a clock:

- **Shard:** `gid = 1`, stamped as every envelope's `scopeId`.
- **Keyring roots** (keyed postures): term `t`'s 32-byte root is `SHA-256("configd/fixture/v1/root/<t>")`.
  Writing starts on term 1 and rotates to term 2 after entry 3 (`SegmentKeyManager.rotateTo`).
- **Node key id** (the HKDF salt of the HMAC key): the UTF-8 bytes of
  `3f6c2a1e-7b4d-4e8a-9c05-1d2e3f405162`.
- **GCM segmentIds:** the k-th segment the writer opens (k = 0, 1, ...) has segmentId
  `SHA-256("configd/fixture/v1/segment/<k>")[0..16)`. They come through the existing package-private
  `SecureRandom` constructor of `SegmentKeyManager` (`FixtureKeyManagers`). Nonces are the production
  per-segment counter.
- **History:** vote for node 1 in term 1, then append entries 1-3. Rotate the key, vote for node 2 in
  term 2, then append entries 4-6. Each batch is one `appendAll` (one fsync, one anchor head write).

| Index | Term | Command (UTF-8) | Key term |
| --- | --- | --- | --- |
| 1 | 1 | empty (no-op) | 1 |
| 2 | 1 | `PUT cfg/alpha v-alpha-1` | 1 |
| 3 | 1 | `PUT cfg/beta v-beta-1` | 1 |
| 4 | 2 | empty (no-op) | 2 |
| 5 | 2 | `PUT cfg/alpha v-alpha-2` | 2 |
| 6 | 2 | `DEL cfg/beta` | 2 |

## The state replay must reach

Entries 1-6 exactly as above, with `lastIndex = 6`, `lastTerm = 2`, `currentTerm = 2`, `votedFor = 2`,
`lastDurableIndex = 6`, `anchorSeq = 5` and no snapshot. Replay leaves every file byte-identical.
The keyed postures are read through the production boot path, `SegmentKeyManager.overTerms` over both
roots with term 2 active. GCM is read with `requireEncrypted = true`.

## SHA-256 of each file

```
746b763f69bb865a29a66f8e95b4833d46ee9c7d8c947bb06f28ceccc357526c  keyless/raft-anchor
ff9bf4f9d151c3d1035f3e7b8985faf0369c9ae0f44b9e1d642ff85555f7bf00  keyless/raft-log.wal
cbfe6c1a7c6fa1cbe427b4854ae853b0347152cf9b99d31b4e5b8b0065a7c02a  hmac/raft-anchor
2a5a86392300d5d5462617765d6dcb057eb5097408f8329a1af13c9627a3bcda  hmac/raft-log.wal
ae990c351595ddc1524bcf00b17149cd5414cb94909ef0a178a6d491945d60b2  gcm/raft-anchor
dd0620b8568eabf546e98fb51c2670ca170eee19a218be8cf2e25490d0824fe2  gcm/raft-log.wal
```
