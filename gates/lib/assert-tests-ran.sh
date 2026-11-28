# assert-tests-ran.sh — sourced by the gates; asserts that named test classes really executed.
#
# BUILD SUCCESS under -Dsurefire.failIfNoSpecifiedTests=false proves nothing about a selector: a
# renamed, misspelled or wrong-module class runs zero tests, and a class whose tests are all turned
# off by @EnabledIfSystemProperty, @Disabled or an assumption reports "Tests run: 1, Skipped: 1".
# Both pass a "Tests run >= 1" check, so these functions count executed = run - skipped instead.
#
# A class argument matches the FQCN at a package boundary: "FooTest" matches io.x.FooTest but not
# io.x.BarFooTest, and "raft.FooTest" picks one of two same-named classes. The class's @Nested
# classes (Outer$Inner) are summed into it, because surefire reports a nested-only outer class as
# "Tests run: 0"; "Outer$Inner" names one nested class. Append ":N" to require at least N
# executed tests, for a Class#m1+m2 selector.
#
#   assert_tests_ran           <log> <class[:N]>...  executed >= N (default 1), 0 failures, 0 errors
#   assert_tests_ran_unskipped <log> <class[:N]>...  the same, and Skipped: 0 (property-gated sweeps)
#   tests_in_selector <selector>                     the classes of a -Dtest selector, as class[:N]
#
# Every class is checked before returning, so one run reports every miss. They return non-zero and
# never exit, so each gate keeps its own failure style.

ASSERT_TESTS_RAN_PREFIX="${ASSERT_TESTS_RAN_PREFIX:-  }"

# Prints "<summary lines> <run> <failures> <errors> <skipped>" for one class.
_atr_counts() {
  sed 's/\x1b\[[0-9;]*m//g' "$1" | awk -v cls="$2" '
    /Tests run: [0-9]+, Failures: [0-9]+, Errors: [0-9]+, Skipped: [0-9]+/ && / -- in / {
      name = $0; sub(/.* -- in /, "", name); sub(/[[:space:]]+$/, "", name)
      # Peel nested levels off the right until the name is cls, at a package boundary.
      for (hit = 0; ; sub(/\$[^$]*$/, "", name)) {
        if (name == cls || substr(name, length(name) - length(cls)) == "." cls) { hit = 1; break }
        if (index(name, "$") == 0) break
      }
      if (!hit) next
      head = $0; sub(/ -- in .*/, "", head); gsub(/,/, "", head)
      n = split(head, f, /[[:space:]]+/)
      for (i = 1; i < n; i++) {
        if (f[i] == "run:")      r += f[i + 1]
        if (f[i] == "Failures:") fl += f[i + 1]
        if (f[i] == "Errors:")   e += f[i + 1]
        if (f[i] == "Skipped:")  s += f[i + 1]
      }
      lines++
    }
    END { print lines + 0, r + 0, fl + 0, e + 0, s + 0 }'
}

_atr_assert() {
  local mode="$1" log="$2"; shift 2
  local spec cls min lines run fails errs skips executed rc=0
  [ -r "$log" ] || { echo "${ASSERT_TESTS_RAN_PREFIX}✗ test log $log is missing or unreadable" >&2; return 1; }
  [ "$#" -gt 0 ] || { echo "${ASSERT_TESTS_RAN_PREFIX}✗ no test classes named for $log" >&2; return 1; }
  for spec in "$@"; do
    cls="${spec%%:*}"; min=1
    [ "$cls" = "$spec" ] || min="${spec#*:}"
    case "$min" in
      ''|*[!0-9]*|0) echo "${ASSERT_TESTS_RAN_PREFIX}✗ ${spec}: minimum must be a positive integer" >&2; rc=1; continue ;;
    esac
    read -r lines run fails errs skips < <(_atr_counts "$log" "$cls")
    executed=$((run - skips))
    if [ "$lines" -eq 0 ]; then
      echo "${ASSERT_TESTS_RAN_PREFIX}✗ ${cls}: no surefire summary in $log, so it never ran (renamed, misspelled, or not in the tested modules?)" >&2
      echo "${ASSERT_TESTS_RAN_PREFIX}  classes that did run: $(sed -n 's/.* -- in \([^[:space:]]*\).*/\1/p' "$log" | sed 's/\$.*//' | sort -u | tr '\n' ' ')" >&2
      rc=1
    elif [ "$fails" -ne 0 ] || [ "$errs" -ne 0 ]; then
      echo "${ASSERT_TESTS_RAN_PREFIX}✗ ${cls}: failures=$fails errors=$errs" >&2; rc=1
    elif [ "$executed" -lt "$min" ]; then
      echo "${ASSERT_TESTS_RAN_PREFIX}✗ ${cls}: executed=$executed (run=$run skipped=$skips), need >= $min; a guard nobody set, or a selected method is gone" >&2; rc=1
    elif [ "$mode" = unskipped ] && [ "$skips" -ne 0 ]; then
      echo "${ASSERT_TESTS_RAN_PREFIX}✗ ${cls}: skipped=$skips (run=$run); this sweep's guard property did not reach the test JVM" >&2; rc=1
    else
      echo "${ASSERT_TESTS_RAN_PREFIX}✓ ${cls}: executed=$executed skipped=$skips"
    fi
  done
  return "$rc"
}

assert_tests_ran()           { _atr_assert any "$@"; }
assert_tests_ran_unskipped() { _atr_assert unskipped "$@"; }

# A method list (Class#a+b) becomes Class:2 so a renamed method cannot shrink the run unnoticed;
# a method pattern only guarantees one. A wildcard class cannot be asserted by name, so it is refused.
tests_in_selector() {
  local entry cls methods out=""
  local IFS=,
  for entry in $1; do
    cls="${entry%%#*}"
    case "$cls" in
      ''|*[*?!]*) echo "tests_in_selector: '$entry' is not a plain class name" >&2; return 1 ;;
    esac
    if [ "$cls" = "$entry" ]; then
      out="$out $cls"
    else
      methods="${entry#*#}"
      case "$methods" in
        *[*?]*) out="$out $cls" ;;
        *) out="$out $cls:$(($(tr -cd + <<<"$methods" | wc -c) + 1))" ;;
      esac
    fi
  done
  echo "${out# }"
}
