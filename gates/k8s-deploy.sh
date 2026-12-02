#!/usr/bin/env bash
# k8s-deploy.sh — deploys deploy/kubernetes/ as shipped and proves the cluster it makes works.
#
# Checks, in order:
#   1. the bootstrap Job creates the signing-key Secret, and a second run leaves it untouched;
#   2. the StatefulSet reaches 3/3 Ready;
#   3. a write through the API reads back from every pod;
#   4. with one voter down (its node cordoned so it cannot come back yet) the other two still commit;
#   5. the voter returns at a new pod IP, catches up on what it missed, and takes new writes.
#
# Requires a kubectl context on a cluster with three schedulable nodes (gates/k8s/kind-cluster.yaml)
# into which the runtime image is already loaded. The cluster is left as it is on exit.
# `k8s-deploy.sh --diagnose` only writes the diagnostics.
#   CONFIGD_IMAGE     image reference the manifests' configd:GIT_SHA placeholder is replaced with (required)
#   KUBECTL           kubectl binary (default: kubectl on PATH)
#   K8S_GATE_LOG_DIR  rendered manifests, and on failure pod logs and descriptions (default: target/k8s-gate)
#   K8S_GATE_SINGLE_NODE=1  run all three voters on one node (see below); CI uses three nodes
set -u -o pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
KUBECTL="${KUBECTL:-kubectl}"
IMAGE="${CONFIGD_IMAGE:?set CONFIGD_IMAGE to the image loaded into the cluster}"
LOG_DIR="${K8S_GATE_LOG_DIR:-$ROOT/target/k8s-gate}"
NS=configd
PODS="configd-0 configd-1 configd-2"
READY_TIMEOUT_S=600

kc() { "$KUBECTL" -n "$NS" "$@"; }

diagnose() {
  local d="$LOG_DIR/diagnostics"
  mkdir -p "$d"
  kc get all,pvc,secret,endpointslices -o wide > "$d/resources.txt" 2>&1
  kc get events --sort-by=.lastTimestamp > "$d/events.txt" 2>&1
  kc describe statefulset configd > "$d/describe-statefulset.txt" 2>&1
  kc describe pods > "$d/describe-pods.txt" 2>&1
  kc describe job configd-bootstrap > "$d/describe-job.txt" 2>&1
  "$KUBECTL" describe nodes > "$d/describe-nodes.txt" 2>&1
  for c in keygen create-secret; do
    kc logs job/configd-bootstrap -c "$c" > "$d/bootstrap-$c.log" 2>&1
  done
  for p in $PODS; do
    kc logs "$p" -c configd > "$d/$p.log" 2>&1
    kc logs "$p" -c configd --previous > "$d/$p.previous.log" 2>&1
  done
  echo "diagnostics written to $d"
}

fail() {
  echo "K8S-DEPLOY FAIL: $*" >&2
  diagnose
  exit 1
}
pass() { echo "  PASS: $*"; }

# Runs curl inside a pod against its own API port; prints the body, then the HTTP status on the last line.
api() {
  local pod="$1" method="$2" key="$3"; shift 3
  kc exec "$pod" -c configd -- curl -s --max-time 8 -w '\n%{http_code}' -X "$method" "$@" \
    "http://127.0.0.1:8080/v1/config/$key" 2>/dev/null
}

# Writes key=value through whichever of the given pods is the leader, retrying across elections.
# 200 means the write is quorum-committed; a follower answers 503 straight away.
write_committed() {
  local key="$1" value="$2"; shift 2
  local deadline=$((SECONDS + 120)) out
  while [ "$SECONDS" -lt "$deadline" ]; do
    for p in "$@"; do
      out=$(api "$p" PUT "$key" --data-binary "$value")
      if [ "$(echo "$out" | tail -1)" = "200" ]; then
        echo "$p"
        return 0
      fi
    done
    sleep 1
  done
  return 1
}

# Waits until the pod's local state machine serves key=value.
await_value() {
  local pod="$1" key="$2" value="$3" timeout="${4:-60}" out
  local deadline=$((SECONDS + timeout))
  while [ "$SECONDS" -lt "$deadline" ]; do
    out=$(api "$pod" GET "$key")
    if [ "$(echo "$out" | tail -1)" = "200" ] && [ "$(echo "$out" | head -n -1)" = "$value" ]; then
      return 0
    fi
    sleep 1
  done
  echo "    last answer from $pod for $key: $(echo "$out" | tr '\n' ' ')" >&2
  return 1
}

await_ready() {
  local deadline=$((SECONDS + READY_TIMEOUT_S))
  for p in "$@"; do
    until kc get pod "$p" > /dev/null 2>&1; do
      [ "$SECONDS" -lt "$deadline" ] || return 1
      sleep 2
    done
  done
  local left=$((deadline - SECONDS))
  [ "$left" -gt 0 ] || return 1
  # shellcheck disable=SC2046  # one pod/<name> argument per pod is intended
  kc wait --for=condition=Ready --timeout="${left}s" $(printf 'pod/%s ' "$@")
}

secret_digest() {
  kc get secret configd-signing-key -o jsonpath='{.data.signing-key\.bin}' | sha256sum | cut -d' ' -f1
}

if [ "${1:-}" = "--diagnose" ]; then
  # Only collect diagnostics, for a CI step that runs after this script timed out or was cancelled.
  diagnose
  exit 0
fi

mkdir -p "$LOG_DIR/manifests"
echo "[step 0] rendering deploy/kubernetes with image $IMAGE"
for f in configd-bootstrap.yaml configd-statefulset.yaml; do
  sed "s|configd:GIT_SHA|$IMAGE|g" "$ROOT/deploy/kubernetes/$f" > "$LOG_DIR/manifests/$f"
  ! grep -q 'GIT_SHA' "$LOG_DIR/manifests/$f" || fail "placeholder left in $f"
done
STS_APPLY=(-f "$LOG_DIR/manifests/configd-statefulset.yaml")
if [ "${K8S_GATE_SINGLE_NODE:-0}" = "1" ]; then
  # For a machine too small for three kind nodes: drop the one-voter-per-node anti-affinity and shrink
  # the CPU request so three voters fit on one node. Everything else is applied as shipped.
  cat > "$LOG_DIR/manifests/kustomization.yaml" <<'EOF'
resources:
  - configd-statefulset.yaml
patches:
  - target:
      kind: StatefulSet
      name: configd
    patch: |-
      - op: remove
        path: /spec/template/spec/affinity
      - op: replace
        path: /spec/template/spec/containers/0/resources/requests/cpu
        value: 100m
EOF
  STS_APPLY=(-k "$LOG_DIR/manifests")
  echo "    single-node mode: anti-affinity removed, CPU request 100m"
fi
"$KUBECTL" create namespace "$NS" --dry-run=client -o yaml | "$KUBECTL" apply -f - \
  || fail "could not create namespace $NS"

echo "[step 1] bootstrap Job creates the signing-key Secret"
kc apply -f "$LOG_DIR/manifests/configd-bootstrap.yaml" || fail "applying configd-bootstrap.yaml"
kc wait --for=condition=complete --timeout=300s job/configd-bootstrap || fail "bootstrap Job did not complete"
kc logs job/configd-bootstrap -c create-secret | grep -q "created Secret configd-signing-key" \
  || fail "bootstrap Job did not report creating the Secret"
DIGEST=$(secret_digest)
[ -n "$DIGEST" ] || fail "Secret configd-signing-key has no signing-key.bin"
pass "Secret configd-signing-key created"
kc delete job configd-bootstrap --wait=true > /dev/null || fail "deleting the finished bootstrap Job"
kc apply -f "$LOG_DIR/manifests/configd-bootstrap.yaml" > /dev/null || fail "re-applying configd-bootstrap.yaml"
kc wait --for=condition=complete --timeout=300s job/configd-bootstrap || fail "second bootstrap run did not complete"
kc logs job/configd-bootstrap -c create-secret | grep -q "already exists; left untouched" \
  || fail "second bootstrap run did not report leaving the Secret alone"
[ "$(secret_digest)" = "$DIGEST" ] || fail "second bootstrap run changed the signing key"
pass "a second bootstrap run leaves the existing key untouched"

echo "[step 2] StatefulSet reaches 3/3 Ready"
kc apply "${STS_APPLY[@]}" || fail "applying configd-statefulset.yaml"
# shellcheck disable=SC2086  # PODS is a list
await_ready $PODS || fail "the StatefulSet did not reach 3/3 Ready within ${READY_TIMEOUT_S}s"
for p in $PODS; do
  echo "    $p on $(kc get pod "$p" -o jsonpath='{.spec.nodeName} ip={.status.podIP}'):" \
    "$(kc logs "$p" -c configd | grep -E '^ *(Node ID|Peers) *:' | tr -s ' ' | tr '\n' ' ')"
done
pass "3/3 Ready"

echo "[step 3] a write reads back from every pod"
# shellcheck disable=SC2086
LEADER=$(write_committed k8s/k1 value-1 $PODS) || fail "no pod committed k8s/k1"
pass "k8s/k1 committed through $LEADER"
for p in $PODS; do
  await_value "$p" k8s/k1 value-1 || fail "$p does not serve k8s/k1"
done
pass "k8s/k1 == value-1 on every pod"

echo "[step 4] the cluster keeps committing with one voter down"
VICTIM="$LEADER"
NODE=$(kc get pod "$VICTIM" -o jsonpath='{.spec.nodeName}')
OLD_IP=$(kc get pod "$VICTIM" -o jsonpath='{.status.podIP}')
SURVIVORS=$(echo "$PODS" | tr ' ' '\n' | grep -vx "$VICTIM" | tr '\n' ' ')
# Cordon first so the replacement stays Pending: its volume is bound to this node.
"$KUBECTL" cordon "$NODE" > /dev/null || fail "cordoning $NODE"
kc delete pod "$VICTIM" --wait=true > /dev/null || fail "deleting $VICTIM"
deadline=$((SECONDS + 60))
until [ "$(kc get pod "$VICTIM" -o jsonpath='{.status.phase}/{.status.podIP}' 2>/dev/null)" = "Pending/" ]; do
  [ "$SECONDS" -lt "$deadline" ] || fail "the replacement for $VICTIM is not held Pending"
  sleep 1
done
pass "$VICTIM (the leader, ip $OLD_IP) deleted; its replacement is held Pending on cordoned $NODE"
# shellcheck disable=SC2086
LEADER=$(write_committed k8s/k2 value-2 $SURVIVORS) || fail "the two survivors did not commit k8s/k2"
pass "k8s/k2 committed through $LEADER with $VICTIM down"
for p in $SURVIVORS; do
  await_value "$p" k8s/k2 value-2 || fail "$p does not serve k8s/k2"
done
pass "k8s/k2 == value-2 on both survivors"

echo "[step 5] the voter rejoins at a new IP and catches up"
"$KUBECTL" uncordon "$NODE" > /dev/null || fail "uncordoning $NODE"
await_ready "$VICTIM" || fail "$VICTIM did not become Ready again"
NEW_IP=$(kc get pod "$VICTIM" -o jsonpath='{.status.podIP}')
[ "$NEW_IP" != "$OLD_IP" ] || fail "$VICTIM came back at its old IP $OLD_IP, so a new address was not tested"
pass "$VICTIM Ready again at $NEW_IP (was $OLD_IP)"
await_value "$VICTIM" k8s/k1 value-1 || fail "$VICTIM lost k8s/k1"
await_value "$VICTIM" k8s/k2 value-2 || fail "$VICTIM did not catch up on k8s/k2, written while it was down"
pass "$VICTIM serves k8s/k1 and k8s/k2 (caught up)"
# shellcheck disable=SC2086
LEADER=$(write_committed k8s/k3 value-3 $PODS) || fail "no pod committed k8s/k3 after the rejoin"
for p in $PODS; do
  await_value "$p" k8s/k3 value-3 || fail "$p does not serve k8s/k3, written after the rejoin"
done
pass "k8s/k3 committed through $LEADER and served by every pod, $VICTIM included"

echo "K8S-DEPLOY PASS"
