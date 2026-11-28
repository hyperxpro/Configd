# Heap Dump Security Policy

## Risk

All config values are stored as raw `byte[]` in memory within:
- `VersionedValue.value` (HAMT leaf nodes)
- `LogEntry.command` (Raft log entries containing serialized PUT commands)
- `ConfigSnapshot.data` (full HAMT tree)
- Snapshot transfer buffers

A JVM heap dump (triggered by OOM, `-XX:+HeapDumpOnOutOfMemoryError`, or `jcmd`) captures all config values in plaintext. Since Configd stores operational configuration that may include sensitive values, heap dumps must be treated as sensitive artifacts.

### The Vault custody secret

With `configd.raft.encryption.kms.provider=vault-transit`, the node's custody secret (from which every
keyring-wrapping key is derived) passes through the heap at provisioning and at every boot. Configd's own
handling keeps it out of `String`s and zeroes what it owns:

- The `transit/encrypt` request body is built as one exact-size `byte[]` and handed to the JDK as a wrap of
  that array (not `BodyPublishers.ofByteArray`, which copies into buffers of its own). It is zeroed, with
  the base64 it was built from, as soon as the exchange completes.
- The `transit/decrypt` response is read as bytes; `data.plaintext` is lifted from them by a byte-level
  JSON reader without becoming a `String`; the response, the lifted base64 and the decode buffer are zeroed
  before the call returns, on success and on every refusal. `RootKey` then owns the only live copy.
- Asserted by `VaultTransportAndSecretHygieneTest.everyBufferOfOursThatHeldTheCustodySecretIsZeroedAfterUse`.

**What Configd cannot wipe (JDK-internal residue).** Copies made inside the JDK HTTP client are outside
our reach, and a heap or core dump taken while they survive can contain the custody secret's base64:

- the client's socket read buffers, into which the decrypt response arrives and which `BodyHandlers`
  copies out of (heap `ByteBuffer`s, released for GC rather than zeroed);
- over `https://`, the `SSLEngine` application-data buffers holding the decrypted response and the
  request before encryption;
- the NIO temporary direct buffers a heap-buffer socket write goes through (native memory, so not in an
  `.hprof`, but present in a core dump).

These live until the GC reuses the memory. Measured on JDK 25 over loopback `http://`, after one provision
plus one unseal with every `RootKey` destroyed: **one** base64 copy of the custody secret remained in a
client-only heap dump (`live=false`, 16 MB heap). The controls above (no automatic heap dumps, `ulimit -c 0`,
swap off) are what cover it. A heap dump of a running Vault-custody node must be treated as holding the
custody secret.

## Mitigations

### Operational Controls (required)

1. **Restrict heap dump access:** Heap dump files must be stored in access-controlled directories. Only SRE personnel with production access may read heap dump files.

2. **Disable automatic heap dumps in production:** Do not use `-XX:+HeapDumpOnOutOfMemoryError` in production JVM flags unless actively debugging. Use `-XX:+ExitOnOutOfMemoryError` instead to fail fast without writing a dump.

3. **Secure `jcmd` access:** Restrict access to the `jcmd` tool and the JVM's diagnostic port. Container security policies should prevent arbitrary command execution.

4. **Encrypt heap dumps at rest:** If heap dumps are collected for diagnostics, encrypt them with a key managed by the security team. Delete dumps after analysis.

### Future Engineering Controls (planned)

1. **Envelope encryption for sensitive values:** Values marked as sensitive will be stored encrypted in the HAMT and Raft log, decrypted only at read time with a key held in a KMS or hardware security module.

2. **Secret value type:** A `SecretValue` wrapper that is redacted in `toString()`, debug output, and diagnostic tools.

3. **Off-heap storage:** For large values, consider Agrona direct buffers that are not captured in standard heap dumps.

## Non-Goals

Configd is not a secrets manager. Dedicated secrets management should use purpose-built systems (HashiCorp Vault, AWS Secrets Manager, etc.). This policy addresses incidental exposure of operational config that may contain sensitive data.
