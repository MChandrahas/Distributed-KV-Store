#!/usr/bin/env bash
# Kills the leader, then every pod at once, and checks that no confirmed write is lost.
#
#   k8s/demo.sh                                   uses kubectl and the current namespace
#   KUBECTL="microk8s kubectl -n kv" k8s/demo.sh
set -euo pipefail

k() { ${KUBECTL:-kubectl} "$@"; }
in_client() { k exec kv-client -- "$@"; }
kv() { in_client java -cp 'lib/*' com.distributed.kv.Client kv-0.kv:9090,kv-1.kv:9090,kv-2.kv:9090 "$@"; }
status() { for i in 0 1 2; do echo "  kv-$i $(in_client wget -qO- -T 2 "http://kv-$i.kv:8080/status" 2>/dev/null || echo down)"; done; }

expect() { # key value
  local got; got=$(kv GET "$1")
  [ "$got" = "$2" ] || { echo "FAILED: $1 is '$got', expected '$2'"; exit 1; }
  echo "  $1 = $got"
}

leader() {
  local l
  for _ in $(seq 60); do
    l=$(status | grep '"leader":true' | awk '{print $1}' || true)
    [ "$(wc -w <<<"$l")" = 1 ] && { echo "$l"; return; }
    sleep 0.5
  done
  echo "FAILED: no leader" >&2; exit 1
}

trap 'k delete pod kv-client --now --ignore-not-found >/dev/null' EXIT
k run kv-client --image=kv-store:latest --image-pull-policy=Never --command -- sleep 3600 >/dev/null
k wait --for=condition=Ready pod/kv-client --timeout=60s >/dev/null
k rollout status statefulset/kv --timeout=120s >/dev/null
stamp=$(date +%s)

old=$(leader)
echo "1. $old leads. Write through it."
kv PUT "before-$stamp" 1
status

echo "2. Kill $old and write again straight away."
k delete pod "$old" --force --grace-period=0 >/dev/null 2>&1
start=$(date +%s%N)
kv PUT "during-$stamp" 2
echo "  took $((($(date +%s%N) - start) / 1000000)) ms, including the election and starting the client"
expect "before-$stamp" 1
expect "during-$stamp" 2
echo "  $(leader) leads now"

echo "3. Kill every pod at once. The data has to come back from disk."
k delete pod kv-0 kv-1 kv-2 --force --grace-period=0 >/dev/null 2>&1
k rollout status statefulset/kv --timeout=120s >/dev/null
expect "before-$stamp" 1
expect "during-$stamp" 2
status
echo "Nothing was lost."
