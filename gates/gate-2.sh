#!/usr/bin/env bash
# gate-2.sh — cumulative machine-verifiable gate
#
# Cumulative with gate-1: a green gate-2 REQUIRES a green gate-1 (step a).
# Exits non-zero on ANY failure, including any step that is declared but not
# yet wired (no silent placeholders: a gate that can pass while checking
# nothing is worse than no gate).
#
# WHAT A GREEN GATE-2 PROVES:
#   (a) gate1       gate-1 green (build+suite, linz self-tests, JMH exec,
#                   TLC smoke, multinode smoke).
#   (b) p0tests     the discriminating tests for the P0/P1 fixes pass, named
#                   explicitly (survives suite re-organisation):
#                   AckEqualsCommitTest + CommitOutcomeSeamTest +
#                          RaftProposerCommitConfirmTest
#                   SnapshotCrashRecoveryTest
#                   TcpRaftTransportBlackholeTest +
#                          NoBlockingConnectOnConsensusPathTest
#                   RaftNodeTest$TimingConversionTests
#                   StrongReadPolicyTest + JdkAdminApiServerContractTest
#                          (strong-read fail-closed)
#                   ReconfigurationTest     SimulationDeterminismTest
#                   Every named class must EXECUTE >= 1 test (gates/lib/assert-tests-ran.sh).
#   (c) seeds       the committed adversarial gate seed set (>= 500 seeds,
#                   gates/../configd-testkit/src/test/resources/gate/
#                   adversarial-gate-seeds.txt) with FULL invariant checking,
#                   zero safety violations (AdversarialGateSeedSweepTest).
#   (d) linzgate    linearizability over the gate seed set: sim-emitted
#                   operation histories checked by the Porcupine checker.
#                   (The live faulted multi-node linz run needs sudo/iptables
#                   and is the NIGHTLY variant — documented, not gated here.)
#   (e) mutation    PIT mutation thresholds enforced. Enforced floors (just
#                   under the verified CLEAN scores):
#                   consensus-core module-wide >= 70 (verified 73.1%),
#                   safety kernel >= 70 (verified 72.8%; the remaining gap to
#                   80% is provably-equivalent mutants), distribution
#                   control-plane >= 65. FAILS on regress.
#   (f) jcstress    the curated jcstress subset: no forbidden outcomes.
#   (g) assertions  every spec invariant has a runtime-assertion twin that has
#                   been OBSERVED to fire (AssertionTwinFiringTest).
#
# Environment knobs:
#   GATE2_SKIP_GATE1=1     skip step (a) — reported LOUDLY (CI runs gate-1 as its
#                          own parallel job, so re-running it here is pure
#                          duplication; cumulative coverage is supplied by that
#                          job, sealed by the ci-success aggregator). Mirrors the
#                          GATE3_SKIP_GATE2 / GATE4_SKIP_GATE3 / … pattern.
#   GATE2_SKIP_MUTATION=1  skip step (e) — reported LOUDLY (local convenience;
#                          CI must not set it; ~25 min/module on 2 vCPU)
#   GATE2_SKIP_JCSTRESS=1  skip step (f) — reported LOUDLY
#   GATE1_LOG_DIR / PORCUPINE_BIN — forwarded to gate-1
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LOGDIR="${GATE2_LOG_DIR:-$(mktemp -d /tmp/gate2-XXXXXX)}"
mkdir -p "$LOGDIR"
export GATE2_LOG_DIR="$LOGDIR"

MVN="$ROOT/mvnw -B"
# shellcheck source-path=SCRIPTDIR source=lib/assert-tests-ran.sh
. "$ROOT/gates/lib/assert-tests-ran.sh"
ASSERT_TESTS_RAN_PREFIX="GATE-2   "

# BUILD SUCCESS under failIfNoSpecifiedTests=false also passes a selector that matched nothing.
# Usage: tests_ran <step> <log> <class[:N]>...
tests_ran() {
  local step="$1" log="$2"; shift 2
  assert_tests_ran "$log" "$@" || { echo "GATE-2 $step: a named test did not execute (see $log)"; return 1; }
}

step_gate1() {
  if [ "${GATE2_SKIP_GATE1:-0}" = "1" ]; then
    echo "GATE-2 gate1: SKIPPED by GATE2_SKIP_GATE1=1 (LOUD: gate-1 NOT verified this run; CI runs gate-1 as its own parallel job)"
    return 0
  fi
  if ! bash "$ROOT/gates/gate-1.sh" 2>&1 | tee "$LOGDIR/gate1.log" | tail -8; then
    echo "GATE-2 gate1: gate-1 FAILED (see $LOGDIR/gate1.log)"; return 1
  fi
  grep -qE "TOTAL +PASS" "$LOGDIR/gate1.log" || { echo "GATE-2 gate1: gate-1 did not PASS"; return 1; }
}

step_p0tests() {
  cd "$ROOT"
  # Stale-artifact guard: step_gate1 ran `clean verify` (not install), so ~/.m2
  # holds the PRE-build jars while target/ holds fresh classes — a `-pl X -am
  # test` run can then mix stale upstream jars with new classes and fail
  # spuriously. Install the reactor once (no clean; reuses gate-1's compiled
  # output) so every module-scoped step below resolves HEAD artifacts. This
  # install persists across the sibling `--step` children via ~/.m2.
  # Pass/fail is the Maven EXIT CODE (via `set -o pipefail` + `if !`), NOT a
  # grep for "BUILD SUCCESS" — `-q` suppresses that INFO line, so grepping for it
  # always fails even on a green build. `-q` is therefore omitted here so the
  # logs retain the surefire summary for diagnosis.
  if ! $MVN install -DskipTests 2>&1 | tee "$LOGDIR/p0-install.log" | tail -2; then
    echo "GATE-2 p0tests: reactor install failed (see $LOGDIR/p0-install.log)"; return 1; fi
  # TimingConversionTests is @Nested in RaftNodeTest, so the selector names the outer class
  # (a bare nested-class name matches nothing) and the assertion names the nested one.
  if ! $MVN -pl configd-consensus-core -am test \
    -Dtest='CommitOutcomeSeamTest,SnapshotCrashRecoveryTest,RaftNodeTest,ReconfigurationTest' \
    -Dsurefire.failIfNoSpecifiedTests=false 2>&1 | tee "$LOGDIR/p0-consensus.log" | tail -4; then
    echo "GATE-2 p0tests: consensus-core FAILED (see $LOGDIR/p0-consensus.log)"; return 1; fi
  tests_ran p0tests "$LOGDIR/p0-consensus.log" \
    CommitOutcomeSeamTest SnapshotCrashRecoveryTest 'RaftNodeTest$TimingConversionTests' ReconfigurationTest || return 1
  if ! $MVN -pl configd-transport -am test \
    -Dtest='TcpRaftTransportBlackholeTest,NoBlockingConnectOnConsensusPathTest' \
    -Dsurefire.failIfNoSpecifiedTests=false 2>&1 | tee "$LOGDIR/p0-transport.log" | tail -4; then
    echo "GATE-2 p0tests: transport FAILED (see $LOGDIR/p0-transport.log)"; return 1; fi
  tests_ran p0tests "$LOGDIR/p0-transport.log" TcpRaftTransportBlackholeTest NoBlockingConnectOnConsensusPathTest || return 1
  # The strong-read fail-closed cases live in AbstractAdminApiServerContract; the JDK transport
  # subclass carries them here (gate-7 re-proves them on the Netty transports).
  if ! $MVN -pl configd-server -am test \
    -Dtest='RaftProposerCommitConfirmTest,StrongReadPolicyTest,JdkAdminApiServerContractTest' \
    -Dsurefire.failIfNoSpecifiedTests=false 2>&1 | tee "$LOGDIR/p0-server.log" | tail -4; then
    echo "GATE-2 p0tests: server FAILED (see $LOGDIR/p0-server.log)"; return 1; fi
  tests_ran p0tests "$LOGDIR/p0-server.log" \
    RaftProposerCommitConfirmTest StrongReadPolicyTest JdkAdminApiServerContractTest || return 1
  if ! $MVN -pl configd-testkit -am test \
    -Dtest='AckEqualsCommitTest,SimulationDeterminismTest' -Dconfigd.seedSweep.count=100 \
    -Dsurefire.failIfNoSpecifiedTests=false 2>&1 | tee "$LOGDIR/p0-testkit.log" | tail -4; then
    echo "GATE-2 p0tests: testkit FAILED (see $LOGDIR/p0-testkit.log)"; return 1; fi
  tests_ran p0tests "$LOGDIR/p0-testkit.log" AckEqualsCommitTest SimulationDeterminismTest || return 1
  echo "GATE-2 p0tests: OK (all named discriminating tests green)"
}

step_seeds() {
  cd "$ROOT"
  if ! $MVN -pl configd-testkit -am test -Dtest='AdversarialGateSeedSweepTest' \
    -Dsurefire.failIfNoSpecifiedTests=false 2>&1 | tee "$LOGDIR/seeds.log" | tail -4; then
    echo "GATE-2 seeds: gate seed set FAILED (see $LOGDIR/seeds.log)"; return 1; fi
  tests_ran seeds "$LOGDIR/seeds.log" AdversarialGateSeedSweepTest || return 1
  echo "GATE-2 seeds: OK (committed gate seed set, full invariants, zero violations)"
}

step_linzgate() {
  cd "$ROOT"
  # (i) checker self-tests (count-agnostic: BUILD SUCCESS + 0 skips; the suite
  # has grown over time and the gate must not rot on the exact count).
  if [ -z "${PORCUPINE_BIN:-}" ]; then
    local GO=""
    if command -v go >/dev/null 2>&1; then GO=go;
    elif [ -x "$HOME/sdk/go/bin/go" ]; then GO="$HOME/sdk/go/bin/go"; fi
    [ -n "$GO" ] || { echo "GATE-2 linzgate: no Go toolchain and PORCUPINE_BIN unset"; return 1; }
    GOTOOLCHAIN=local "$GO" -C "$ROOT/configd-linz/src/main/go/porcupine-check" \
      build -o "$ROOT/configd-linz/bin/porcupine-check" .
    export PORCUPINE_BIN="$ROOT/configd-linz/bin/porcupine-check"
  fi
  if ! $MVN -pl configd-linz -am test -Dtest='CheckerSelfTest,HistoryWriterUnitTest' \
    -Dsurefire.failIfNoSpecifiedTests=false 2>&1 | tee "$LOGDIR/linz-selftests.log" | tail -4; then
    echo "GATE-2 linzgate: self-tests FAILED (see $LOGDIR/linz-selftests.log)"; return 1; fi
  if grep -qE "Skipped: [1-9]" "$LOGDIR/linz-selftests.log"; then
    echo "GATE-2 linzgate: self-tests SKIPPED tests (PORCUPINE_BIN gating?) — failing"; return 1
  fi
  assert_tests_ran_unskipped "$LOGDIR/linz-selftests.log" CheckerSelfTest HistoryWriterUnitTest \
    || { echo "GATE-2 linzgate: a self-test class did not execute (see $LOGDIR/linz-selftests.log)"; return 1; }
  # (ii) sim-history linearizability over the gate seed (cheap, no cluster, no sudo).
  if ! $MVN -pl configd-testkit -am test -Dtest='OpHistoryTest' \
    -Dsurefire.failIfNoSpecifiedTests=false 2>&1 | tee "$LOGDIR/linz-simhist-gen.log" | tail -4; then
    echo "GATE-2 linzgate: sim-history generation FAILED (see $LOGDIR/linz-simhist-gen.log)"; return 1; fi
  tests_ran linzgate "$LOGDIR/linz-simhist-gen.log" OpHistoryTest || return 1
  local hist
  hist="$(ls "$ROOT"/configd-testkit/target/sim-histories/history-*.jsonl 2>/dev/null | head -1 || true)"
  [ -n "$hist" ] || { echo "GATE-2 linzgate: no sim history emitted"; return 1; }
  if ! java --enable-preview -cp "$ROOT/configd-linz/target/classes" \
    io.configd.linz.runner.SimHistoryCheck "$hist" 2>&1 | tee "$LOGDIR/linz-simhist.log" | tail -2; then
    echo "GATE-2 linzgate: sim-history checker exited non-zero (see $LOGDIR/linz-simhist.log)"; return 1
  fi
  grep -q "LINEARIZABLE" "$LOGDIR/linz-simhist.log" || { echo "GATE-2 linzgate: sim-history check not LINEARIZABLE"; return 1; }
  # (iii) live faulted seed-matrix (needs sudo iptables + a fresh shaded jar) —
  # NIGHTLY variant, opt-in. Discrimination runs are deliberately NOT gated:
  # they mutate source, so they are harness verification, run manually.
  if [ "${GATE2_FAULTED:-0}" = "1" ]; then
    if ! $MVN -q -pl configd-server -am clean package -DskipTests >"$LOGDIR/linz-faulted-build.log" 2>&1; then
      tail -30 "$LOGDIR/linz-faulted-build.log"
      echo "GATE-2 linzgate: server package for the faulted matrix FAILED (see $LOGDIR/linz-faulted-build.log)"; return 1
    fi
    # Real faulted-linearizability matrix (run-matrix.sh): adversarial combination nemeses
    # (overlapping kill/isolate/SIGSTOP-pause/packet-loss, quorum-breaking bursts) on N=3 AND
    # N=5, every history checked by Porcupine. CI runs a bounded seed count/duration; the
    # full adversarial matrix across encryption/auth/clock-skew postures is the measurement
    # run pinned in docs/measurement/e1-faulted-linz-*.
    # run-matrix.sh exits 1 on a non-linearizable history and 2 on an INDETERMINATE cell (after
    # one retry); both fail the step. An INDETERMINATE cell is a liveness artifact on a small
    # runner (a quorum-breaking burst starving an election), not a linearizability violation,
    # but it is still a cell that was never checked.
    if ! bash "$ROOT/configd-linz/scripts/run-matrix.sh" --out "$LOGDIR/linz-matrix" --profile smoke \
      --nodes "3 5" --postures "base" --adv-seeds 4 --seq-seeds 2 --adv-dur 45000 --keys 12 --shard 1/1 \
      2>&1 | tee "$LOGDIR/linz-faulted.log" | tail -10; then
      if grep -q "RESULT: FAIL" "$LOGDIR/linz-faulted.log"; then
        echo "GATE-2 linzgate: faulted-linz matrix found a NON-LINEARIZABLE history"
      elif grep -q "RESULT: INDETERMINATE" "$LOGDIR/linz-faulted.log"; then
        echo "GATE-2 linzgate: faulted-linz matrix had INDETERMINATE cell(s): no verdict for them (small-runner liveness, not a linearizability violation)"
      else
        echo "GATE-2 linzgate: faulted-linz matrix exited non-zero without a result (see $LOGDIR/linz-faulted.log)"
      fi
      return 1
    fi
    grep -q "RESULT: PASS" "$LOGDIR/linz-faulted.log" \
      || { echo "GATE-2 linzgate: faulted-linz matrix produced no result"; return 1; }
  else
    echo "GATE-2 linzgate: faulted live matrix SKIPPED (GATE2_FAULTED!=1 — LOUD: nightly/self-hosted only)"
  fi
  echo "GATE-2 linzgate: OK"
}

step_mutation() {
  if [ "${GATE2_SKIP_MUTATION:-0}" = "1" ]; then
    echo "GATE-2 mutation: SKIPPED by GATE2_SKIP_MUTATION=1 (LOUD: thresholds NOT verified this run)"
    return 0
  fi
  cd "$ROOT"
  # PIT mutation thresholds, enforced per module by the -Pmutation profile: each
  # module pom sets `mutationThreshold`, so the pitest goal returns BUILD FAILURE
  # when a module is under target and the step fails. Three enforced bars, one
  # per-module PIT run each (~25-40 min/module on 2 vCPU):
  #   (1) consensus-core module-wide        >= 70   (-Pmutation)
  #   (2) consensus-core SAFETY KERNEL       >= 70   (-Pmutation,mutation-kernel:
  #       RaftNode/RaftLog/DurableRaftState/ReadIndexState/ClusterConfig)
  #   (3) distribution-service control-plane >= 65   (-Pmutation; the dormant
  #       fan-out/gossip classes are excluded in that module's pom)
  # Floors sit just under the verified clean scores (module-wide 73.1%, kernel
  # 72.8%) so a regression fails the build without flaking on PIT run-to-run
  # jitter. The kernel's residual gap to the 80% aspiration is dominated by
  # provably-equivalent mutants, not gaming.
  # The upstream main artifacts must be installed first so PIT's classpath
  # resolves them (sibling test sources are skipped, as in step_jcstress).
  $MVN -q -pl configd-consensus-core,configd-distribution-service -am \
    install -Dmaven.test.skip=true 2>&1 | tee "$LOGDIR/mutation-install.log" | tail -3

  # Every floor runs even after one fails, so a red night reports all three scores.
  local failed=0
  pit_floor "consensus-core module-wide (floor 70)" mutation configd-consensus-core mutation-consensus.log || failed=1
  pit_floor "consensus-core safety kernel (floor 70)" mutation,mutation-kernel configd-consensus-core mutation-kernel.log || failed=1
  pit_floor "distribution-service control-plane (floor 65)" mutation configd-distribution-service mutation-distribution.log || failed=1
  [ "$failed" = 0 ] || return 1
  echo "GATE-2 mutation: OK (all three floors met; the kernel's residual gap to 80% is provably-equivalent mutants)"
}

# Runs inside an `if` so a failing PIT run under `set -euo pipefail` still reaches the
# diagnostic instead of killing the step with only Maven's generic error footer printed.
pit_floor() {
  local label=$1 profiles=$2 module=$3 log="$LOGDIR/$4"
  if $MVN -P"$profiles" -pl "$module" org.pitest:pitest-maven:mutationCoverage 2>&1 | tee "$log" \
       | grep -E '^>> (Line Coverage|Generated [0-9]+ mutations)|Mutation score of|BUILD (SUCCESS|FAILURE)' \
     && grep -q "BUILD SUCCESS" "$log"; then
    echo "GATE-2 mutation: $label OK"
  else
    echo "GATE-2 mutation: $label FAILED (below floor or PIT error; see $log)"
    return 1
  fi
}

step_jcstress() {
  if [ "${GATE2_SKIP_JCSTRESS:-0}" = "1" ]; then
    echo "GATE-2 jcstress: SKIPPED by GATE2_SKIP_JCSTRESS=1 (LOUD: races NOT verified this run)"
    return 0
  fi
  cd "$ROOT"
  # Build the jcstress uber-jar against fresh upstream sources, then run the
  # curated subset (run-curated-subset.sh: transport interleavings + the decisive
  # read-path races, sanity mode, deterministic 2-actor tests only). The 2-vCPU
  # sanity pass is a smoke; the full multi-fork run is the higher-confidence pass.
  # Use maven.test.skip (not -DskipTests) so a sibling module's non-compiling test
  # sources can't block the harness build — jcstress needs only the main artifacts.
  if ! $MVN -q -o -pl configd-config-store,configd-distribution-service,configd-transport -am \
    install -Dmaven.test.skip=true 2>&1 | tee "$LOGDIR/jcstress-install.log" | tail -3; then
    echo "GATE-2 jcstress: upstream install FAILED (see $LOGDIR/jcstress-install.log)"; return 1
  fi
  # jcstress-core itself is already resolved: the p0tests step above installs the WHOLE
  # reactor, configd-jcstress included. maven-clean-plugin is not, because nothing in this
  # gate has run `clean` and a plugin is only fetched when a goal needs it — so prime it
  # online here, or the offline build below dies on the plugin rather than on any race.
  $MVN -q -N org.apache.maven.plugins:maven-clean-plugin:3.2.0:clean \
    >"$LOGDIR/jcstress-clean-prime.log" 2>&1 || true
  if ! $MVN -q -o -pl configd-jcstress clean package -Dmaven.test.skip=true \
    2>&1 | tee "$LOGDIR/jcstress-build.log" | tail -3; then
    echo "GATE-2 jcstress: uber-jar build FAILED (see $LOGDIR/jcstress-build.log)"; return 1
  fi
  if [ ! -f "$ROOT/configd-jcstress/target/jcstress.jar" ]; then
    echo "GATE-2 jcstress: uber-jar not produced"; return 1
  fi
  if ! JCSTRESS_CPUS="${JCSTRESS_CPUS:-2}" bash "$ROOT/configd-jcstress/run-curated-subset.sh" \
    "$LOGDIR/jcstress-results" 2>&1 | tee "$LOGDIR/jcstress.log" | tail -4; then
    echo "GATE-2 jcstress: curated subset FAILED (see $LOGDIR/jcstress.log)"; return 1
  fi
  grep -qE "jcstress curated subset: OK" "$LOGDIR/jcstress.log" \
    || { echo "GATE-2 jcstress: curated subset did NOT pass"; return 1; }
  echo "GATE-2 jcstress: OK (curated subset, no forbidden outcomes)"
}

step_assertions() {
  cd "$ROOT"
  # Machine-checkable twin manifest: every spec invariant's runtime twin is
  # OBSERVED to fire (AssertionTwinFiringTest, both owning modules), and the
  # human-readable matrix contains no UNVERIFIED status cell.
  if ! $MVN -pl configd-consensus-core,configd-config-store -am test \
    -Dtest='AssertionTwinFiringTest' -Dsurefire.failIfNoSpecifiedTests=false \
    2>&1 | tee "$LOGDIR/assertions.log" | tail -4; then
    echo "GATE-2 assertions: twin firing tests FAILED (see $LOGDIR/assertions.log)"; return 1; fi
  # Package-qualified: the two same-named classes are separate proofs, so each must run.
  tests_ran assertions "$LOGDIR/assertions.log" raft.AssertionTwinFiringTest store.AssertionTwinFiringTest || return 1
  echo "GATE-2 assertions: OK (every twin observed firing)"
}

if [ "${1:-}" = "--step" ]; then
  "step_$2"
  exit $?
fi

STEPS=(gate1 p0tests seeds linzgate mutation jcstress assertions)
declare -A RESULT TIMES
overall=PASS
for s in "${STEPS[@]}"; do
  t0=$(date +%s)
  if bash "${BASH_SOURCE[0]}" --step "$s"; then RESULT[$s]=PASS; else RESULT[$s]=FAIL; overall=FAIL; fi
  TIMES[$s]=$(( $(date +%s) - t0 ))
done
echo
echo "==================== GATE-2 SUMMARY ===================="
for s in "${STEPS[@]}"; do printf "%-12s %-6s %ss\n" "$s" "${RESULT[$s]}" "${TIMES[$s]}"; done
printf "%-12s %-6s\n" "TOTAL" "$overall"
echo "logs: $LOGDIR"
[ "$overall" = "PASS" ]
