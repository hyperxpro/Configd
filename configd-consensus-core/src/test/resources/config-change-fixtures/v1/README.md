# Frozen config-change fixtures, format v1 (Configd 1.0)

**These bytes must never be regenerated or edited.** They are the `RCFG` cluster-configuration encoding
that Configd 1.0 writes. It is replicated and persisted as a WAL membership-change command, and every
snapshot carries it as its cluster config. The formats are frozen permanently
(`docs/architecture/upgrade-capability.md` C0), so every future release must decode these files
unchanged. A format change never touches `v1/`. It adds a new version directory next to it, and the
`wire-compat` CI job fails any change that modifies, renames or deletes a file under a version directory.

Decoded by `configd-consensus-core/src/test/java/io/configd/raft/ConfigChangeWireCompatTest.java`.

## Layout

`[RCFG:4][isJoint:1][oldCount:4][oldVoterId:4 x oldCount]`, then `[newCount:4][newVoterId:4 x newCount]`
when `isJoint = 1`. All integers are big-endian. Voter ids are written in ascending order. The decoder
builds a set, so it accepts any order.

| File | Configuration |
| --- | --- |
| `simple.bin` | simple, voters `{1, 2, 3}` |
| `joint.bin` | joint, `C_old = {1, 2, 3}`, `C_new = {3, 4, 5}` |

## How they were generated

By `io.configd.raft.FrozenConfigChangeFixtures.main`, which calls the production
`RaftNode.serializeConfigChange`. It was run once on JDK 25, in the commit that added this directory:

```sh
# from the repository root
./mvnw -pl configd-consensus-core test-compile dependency:build-classpath \
    -Dmdep.outputFile="$PWD/target/core-cp.txt" -Dmdep.includeScope=test
cd configd-consensus-core
java --enable-preview -cp "target/test-classes:target/classes:$(cat ../target/core-cp.txt)" \
    io.configd.raft.FrozenConfigChangeFixtures src/test/resources/config-change-fixtures/v1
```

`main` refuses to write into a directory that already exists. A second run in another JVM produced
identical bytes.

## SHA-256 of each file

```
5f85105a4585762b0f2be8eb7f9be18b30bc121eac40aa3daa69d72f4001a5fb  simple.bin
4a20a60a27811bd84c91fafde47d880370a4bf7227cbb4cb42a3842a14a64fba  joint.bin
```
