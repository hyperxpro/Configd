# Frozen state-machine snapshot fixtures, format v1 (Configd 1.0)

**These bytes must never be regenerated or edited.** They are the `ConfigStateMachine.snapshot()` body
that Configd 1.0 writes. It is the payload of every Raft snapshot blob and InstallSnapshot, and the bytes
`ops/scripts/restore-conformance-check.sh` hashes. The formats are frozen permanently
(`docs/architecture/frozen-format-v1.md` §2.9, `docs/architecture/upgrade-capability.md` C0), so every
future release must restore these files unchanged. A format change never touches `v1/`. It adds a new
version directory next to it, and the `wire-compat` CI job fails any change that modifies, renames or
deletes a file under a version directory.

Restored by `configd-config-store/src/test/java/io/configd/store/StateMachineSnapshotWireCompatTest.java`.

## Layout

`[sequence:8][entryCount:4]`, then per entry `[keyLen:4][key UTF-8][valueLen:4][value]`, then the
trailer `[0xC0FD7A11][trailerLen:4 = 8][signingEpoch:8]`. All integers are big-endian. Entries are
written in ascending order of their unsigned UTF-8 key bytes. The reader accepts any order.

| Directory | State machine | `signingEpoch` |
| --- | --- | --- |
| `unsigned/` | no delta signer | 0 |
| `signed/` | Ed25519 delta signer | 8 |

The signer's key pair is freshly random, but no key, signature or nonce reaches the snapshot. Only the
epoch count does, so the bytes are deterministic.

## How they were generated

By `io.configd.store.FrozenStateMachineSnapshotFixtures.main`, which applies a fixed history through
`CommandCodec` to the production `ConfigStateMachine`, with a fixed clock (2026-01-01T00:00:00Z, which
reaches no snapshot byte), and writes `snapshot()`. It was run once on JDK 25, in the commit that added
this directory:

```sh
# from the repository root
./mvnw -pl configd-config-store test-compile dependency:build-classpath \
    -Dmdep.outputFile="$PWD/target/store-cp.txt" -Dmdep.includeScope=test
cd configd-config-store
java --enable-preview -cp "target/test-classes:target/classes:$(cat ../target/store-cp.txt)" \
    io.configd.store.FrozenStateMachineSnapshotFixtures src/test/resources/state-machine-snapshot-fixtures/v1
```

`main` refuses to write into a directory that already exists. A second run in another JVM produced
identical bytes.

History, as Raft indices 1-8:

| Index | Term | Command |
| --- | --- | --- |
| 1 | 1 | PUT `cfg/alpha` = `v1` |
| 2 | 1 | PUT `Aa` = `collide-1` |
| 3 | 1 | PUT `BB` = `collide-2` (same `String.hashCode()` as `Aa`) |
| 4 | 1 | BATCH: PUT `_acl/roles/admin` = `format 1\nrole admin read,write,admin\n`, PUT `cfg/empty` = empty, PUT `cfg/binary` = `00 ff 7f 80 0a` |
| 5 | 2 | DELETE `cfg/alpha` |
| 6 | 2 | PUT `cfg/alpha` = `v2` |
| 7 | 2 | PUT `cfg/` U+1F600 = `emoji` |
| 8 | 2 | PUT `cfg/` U+FFFD = `replacement` (sorts before U+1F600 in UTF-8, after it in UTF-16) |

## The state restore must reach

Exactly the eight keys `Aa`, `BB`, `_acl/roles/admin`, `cfg/alpha` (= `v2`), `cfg/binary`, `cfg/empty`,
`cfg/` U+FFFD and `cfg/` U+1F600 with the values above, `sequenceCounter = 8`, and `signingEpoch` as in
the table. The restored node's `configd_state_machine_hash` must equal the SHA-256 of the file from byte
12 on, and its own `snapshot()` must reproduce the file exactly.

## SHA-256

```
29ba6ab65309751d567859df2461e5c0eadc77c84b58793a609570a43ff2e4e6  unsigned/snapshot.bin
6b972ee52e319fcd0121bc0111ec4678b958fb6a1b4b72832360a925c2537725  signed/snapshot.bin
```

The restore-conformance payload hashes (`tail -c +13 snapshot.bin | sha256sum`) are:

```
0cd04e084d2839e54760becfda90d33b65764745aa79fe727075516c6ccc60ad  unsigned
b61817fd3deff11454c6658a789d614b0b4c4cab6d5e4296899d92ca1bfca400  signed
```
