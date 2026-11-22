#!/bin/bash
# Load generator for testing alarm (trigger) policies on M-CMP Infra nodes.
# Run it on the M-CMP server deployed with mc-admin-cli (where the mc-infra-manager container runs).
# It reads each node's public IP and SSH key from the CB-Tumblebug API and runs the load over SSH.
#
# usage:
#   ./load.sh list                          list nodes (node ID, public IP, status)
#   ./load.sh cpu  <node|all> [sec=300]     CPU load at 100% (stress-ng --cpu 0)
#   ./load.sh mem  <node|all> [sec=300]     memory load (stress-ng --vm, up to 90% used by default)
#   ./load.sh disk <node|all> [sec=300]     fill the root filesystem (up to 92% by default, removed afterwards)
#   ./load.sh stop <node|all>               stop the load (kill stress-ng, remove the fill file)
#   ./load.sh status <node|all>             load state and CPU, memory and disk usage
#   ./load.sh ssh <node>                    open an SSH session on the node
#
# env:
#   NS=default            CB-Tumblebug namespace (the Project ID in the web console)
#   INFRA=<infra ID>      may be left empty when the namespace has a single Infra
#   MEM_PERCENT=90        target memory usage of the mem load
#   DISK_PERCENT=92       target disk usage of the disk load
#   TB_CONTAINER=mc-infra-manager  TB_URL=http://localhost:1323/tumblebug
set -uo pipefail

NS=${NS:-default}
TB_URL=${TB_URL:-http://localhost:1323/tumblebug}
TB_CONTAINER=${TB_CONTAINER:-mc-infra-manager}
MEM_PERCENT=${MEM_PERCENT:-90}
DISK_PERCENT=${DISK_PERCENT:-92}
FILL=/var/tmp/mcmp-load.fill

die() { echo "ERROR: $*" >&2; exit 1; }
DOCKER=docker
docker ps >/dev/null 2>&1 || DOCKER="sudo docker"
TB_USER=${TB_USER:-$($DOCKER exec "$TB_CONTAINER" printenv TB_API_USERNAME 2>/dev/null)}
TB_PASS=${TB_PASS:-$($DOCKER exec "$TB_CONTAINER" printenv TB_API_PASSWORD 2>/dev/null)}
[ -n "$TB_USER" ] || die "could not read the CB-Tumblebug API account (check the $TB_CONTAINER container, or set TB_USER/TB_PASS)"

tb() { curl -s -m 60 -u "$TB_USER:$TB_PASS" -H 'Content-Type: application/json' "$TB_URL$1"; }

if [ -z "${INFRA:-}" ]; then
  ids=$(tb "/ns/$NS/infra?option=id" | python3 -c 'import sys,json; d=json.load(sys.stdin); print(" ".join((d.get("output") or d.get("idList") or [])))' 2>/dev/null)
  [ -n "$ids" ] || die "no Infra in namespace $NS (set NS=<project ID>)"
  [ "$(echo $ids | wc -w)" -eq 1 ] || die "more than one Infra: $ids  -> set INFRA=<ID>"
  INFRA=$ids
fi

# Nodes: id ip port user keyId status
nodes() {
  tb "/ns/$NS/infra/$INFRA" | python3 -c '
import sys, json
d = json.load(sys.stdin)
for v in d.get("node") or d.get("vm") or []:
    print(v.get("id"), v.get("publicIP") or "-", v.get("sshPort") or 22, v.get("vmUserName") or v.get("nodeUserName") or "cb-user", v.get("sshKeyId") or "-", v.get("status") or "-")'
}

# SSH private keys are kept in a temporary directory that is removed on exit.
KEYDIR=$(mktemp -d); chmod 700 "$KEYDIR"; trap 'rm -rf "$KEYDIR"' EXIT
keyfile() {
  local k=$KEYDIR/$1
  if [ ! -s "$k" ]; then
    tb "/ns/$NS/resources/sshKey/$1" | python3 -c 'import sys,json; print(json.load(sys.stdin).get("privateKey",""))' > "$k"
    chmod 600 "$k"
    [ -s "$k" ] && [ "$(wc -c < "$k")" -gt 50 ] || die "could not get SSH key $1"
  fi
  echo "$k"
}

# targets <node|all> -> lines of "id ip port user keyId"
targets() {
  local want=$1
  nodes | while read -r id ip port user key _; do
    [ "$want" = all ] || [ "$want" = "$id" ] || continue
    [ "$ip" != "-" ] || { echo "SKIP $id: no public IP" >&2; continue; }
    echo "$id $ip $port $user $key"
  done
}

rsh() { # rsh ip port user key cmd
  timeout "${SSH_TIMEOUT:-120}" ssh -n -i "$(keyfile "$4")" -p "$2" -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null \
    -o LogLevel=ERROR -o ConnectTimeout=15 "$3@$1" "$5"
}

# Installs stress-ng on the node if missing, waiting for a running apt (e.g. cloud-init) to finish.
ENSURE='command -v stress-ng >/dev/null || { for i in $(seq 1 30); do sudo fuser /var/lib/dpkg/lock-frontend >/dev/null 2>&1 || break; sleep 5; done; sudo apt-get update -qq >/dev/null; sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -qq stress-ng >/dev/null; }; command -v stress-ng >/dev/null || { echo "failed to install stress-ng"; exit 1; }'

# CPU usage is 100 minus the idle value of top's second sample. The idle value is matched by its
# "id" label because top prints it glued to the previous field when it is 100.0 ("ni,100.0 id").
STATUS='printf "cpu %s%%  mem %s%%  disk %s  stress-ng %s  fill %s\n" \
  "$(top -bn2 -d1 | grep "^%Cpu" | tail -1 | sed "s/.*, *\([0-9.]*\) *id.*/\1/" | awk "{printf \"%.0f\", 100-\$1}")" \
  "$(free | awk "/Mem:/{printf \"%.0f\", (\$2-\$7)/\$2*100}")" \
  "$(df -P / | awk "NR==2{print \$5}")" \
  "$(pgrep -c stress-ng || true)" \
  "$( [ -e '$FILL' ] && echo yes || echo no )"'

run() { # run <action> <node|all> [sec]
  local act=$1 want=${2:-}; local sec=${3:-300}
  [ -n "$want" ] || die "give a node ID or all (./load.sh list)"
  local cmd
  case $act in
    cpu)  cmd="$ENSURE; sudo nohup stress-ng --cpu 0 --cpu-load 100 --timeout ${sec}s >/dev/null 2>&1 & echo \"CPU load started for ${sec}s\"" ;;
    mem)  cmd="$ENSURE; t=\$(free -m | awk '/Mem:/{print \$2}'); u=\$(free -m | awk '/Mem:/{print \$2-\$7}'); m=\$(( t*$MEM_PERCENT/100 - u )); [ \$m -gt 64 ] || { echo \"already at ${MEM_PERCENT}% or more\"; exit 0; }; sudo nohup stress-ng --vm 1 --vm-bytes \${m}M --vm-keep --timeout ${sec}s >/dev/null 2>&1 & echo \"holding \${m}MB of memory for ${sec}s (target ${MEM_PERCENT}%)\"" ;;
    disk) cmd="read sz av <<<\$(df -Pk / | awk 'NR==2{print \$2, \$4}'); used=\$(( sz-av )); need=\$(( sz*$DISK_PERCENT/100 - used )); [ \$need -gt 0 ] || { echo \"already at ${DISK_PERCENT}% or more\"; exit 0; }; sudo fallocate -l \${need}K $FILL || exit 1; sudo nohup sh -c 'echo \$\$ > $FILL.pid; sleep ${sec}; rm -f $FILL $FILL.pid' >/dev/null 2>&1 & echo \"filled \$(( need/1024 ))MB for ${sec}s (target ${DISK_PERCENT}%)\"" ;;
    stop) cmd="sudo pkill -x stress-ng; [ -s $FILL.pid ] && sudo pkill -P \$(cat $FILL.pid) 2>/dev/null; [ -s $FILL.pid ] && sudo kill \$(cat $FILL.pid) 2>/dev/null; sudo rm -f $FILL $FILL.pid; echo stopped" ;;
    status) cmd="$STATUS" ;;
    *) die "unknown action: $act" ;;
  esac
  local found=0
  while read -r id ip port user key; do
    found=1
    printf '%-16s %-16s ' "$id" "$ip"
    rsh "$ip" "$port" "$user" "$key" "$cmd" 2>&1 | tail -1
  done < <(targets "$want")
  [ $found -eq 1 ] || die "node $want is not in Infra $INFRA (./load.sh list)"
}

case ${1:-} in
  list) echo "NS=$NS INFRA=$INFRA"; printf '%-16s %-16s %s\n' NODE PUBLIC_IP STATUS; nodes | awk '{printf "%-16s %-16s %s\n", $1, $2, $6}' ;;
  cpu|mem|disk|stop|status) run "$@" ;;
  ssh) read -r id ip port user key < <(targets "${2:-}") || die "give a node ID"; ssh -i "$(keyfile "$key")" -p "$port" -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -o LogLevel=ERROR "$user@$ip" ;;
  *) sed -n '2,20p' "$0"; exit 1 ;;
esac
