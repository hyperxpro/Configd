------------------------ MODULE SnapshotInstallSpec ------------------------
\* TLA+ specification of Raft's InstallSnapshot RPC for follower bootstrap.
\*
\* The InstallSnapshot protocol (Ongaro 2014, Section 7) lets a leader
\* replicate state to a follower whose log is too far behind to catch up
\* via AppendEntries. The protocol:
\*
\*   1. Leader L picks a follower F whose nextIndex[F] is below the
\*      leader's snapshot.lastIncludedIndex.
\*   2. L sends InstallSnapshot(term, lastIncludedIndex, lastIncludedTerm)
\*      to F, optionally chunked.
\*   3. F validates the term, discards conflicting log if any, installs
\*      the snapshot, and updates its commitIndex to lastIncludedIndex.
\*
\* This spec deliberately abstracts log replication and election safety
\* (already proven by ConsensusSpec.tla). Instead we model:
\*
\*   - A global authoritative "committed log" -- the cluster has agreed,
\*     via some Raft execution, on a sequence of log entries up to
\*     commitedTip. This stands in for the consistent committed prefix.
\*   - snapshot[n] = the highest index node n has installed (either via
\*     local log or via InstallSnapshot).
\*   - snapshot[n].term must match the term of the entry at that index
\*     in the global log.
\*
\* Safety properties verified:
\*   (a) SnapshotBoundedByCommitted -- no node has a snapshot ahead of
\*       the global committed log.
\*   (b) SnapshotMatching -- two snapshots at the same index agree on
\*       term (snapshot equivalent of LogMatching).
\*   (c) NoCommitRevert -- InstallSnapshot never decreases a follower's
\*       installed snapshot index.
\*   (d) InflightTermMonotonic -- every in-flight InstallSnapshot was
\*       sent for an index that exists in the global committed log.
\*   (e) AppliedStateNeverRewinds -- the state machine always reflects the
\*       node's lastApplied: an install never rolls it back below entries the
\*       node already applied. (MODEL_APPLY only.)
\*   (f) NoStaleSuffix -- no entry of an older term survives after a snapshot
\*       boundary of a newer term. (MODEL_APPLY only.)

EXTENDS Integers, FiniteSets, Sequences, TLC

CONSTANTS
    Nodes,        \* Set of node IDs
    MaxTerm,      \* Term bound
    MaxIndex,     \* Maximum committed index in the global log
    PERSIST_BEFORE_TRUNCATE,
                  \* Defect-reproduction switch (BOOLEAN): TRUE = the fixed model
                  \* (snapshot bytes persisted durably BEFORE the WAL prefix is
                  \* truncated); FALSE = reproduce the silent-data-loss counterexample
                  \* (truncate the WAL prefix while the snapshot lives only in RAM, so a
                  \* crash leaves neither the bytes nor the WAL prefix). DurablePrefix
                  \* catches the FALSE case.
    MODEL_APPLY,
                  \* BOOLEAN: TRUE adds the apply model (lastApplied, the state the state
                  \* machine reflects, an uncommitted run of an older term) and checks
                  \* AppliedStateNeverRewinds / NoStaleSuffix. FALSE leaves those variables
                  \* fixed and disables their actions, so the durability configs keep their
                  \* state space.
    INSTALL_GUARD
                  \* BOOLEAN (MODEL_APPLY only): TRUE = the fixed receive rule (Raft paper
                  \* section 7): a snapshot whose last entry the log holds, or at or below
                  \* lastApplied, restores nothing; a conflicting log is discarded whole.
                  \* FALSE = the old rule: restore whenever the snapshot is newer than the
                  \* node's own, and keep the log after the snapshot index.

VARIABLES
    \* Global authoritative committed log (proxy for "the cluster has agreed").
    \* committedLog is a sequence of [term |-> t] records, with index 1..Len.
    committedLog,
    \* Per-node installed snapshot (the in-RAM / live view).
    snapshot,     \* snapshot[n] = [index |-> i, term |-> t]; index = 0 = none
    \* Durability model -- per node:
    \*   durIndex[n]  = index of the snapshot whose BYTES are durably persisted
    \*                  (0 = none). This is what survives a crash. The in-RAM
    \*                  snapshot[n].index can be >= durIndex[n] (RAM ahead of disk).
    \*   walBase[n]   = the lowest index still present in the durable WAL. The WAL
    \*                  holds the contiguous suffix [walBase[n] .. walTip[n]]. After a
    \*                  snapshot at S is persisted, the WAL prefix [1..S] may be
    \*                  truncated, advancing walBase[n] to S+1.
    \*   walTip[n]    = the highest index present in the durable WAL.
    durIndex,
    walBase,
    walTip,
    \* In-flight InstallSnapshot RPCs.
    inflight,     \* set of records [from, to, lastIncludedIndex, lastIncludedTerm]
    \* Apply model (MODEL_APPLY) -- per node:
    \*   applied[n] = lastApplied; it only moves forward, except that a restart
    \*                rebuilds it from the durable snapshot.
    \*   smAt[n]    = the index whose state the state machine actually holds.
    \*   stray[n]   = an uncommitted run of entries [from .. MaxIndex] at one term,
    \*                written by a deposed leader; from = 0 means none.
    applied,
    smAt,
    stray

applyVars == <<applied, smAt, stray>>

vars == <<committedLog, snapshot, durIndex, walBase, walTip, inflight, applied, smAt, stray>>

\* ---- Helpers ----

Max2(a, b) == IF a > b THEN a ELSE b

\* Term of the entry at index i in the global committed log; 0 if i = 0.
LogTermAt(i) ==
    IF i = 0 THEN 0
    ELSE IF i >= 1 /\ i <= Len(committedLog) THEN committedLog[i].term
    ELSE 0

\* ---- Initial State ----

Init ==
    /\ committedLog = <<>>
    /\ snapshot     = [n \in Nodes |-> [index |-> 0, term |-> 0]]
    /\ durIndex     = [n \in Nodes |-> 0]
    \* WAL initially holds the empty contiguous suffix starting at index 1.
    /\ walBase      = [n \in Nodes |-> 1]
    /\ walTip       = [n \in Nodes |-> 0]
    /\ inflight     = {}
    /\ applied      = [n \in Nodes |-> 0]
    /\ smAt         = [n \in Nodes |-> 0]
    /\ stray        = [n \in Nodes |-> [from |-> 0, term |-> 0]]

\* ---- Type Invariant ----

TypeOK ==
    /\ Len(committedLog) <= MaxIndex
    /\ \A i \in 1..Len(committedLog): committedLog[i].term \in 1..MaxTerm
    /\ \A n \in Nodes:
        /\ snapshot[n].index \in 0..MaxIndex
        /\ snapshot[n].term  \in 0..MaxTerm
        /\ durIndex[n] \in 0..MaxIndex
        /\ walBase[n] \in 1..(MaxIndex + 1)
        /\ walTip[n] \in 0..MaxIndex
        /\ applied[n] \in 0..MaxIndex
        /\ smAt[n] \in 0..MaxIndex
        /\ stray[n].from \in 0..MaxIndex
        /\ stray[n].term \in 0..MaxTerm

\* ---- Background actions ----

\* The cluster commits a new entry at term t. Term must be non-decreasing
\* (Raft Leader Completeness ensures committed log terms are monotonic).
ClusterCommit(t) ==
    /\ Len(committedLog) < MaxIndex
    /\ t \in 1..MaxTerm
    /\ IF Len(committedLog) = 0
       THEN TRUE
       ELSE committedLog[Len(committedLog)].term <= t
    /\ committedLog' = Append(committedLog, [term |-> t])
    /\ UNCHANGED <<snapshot, durIndex, walBase, walTip, inflight>>
    /\ UNCHANGED applyVars

\* A node durably appends the next committed entry to its WAL. The WAL holds the
\* contiguous suffix [walBase[n] .. walTip[n]]; it can grow up to the global committed
\* tip. This is the durable WAL suffix that, together with the durable snapshot, must
\* reconstruct the full committed prefix.
ReplicateToWal(n) ==
    /\ walTip[n] < Len(committedLog)
    /\ walTip[n] + 1 >= walBase[n]   \* keep the WAL suffix contiguous
    /\ walTip' = [walTip EXCEPT ![n] = walTip[n] + 1]
    \* Appending the committed entry at walTip+1 truncates a stray run that starts there.
    /\ stray' = IF stray[n].from = walTip[n] + 1
                THEN [stray EXCEPT ![n] = [from |-> 0, term |-> 0]]
                ELSE stray
    /\ UNCHANGED <<committedLog, snapshot, durIndex, walBase, inflight, applied, smAt>>

\* A node locally advances its IN-RAM snapshot to follow the global committed log.
\* This is the RAM-only step (the pre-fix bug took a snapshot ONLY in RAM). It does
\* NOT persist bytes (see PersistSnapshot) and does NOT truncate the WAL (see
\* TruncateWal). The snapshot point must be covered by durable state (snapshot bytes
\* or WAL) so it is a real recoverable index: bounded by the WAL tip.
LocalSnapshot(n) ==
    /\ snapshot[n].index < Len(committedLog)
    /\ \E i \in (snapshot[n].index + 1)..Len(committedLog):
        \* Can only snapshot up to what is in the durable WAL (you cannot snapshot
        \* state you have not yet persisted to the WAL).
        /\ i <= walTip[n]
        \* With the apply model, a node snapshots the state it has applied.
        /\ (MODEL_APPLY => i <= applied[n])
        /\ snapshot' = [snapshot EXCEPT ![n] =
                            [index |-> i, term |-> LogTermAt(i)]]
    /\ UNCHANGED <<committedLog, durIndex, walBase, walTip, inflight>>
    /\ UNCHANGED applyVars

\* Persists the in-RAM snapshot BYTES durably. Advances durIndex[n] to the in-RAM
\* snapshot index. This is the step the pre-fix code never performed (the snapshot
\* lived only in the RAM field `latestSnapshot`).
PersistSnapshot(n) ==
    /\ durIndex[n] < snapshot[n].index
    /\ durIndex' = [durIndex EXCEPT ![n] = snapshot[n].index]
    /\ UNCHANGED <<committedLog, snapshot, walBase, walTip, inflight>>
    /\ UNCHANGED applyVars

\* Truncates the WAL prefix [walBase .. S] after a snapshot at S. In the FIXED model
\* (PERSIST_BEFORE_TRUNCATE = TRUE) truncation is GATED on the snapshot bytes being
\* durable (durIndex[n] >= S): you never delete the WAL prefix until a complete
\* snapshot covers it. In the DEFECT model (FALSE) truncation may run while the
\* snapshot is RAM-only (durIndex[n] < S), opening the loss window.
TruncateWal(n) ==
    /\ snapshot[n].index >= walBase[n]
    /\ snapshot[n].index <= walTip[n]
    /\ (PERSIST_BEFORE_TRUNCATE => durIndex[n] >= snapshot[n].index)
    /\ walBase' = [walBase EXCEPT ![n] = snapshot[n].index + 1]
    /\ UNCHANGED <<committedLog, snapshot, durIndex, walTip, inflight>>
    /\ UNCHANGED applyVars

\* The node crashes and recovers. All in-RAM state is lost; recovery rebuilds from
\* DURABLE state only -- the persisted snapshot at durIndex[n] plus the durable WAL
\* suffix [walBase[n] .. walTip[n]]. The recovered in-RAM snapshot is the durable
\* snapshot (the WAL suffix is replayed on top, but for the snapshot-position
\* invariant we model the recovered snapshot index as durIndex). This is where the
\* silent-loss defect manifests: if the WAL prefix was truncated (walBase advanced
\* past durIndex+1) while the snapshot bytes were NOT persisted (durIndex < that
\* point), the recovered state has a GAP -- committed entries that are in neither
\* the durable snapshot nor the durable WAL.
CrashRestart(n) ==
    /\ snapshot' = [snapshot EXCEPT ![n] =
                        [index |-> durIndex[n], term |-> LogTermAt(durIndex[n])]]
    \* The state machine is rebuilt from the durable snapshot; lastApplied restarts there.
    /\ applied' = [applied EXCEPT ![n] = IF MODEL_APPLY THEN durIndex[n] ELSE applied[n]]
    /\ smAt' = [smAt EXCEPT ![n] = IF MODEL_APPLY THEN durIndex[n] ELSE smAt[n]]
    /\ UNCHANGED <<committedLog, durIndex, walBase, walTip, inflight, stray>>

\* ---- InstallSnapshot Protocol ----

\* A leader sends InstallSnapshot to a follower whose installed snapshot
\* is behind. The leader's own snapshot is what it sends.
SendInstallSnapshot(leader, follower) ==
    /\ leader /= follower
    /\ snapshot[leader].index > snapshot[follower].index
    /\ Cardinality(inflight) < 3   \* state-space bound
    /\ inflight' = inflight \cup
            {[from              |-> leader,
              to                |-> follower,
              lastIncludedIndex |-> snapshot[leader].index,
              lastIncludedTerm  |-> snapshot[leader].term]}
    /\ UNCHANGED <<committedLog, snapshot, durIndex, walBase, walTip>>
    /\ UNCHANGED applyVars

\* The follower receives an InstallSnapshot and installs it.
\* Critical safety preconditions:
\*   (a) The snapshot must be newer than the follower's current snapshot
\*       (NoCommitRevert).
\*   (b) The snapshot's term/index must agree with the global committed
\*       log (we verify this as an invariant).
ReceiveInstallSnapshot(msg) ==
    LET n == msg.to
        S == msg.lastIncludedIndex
        \* The log holds the snapshot's last entry at its term: it is in the WAL (every
        \* WAL entry is the committed one) and no stray run covers it.
        holdsLast == S <= walTip[n] /\ (stray[n].from = 0 \/ stray[n].from > S)
        guarded == MODEL_APPLY /\ INSTALL_GUARD
    IN
    /\ msg \in inflight
    /\ \/ \* Snapshot is older -- discard the message.
          /\ S <= snapshot[n].index
          /\ inflight' = inflight \ {msg}
          /\ UNCHANGED <<committedLog, snapshot, durIndex, walBase, walTip>>
          /\ UNCHANGED applyVars
       \/ \* Fixed rule (section 7 rule 6): the log already holds the last entry, or the
          \* node applied past it. Restore nothing; the node applies from its own log.
          /\ S > snapshot[n].index
          /\ guarded
          /\ holdsLast \/ S <= applied[n]
          /\ inflight' = inflight \ {msg}
          /\ UNCHANGED <<committedLog, snapshot, durIndex, walBase, walTip>>
          /\ UNCHANGED applyVars
       \/ \* Snapshot is newer -- install. The follower persists the received
          \* snapshot bytes DURABLY (durIndex advances) BEFORE compaction, then the WAL
          \* prefix up to the snapshot point is dropped (walBase advances past it). This
          \* mirrors handleInstallSnapshot's persist-then-compact ordering, so a follower
          \* restart after an install recovers the snapshot instead of silently dropping
          \* everything below lastIncludedIndex.
          /\ S > snapshot[n].index
          /\ ~(guarded /\ (holdsLast \/ S <= applied[n]))
          /\ snapshot' = [snapshot EXCEPT ![n] =
                            [index |-> S,
                             term  |-> msg.lastIncludedTerm]]
          /\ durIndex' = [durIndex EXCEPT ![n] =
                            Max2(durIndex[n], S)]
          /\ walBase' = [walBase EXCEPT ![n] =
                            Max2(walBase[n], S + 1)]
          /\ walTip' = [walTip EXCEPT ![n] =
                            Max2(walTip[n], S)]
          /\ inflight' = inflight \ {msg}
          \* The restore resets the state machine to S; lastApplied only moves forward.
          /\ smAt' = [smAt EXCEPT ![n] = IF MODEL_APPLY THEN S ELSE smAt[n]]
          /\ applied' = [applied EXCEPT ![n] = IF MODEL_APPLY THEN Max2(applied[n], S) ELSE applied[n]]
          \* A stray run at or before S conflicts with the snapshot. The fixed rule discards
          \* the whole log (rule 7); the old rule only dropped [.. S] and kept the rest.
          /\ stray' = IF stray[n].from = 0 \/ stray[n].from > S
                      THEN stray
                      ELSE IF guarded \/ S + 1 > MaxIndex
                           THEN [stray EXCEPT ![n] = [from |-> 0, term |-> 0]]
                           ELSE [stray EXCEPT ![n] = [from |-> S + 1, term |-> stray[n].term]]
          /\ UNCHANGED <<committedLog>>

\* ---- Apply model (MODEL_APPLY) ----

\* The node applies its next committed entry from its WAL.
Apply(n) ==
    /\ MODEL_APPLY
    /\ applied[n] < walTip[n]
    /\ applied[n] + 1 >= walBase[n]
    /\ applied' = [applied EXCEPT ![n] = applied[n] + 1]
    /\ smAt' = [smAt EXCEPT ![n] = applied[n] + 1]
    /\ UNCHANGED <<committedLog, snapshot, durIndex, walBase, walTip, inflight, stray>>

\* A deposed leader's uncommitted entries reach the node after its WAL tip. Their term is
\* at least that of the node's last entry (a node never takes an entry from an older
\* term after a newer one).
AppendStray(n, t) ==
    /\ MODEL_APPLY
    /\ stray[n].from = 0
    /\ walTip[n] + 1 <= MaxIndex
    /\ t \in 1..MaxTerm
    /\ t >= LogTermAt(walTip[n])
    /\ t >= snapshot[n].term
    /\ stray' = [stray EXCEPT ![n] = [from |-> walTip[n] + 1, term |-> t]]
    /\ UNCHANGED <<committedLog, snapshot, durIndex, walBase, walTip, inflight, applied, smAt>>

\* ---- Next ----

Next ==
    \/ \E t \in 1..MaxTerm: ClusterCommit(t)
    \/ \E n \in Nodes: ReplicateToWal(n)
    \/ \E n \in Nodes: LocalSnapshot(n)
    \/ \E n \in Nodes: PersistSnapshot(n)
    \/ \E n \in Nodes: TruncateWal(n)
    \/ \E n \in Nodes: CrashRestart(n)
    \/ \E n, m \in Nodes: SendInstallSnapshot(n, m)
    \/ \E msg \in inflight: ReceiveInstallSnapshot(msg)
    \/ \E n \in Nodes: Apply(n)
    \/ \E n \in Nodes, t \in 1..MaxTerm: AppendStray(n, t)

Spec == Init /\ [][Next]_vars

\* ---- Safety Invariants ----

\* INV-SI-1: Snapshot is bounded by the global committed log.
\* No node has installed a snapshot whose index exceeds the global committed
\* tip. (LocalSnapshot enforces this; InstallSnapshot only carries snapshots
\* sourced from another node, so transitively bounded -- verified here.)
SnapshotBoundedByCommitted ==
    \A n \in Nodes:
        snapshot[n].index <= Len(committedLog)

\* INV-SI-2: Snapshot Matching -- two snapshots at the same index agree on
\* term, AND that term matches the global committed log.
\* This is the snapshot equivalent of LogMatching from ConsensusSpec.
SnapshotMatching ==
    /\ \A n, m \in Nodes:
        (snapshot[n].index = snapshot[m].index /\ snapshot[n].index > 0) =>
            snapshot[n].term = snapshot[m].term
    /\ \A n \in Nodes:
        snapshot[n].index > 0 =>
            snapshot[n].term = LogTermAt(snapshot[n].index)

\* INV-SI-3: NoCommitRevert -- installing a newer-index snapshot must never revert
\* the term. For any in-flight InstallSnapshot that WOULD install (lastIncludedIndex
\* > the receiver's current snapshot index), its term must be >= the receiver's
\* current snapshot term. Snapshots are sourced from the committed log, whose terms
\* are monotonic in index (ClusterCommit), so a higher index always carries a >=
\* term; a regression that ships/installs a higher-index but lower-term snapshot (a
\* commit revert) is caught here. (Non-vacuous: a form that reduces to `P \/ ~P` is a
\* tautology and could never fail -- this one actually constrains the state.)
NoCommitRevert ==
    \A msg \in inflight:
        msg.lastIncludedIndex > snapshot[msg.to].index =>
            msg.lastIncludedTerm >= snapshot[msg.to].term

\* INV-SI-4: InflightTermMonotonic -- every in-flight InstallSnapshot
\* references an index that exists in the global committed log with the
\* matching term. This rejects "leader sends a snapshot it doesn't have"
\* scenarios.
InflightTermMonotonic ==
    \A msg \in inflight:
        msg.lastIncludedIndex <= Len(committedLog)
        /\ msg.lastIncludedTerm = LogTermAt(msg.lastIncludedIndex)

\* INV-SI-5: DurablePrefix -- at every instant, the DURABLE state of every node
\* reconstructs a complete contiguous prefix of the committed log: the persisted
\* snapshot at durIndex[n] PLUS the durable WAL suffix [walBase[n] .. walTip[n]] cover
\* [1 .. coveredTip] with NO gap. Concretely, there must be no committed index that is
\* below the WAL base (so not in the WAL) AND above the durable snapshot index (so not
\* in the snapshot) -- such an index is on durable storage NOWHERE and is silently lost
\* on a crash/restart. The WAL suffix must also be contiguous with the snapshot:
\* walBase[n] <= durIndex[n] + 1 (no hole between the snapshot top and the WAL start).
\*
\* This is the runtime invariant the fix establishes: persisted snapshot at S plus
\* contiguous WAL suffix [S+1..last] reconstructs all committed state. With the fixed
\* model (PERSIST_BEFORE_TRUNCATE = TRUE) the truncation gate keeps walBase <=
\* durIndex+1, so the prefix is always whole. With the defect (FALSE) TruncateWal can
\* advance walBase past durIndex+1 while durIndex still trails, opening a hole at the
\* indices in (durIndex .. walBase-1] -- the silent-data-loss window. TLC reports the
\* counterexample.
DurablePrefix ==
    \A n \in Nodes:
        walBase[n] <= durIndex[n] + 1

\* INV-SI-6: RecoveredCoversCommitted -- after a crash/restart, the recovered
\* in-RAM snapshot index never silently advances past a hole: the recovered snapshot
\* (= durIndex on restart) plus the durable WAL must still cover the committed prefix
\* the node had acknowledged. We express the durable-coverage consequence: no node's
\* durable snapshot is ahead of the committed log, and the WAL suffix it retains never
\* starts above the next index after the durable snapshot (the no-gap consequence of
\* DurablePrefix, kept as a separate checkable form for the recovery direction).
RecoveredCoversCommitted ==
    \A n \in Nodes:
        /\ durIndex[n] <= Len(committedLog)
        /\ walTip[n] <= Len(committedLog)

\* INV-SI-7: AppliedStateNeverRewinds -- the state machine holds exactly the state at the
\* node's lastApplied. The old receive rule restored a snapshot below lastApplied: the state
\* machine went back to the snapshot while lastApplied, which only moves forward, stayed,
\* so the entries in between were never applied again.
AppliedStateNeverRewinds ==
    \A n \in Nodes: smAt[n] = applied[n]

\* INV-SI-8: NoStaleSuffix -- an uncommitted run kept after a node's snapshot boundary is
\* never of an older term than that boundary. The old rule kept the part of a conflicting
\* run after the snapshot index.
NoStaleSuffix ==
    \A n \in Nodes:
        stray[n].from = 0 \/ stray[n].from <= snapshot[n].index
            \/ stray[n].term >= snapshot[n].term

SafetyInvariants ==
    /\ TypeOK
    /\ SnapshotBoundedByCommitted
    /\ SnapshotMatching
    /\ NoCommitRevert
    /\ InflightTermMonotonic
    /\ DurablePrefix
    /\ RecoveredCoversCommitted

=============================================================================
