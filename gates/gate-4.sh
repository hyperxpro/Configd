#!/usr/bin/env bash
# gate-4.sh — cumulative machine-verifiable gate (durability, recovery & chaos)
#
# Cumulative with gates 1+2+3: a green gate-4 REQUIRES a green gate-3 (step a;
# gate-3 runs gate-2 which runs gate-1). Exits non-zero on ANY failure; no
# silent placeholders. A gate that is wired but never executed is the
# phantom-CI failure mode — every step asserts a real BUILD SUCCESS and that each named
# test class executed (gates/lib/assert-tests-ran.sh).
#
#
# Environment knobs (CI must not set the skips on the nightly full run):
#   GATE4_SKIP_GATE3=1    skip step (a) — reported LOUDLY (CI runs gate-3 as its
#                         own job; local iteration only)
#   GATE4_SKIP_NIGHTLY=1  skip step (f) — reported LOUDLY (the heavy integrated
#                         sweeps). Default-skipped on push/PR; CI runs it on the
#                         nightly schedule.
#   GATE3_* / GATE2_* / GATE1_*   forwarded to the underlying gates.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LOGDIR="${GATE4_LOG_DIR:-$(mktemp -d /tmp/gate4-XXXXXX)}"
mkdir -p "$LOGDIR"
export GATE4_LOG_DIR="$LOGDIR"

MVN="$ROOT/mvnw -B"
NOSPEC="-Dsurefire.failIfNoSpecifiedTests=false"
# shellcheck source-path=SCRIPTDIR source=lib/assert-tests-ran.sh
. "$ROOT/gates/lib/assert-tests-ran.sh"
ASSERT_TESTS_RAN_PREFIX="GATE-4   "

# Run a scoped test invocation, log it, assert a real BUILD SUCCESS, and assert every class in
# the selector executed: under $NOSPEC a class from another module just matches nothing.
# Usage: run_tests <label> <module> <comma-test-list> [extra mvn args...]
run_tests() { _run_tests assert_tests_ran "$@"; }
# For property-gated sweeps: a sweep whose guard property never reached the test JVM reports
# Skipped, which fails here instead of passing as a green no-op.
run_sweep() { _run_tests assert_tests_ran_unskipped "$@"; }

_run_tests() {
  local check="$1" label="$2" module="$3" tests="$4"; shift 4
  local log="$LOGDIR/$label.log" classes
  cd "$ROOT"
  classes="$(tests_in_selector "$tests")" || return 1
  # Inside `if`: under set -e a bare failing pipeline would exit before naming the failed step.
  # The diagnostic greps get `|| true` because set -e still applies in the branch bodies.
  if ! $MVN -pl "$module" test -Dtest="$tests" $NOSPEC "$@" >"$log" 2>&1; then
    grep -E "Tests run:|BUILD|\[ERROR\]" "$log" | tail -25 || true
    echo "GATE-4 $label: FAILED (see $log)"; return 1
  fi
  grep -E "Tests run|BUILD" "$log" | tail -4 || true
  grep -q "BUILD SUCCESS" "$log" || { echo "GATE-4 $label: FAILED, no BUILD SUCCESS (see $log)"; return 1; }
  # shellcheck disable=SC2086 # one word per class by construction
  "$check" "$log" $classes || { echo "GATE-4 $label: FAILED, a selected test did not execute (see $log)"; return 1; }
}

step_gate3() {
  if [ "${GATE4_SKIP_GATE3:-0}" = "1" ]; then
    echo "GATE-4 gate3: SKIPPED by GATE4_SKIP_GATE3=1 (LOUD: gates 1+2+3 NOT verified this run)"
    return 0
  fi
  if ! bash "$ROOT/gates/gate-3.sh" 2>&1 | tee "$LOGDIR/gate3.log" | tail -5; then
    echo "GATE-4 gate3: cumulative gate-3 FAILED (see $LOGDIR/gate3.log)"; return 1
  fi
  echo "GATE-4 gate3: OK (cumulative — gates 1+2+3 green)"
}

step_install() {
  cd "$ROOT"
  echo "GATE-4 install: building the reactor (-DskipTests) so the per-module test steps resolve..."
  # NB: do NOT use -q here — Maven's quiet mode suppresses the BUILD SUCCESS line,
  # so check the exit code directly (full output captured to the log for debugging).
  if ! $MVN -DskipTests install > "$LOGDIR/install.log" 2>&1; then
    echo "GATE-4 install: reactor build FAILED (see $LOGDIR/install.log)"
    grep -iE "ERROR|BUILD FAILURE|cannot find symbol" "$LOGDIR/install.log" | grep -v WARNING | tail -15
    return 1
  fi
  echo "GATE-4 install: OK"
}

step_liveness() {
  run_tests liveness configd-consensus-core "Rr103InflightWindowRecoveryTest"
  run_tests liveness-testkit configd-testkit "LivenessBoundedProgressSweepTest,Rr095StallSeedDiagnosisTest"
  echo "GATE-4 liveness: OK (RR-103 fix + bounded-progress sweep + RR-095 7-seed diagnosis)"
}

step_reconfig() {
  run_tests reconfig configd-consensus-core "ReconfigurationTest"
  echo "GATE-4 reconfig: OK (D§2 joint-consensus incl. split-brain prevention + mid-joint crash recovery)"
}

step_durability() {
  run_tests durability-consensus configd-consensus-core \
    "RaftLogCompactionTriggerTest,SnapshotCrashRecoveryTest"
  run_tests durability-common configd-common "FileStorageTest"
  run_tests durability-replication configd-replication-engine "MultiRaftDriverTest"
  run_tests durability-testkit configd-testkit "StorageEnospcConsensusReactionTest"
  run_tests durability-server configd-server \
    "ConfigdServerTest#rr005_raftLogCompactionTriggerIsWiredInTickLoop+serverStartsAndStopsCleanly+compactorReceivesSnapshotOnApply"
  echo "GATE-4 durability: OK (RR-005 compaction reachable+long-safe read; RR-003 durable-prefix+fsync-lie; ENOSPC)"
}

step_edgechaos() {
  run_tests edgechaos-fanout configd-distribution-service \
    "FanOutSessionCoreTest,GovernorBoundedIdentityMapChurnTest"
  run_tests edgechaos-edgenode configd-edge-node \
    "EdgeTransportMtlsTest#blackholedEndpointHandshakeTimesOutAndEdgeKeepsRetrying"
  echo "GATE-4 edgechaos: OK (A3 — ack-lag/wedged-transport/governor-churn/accept-then-blackhole)"
}

step_partition() {
  # Partition & WAN matrix (control plane), in-sim with continuous safety oracles +
  # recovery measurement: single-region isolation, leader isolation, asymmetric, partial,
  # gray-failure, clock-skew. The Porcupine full-history linearizability check over a fault
  # history is gate-2's linzgate (CI, Go); the edge fan-out partition is gate-3's E2E phase 3 +
  # EdgeReBootstrapOnDisconnectTest; the live iptables partition is gate-1's rr-002-blackhole-drill.sh.
  run_tests partition configd-testkit "PartitionMatrixTest"
  echo "GATE-4 partition: OK (C — §12 isolation/leader/asymmetric/partial/gray/clock-skew; safety + recovery)"
}

step_overload() {
  # Overload under chaos: control-plane write flood (OVERLOADED shed + bounded-plateau
  # queue + recovery) and the post-partition reconnect storm (a fleet of edges all DISCONNECTED
  # then healed at once — all recover to CURRENT, none terminal). Fan-out admission/queue bounds
  # are pinned by FanOutServerAdmissionBoundTest / DemotionNoticeBackpressureTest / the edge-chaos
  # legs above.
  run_tests overload configd-testkit "OverloadChaosTest"
  echo "GATE-4 overload: OK (D — write-flood backpressure + post-partition reconnect storm)"
}

step_nightly() {
  if [ "${GATE4_SKIP_NIGHTLY:-0}" = "1" ]; then
    echo "GATE-4 nightly: SKIPPED by GATE4_SKIP_NIGHTLY=1 (LOUD: heavy integrated sweeps NOT run this run)"
    return 0
  fi
  run_sweep nightly-edge configd-testkit "EdgeIntegratedNightlySweepTest" -Dconfigd.edge.nightly=true
  run_sweep nightly-rr095 configd-testkit "Rr095StallSeedsIntegratedRerunTest" -Dconfigd.rr095.rerun=true
  # Sustained mini-Jepsen (mixed-fault, long horizon) against the fully-fixed system.
  run_sweep nightly-jepsen configd-testkit "MiniJepsenSweepTest" \
    -Dconfigd.minijepsen.seeds=16 -Dconfigd.minijepsen.horizon=20000
  # 10k-seed control-plane adversarial safety sweep (5 nodes, 1,500 ticks per seed). The count is
  # explicit so a change to the test's default cannot shrink the nightly sweep. Cost: the CI
  # runner does the same per-seed work in under 10 ms, so ~2 min; a contended 2-vCPU box
  # measured 156 ms/seed, ~26 min, which still fits the job's nightly timeout.
  run_sweep nightly-adversarial configd-testkit "AdversarialSimTest#nightlyAdversarialSweep" \
    -Dconfigd.adversarial.nightly=true -Dconfigd.adversarial.sweepCount=10000
  echo "GATE-4 nightly: OK (integrated edge 10k sweep + RR-095 integrated rerun + mini-Jepsen + adversarial 10k sweep, 0 safety violations)"
}

main() {
  echo "=== GATE-4 (Session 4: durability, recovery & chaos) — logs in $LOGDIR ==="
  step_gate3
  step_install
  step_liveness
  step_reconfig
  step_durability
  step_edgechaos
  step_partition
  step_overload
  step_nightly
  echo "=== GATE-4: ALL STEPS GREEN ==="
}

main "$@"
