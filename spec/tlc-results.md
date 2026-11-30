# TLC Model Checking Results

All three specs run in CI (`.github/workflows/ci.yml`). Results below are from a live
run on Corretto 25 with `tla2tools.jar` v1.8.0.

## Summary

**Full run (`-workers 2`):**

| Spec | Constants | States | Distinct | Result | Wall |
|---|---|---|---|---|---|
| ConsensusSpec | Nodes=3, MaxTerm=2, MaxLogLen=3, Values={v1,v2}, ACK_ON_APPEND=FALSE | 9,735,403 | 2,285,001 | **No error** | 28m29s |
| ReadIndexSpec | Nodes=3, MaxTerm=2, MaxIndex=2 | 10,743,169 | 2,036,131 | **No error** | 4m25s |
| SnapshotInstallSpec | Nodes=3, MaxTerm=2, MaxIndex=2, PERSIST_BEFORE_TRUNCATE=TRUE | 18,112,899 | 1,797,096 | **No error** | 13m26s |
| SnapshotInstallSpec (apply model) | Nodes=2, MaxTerm=2, MaxIndex=3, MODEL_APPLY=TRUE, INSTALL_GUARD=TRUE | 7,121,916 | 759,045 | **No error** | 8m08s |

**Bound rationale:**
- **ConsensusSpec: MaxTerm 3 -> 2.** The `acked` variable (capped to one ack position),
  `ClientAck`, and `AckImpliesCommitted` multiply the reachable space against the
  term/reconfig product. At MaxTerm=3/MaxLogLen=3 the full run does not exhaust in 40 min
  (16.6M states / 4.19M distinct / depth 19, 1.2M queued, 0 violations in the explored
  prefix). At MaxTerm=2 it exhausts (2.285M distinct, No error, 28m29s). Election +
  re-election, joint reconfiguration, client writes, edge propagation, and the
  commit-confirmed ack cycle all stay reachable. The ack-before-commit defect is proven at
  full term dynamics separately by `ConsensusSpec-ackonappend.cfg`.
- **SnapshotInstallSpec: MaxIndex 4 -> 2.** The durability model (4 new per-node variables
  + always-enabled `CrashRestart`) is a fundamental state-space change; see the per-spec
  note below.
- **ReadIndexSpec** keeps its original bounds -- the `~HasServeableRead` liveness gate
  slightly reduces the safety space (2.036M vs 2.276M distinct without it), so no change
  was needed.

Two counterexample configs prove the corresponding invariants are non-vacuous -- see the
ConsensusSpec and SnapshotInstallSpec sections below.

## ConsensusSpec
- **Config:** `ConsensusSpec.cfg` -- Nodes={n1,n2,n3}, MaxTerm=2 (reduced from 3 -- see
  Summary), MaxLogLen=3, Values={v1,v2}, `ACK_ON_APPEND=FALSE`
- **Full result:** 9,735,403 states / 2,285,001 distinct / No error / 28m29s.
- **Invariants (live):** TypeOK, ElectionSafety, StateMachineSafety, LeaderCompleteness, LogMatching,
  VersionMonotonicity, ReconfigSafety, SingleServerInvariant, NoOpBeforeReconfig,
  AckImpliesCommitted -- **all PASS**.
- **Smoke (`gates/spec-smoke/`, MaxLogLen=2):** 122,184 distinct / No error / 43s (the `acked` variable
  enlarges the space; MaxLogLen cut 3->2 for the smoke bound -- see the cfg header).
- **AckImpliesCommitted non-vacuity (test-the-tester):** `spec/ConsensusSpec-ackonappend.cfg`
  (`ACK_ON_APPEND=TRUE`) makes TLC report **`AckImpliesCommitted is violated`** in ~1s -- a write acked on
  local append (pre-commit) is truncated on a leader change and lost. Capture:
  `docs/session-2/captures/spec-ack-on-append-counterexample.txt`.

## ReadIndexSpec
- **Config:** `ReadIndexSpec.cfg` -- Nodes={n1,n2,n3}, MaxTerm=2, MaxIndex=2
- **Invariants (live):** TypeOK, ElectionSafety, ReadIndexBoundedByMaxIndex, ReadFreshness,
  NoStaleLeaderServe -- **all PASS**.
- **Full result:** 10,743,169 states / 2,036,131 distinct / No error / 4m25s.
- **Liveness:** `LiveSpec == Init /\ [][Next]_vars /\ FairNext` (weak fairness on
  CompleteReadIndex / ApplyEntry / ReadHeartbeatAck) checks **`ReadEventuallyServed`** (a serveable read
  never starves) **GREEN** at smoke bounds (`gates/spec-smoke/ReadIndexSpec-liveness.cfg`, 24s).
  **Wrong-fairness vacuity proven:** the same property under the UNFAIR base `Spec`
  (`ReadIndexSpec-livenessvacuity.cfg`) is **VIOLATED** -- the green result is earned by the fairness, not
  vacuous. Capture: `docs/session-2/captures/spec-readindex-liveness-vacuity.txt`. This is the first
  liveness property model-checked in this repo.
- **Non-vacuity:** `ReadFreshness` and `NoStaleLeaderServe` are non-vacuous checks, not
  tautologies that could never fail: `ReadFreshness` asserts every served read's
  `readIdx <= appliedIndex[server]` (a read never reports ahead of the applied state);
  `NoStaleLeaderServe` asserts every served read's `term <= currentTerm[server]`. Both are
  proven non-vacuous by a seeded buggy-action counterexample and still model-check green.

## SnapshotInstallSpec
- **Config:** `SnapshotInstallSpec.cfg` -- Nodes={n1,n2,n3}, MaxTerm=2, MaxIndex=2 (reduced
  from MaxTerm=3/MaxIndex=4 for the durability model -- see the cfg header rationale),
  `PERSIST_BEFORE_TRUNCATE=TRUE`
- **Invariants (live):** TypeOK, SnapshotBoundedByCommitted, SnapshotMatching, NoCommitRevert,
  InflightTermMonotonic, DurablePrefix, RecoveredCoversCommitted -- **all PASS**.
- **Smoke (`gates/spec-smoke/`, MaxIndex=1):** 6,915 distinct / No error / 4s (durability model + always-
  enabled crash-restart enlarge the space; MaxIndex cut to 1 for the smoke bound -- the full
  commit -> WAL -> snapshot -> persist -> truncate -> crash cycle is still exercised).
- **Full result (MaxIndex=2):** 18,112,899 states / 1,797,096 distinct / No error / 13m26s.
  (At MaxIndex=4 the durability model is intractable; MaxIndex=2 exhausts and still
  exercises snapshot-of-snapshot + the full commit -> WAL -> snapshot -> persist -> truncate -> crash cycle + install.)
- **Apply model (`SnapshotInstallSpec-apply.cfg`, 2026-11-30):** `MODEL_APPLY=TRUE` adds each node's
  lastApplied (`applied`), the index its state machine holds (`smAt`), and an uncommitted run of an older term
  (`stray`), with the invariants `AppliedStateNeverRewinds` and `NoStaleSuffix`. Under the fixed receive rule
  (`INSTALL_GUARD=TRUE`, Raft paper section 7) every invariant holds: 7,121,916 states / 759,045 distinct / No
  error / 8m08s (`-workers 2`, load about 15). The other configs set `MODEL_APPLY=FALSE`, which leaves the new
  variables fixed; after the change the full config still gives 18,112,899 / 1,797,096 / No error (22m59s at load
  about 20) and the smoke config 6,915 distinct.
- **Apply-model non-vacuity (test-the-tester):** `spec/SnapshotInstallSpec-installbelowapplied.cfg`
  (`INSTALL_GUARD=FALSE`, the old rule: restore any newer snapshot, keep the log after its index) reports
  **`NoStaleSuffix is violated`** in 16s, a term-1 run kept after an installed term-2 snapshot. With
  `NoStaleSuffix` left out it reports **`AppliedStateNeverRewinds is violated`** in 25s: a node that applied
  index 2 installs a snapshot at 1, so its state machine holds 1 while lastApplied stays at 2.
- **DurablePrefix non-vacuity (test-the-tester):** `spec/SnapshotInstallSpec-truncatebeforepersist.cfg`
  (`PERSIST_BEFORE_TRUNCATE=FALSE`) makes TLC report **`DurablePrefix is violated`** in ~1s -- the WAL
  prefix is truncated while the snapshot is RAM-only, so a crash/restart leaves a committed index in
  neither the durable snapshot nor the durable WAL. Capture:
  `docs/session-2/captures/spec-truncate-before-persist-counterexample.txt`.
- **Non-vacuity:** `NoCommitRevert` is a non-vacuous check, not a `P \/ ~P` tautology: it
  asserts that an in-flight InstallSnapshot which would install (`lastIncludedIndex >
  snapshot[to].index`) must carry `lastIncludedTerm >= snapshot[to].term` (a higher-index
  snapshot never reverts the term). Proven non-vacuous by a seeded-bug counterexample and
  still green.

---

## Bugs Found and Fixed During Model Checking (ConsensusSpec)

TLC uncovered several spec bugs that were fixed before the final successful run.

> Note: `NoStaleOverwrite` (Bug 6 below) was subsequently removed from `ConsensusSpec` as
> redundant with `StateMachineSafety`; it is no longer in `ConsensusSpec.cfg`.

### Bug 1: Out-of-bounds tuple access in AppendEntry
- **Symptom:** `RuntimeException: Attempted to access index 0 of tuple <<>>`
- **Cause:** TLC evaluates both branches of `\/` even when the first is TRUE, causing `log[m][prevIdx]` to be evaluated when `prevIdx = 0`.
- **Fix:** Changed `(prevIdx = 0 \/ ...)` to `IF prevIdx = 0 THEN TRUE ELSE ...`.

### Bug 2: Missing log truncation in AppendEntry
- **Symptom:** LogMatching invariant violation.
- **Cause:** Overwriting a single entry via `EXCEPT` left stale suffix entries with inconsistent terms.
- **Fix:** `Append(SubSeq(log[m], 1, idx - 1), entry)` to truncate from the overwrite point.

### Bug 3: Missing follower step-down on AppendEntries
- **Symptom:** ElectionSafety violation (two leaders in same term after reconfig).
- **Cause:** Follower stepped down only when `currentTerm[n] > currentTerm[m]`, not on equal terms.
- **Fix:** Unconditionally set the receiver to "follower" upon accepting AppendEntries.

### Bug 4: Configuration not recomputed on log truncation
- **Symptom:** ReconfigSafety violation.
- **Cause:** Stale config persisted when a config entry was overwritten by a non-config entry.
- **Fix:** Added `EffectiveConfig(logSeq)` and recompute the follower's config after truncation.

### Bug 5: SingleServerInvariant too strict for inherited entries
- **Symptom:** SingleServerInvariant violation.
- **Cause:** Counted ALL uncommitted config entries, including those inherited from prior terms.
- **Fix:** Restricted the count to config entries in the leader's own current term.

### Bug 6: NoStaleOverwrite too strict
- **Symptom:** NoStaleOverwrite violation.
- **Cause:** Required committed entries identical across ALL nodes, even un-replicated ones.
- **Fix:** Compared only indices both nodes committed -- i.e. it collapsed into `StateMachineSafety`,
  so the invariant was later removed as redundant.

### Bug 7: Leader not counting itself in quorum
- **Improvement:** AdvanceCommitIndex now includes the leader in the quorum agreement set.

### Non-bug: Deadlock at model bounds
- At MaxTerm/MaxLogLen bounds no actions are enabled (expected). `CHECK_DEADLOCK FALSE` set.
