#!/bin/bash
# M-CMP 알람 시험용 부하 생성 스크립트 (TC6 이벤트 발생 단계)
# mc-admin-cli 로 띄운 M-CMP 서버(mc-infra-manager 컨테이너가 있는 곳)에서 실행한다.
# TB(CB-Tumblebug) API 로 노드의 공인 IP 와 SSH 키를 받아 노드에 SSH 로 붙어 부하를 건다.
#
# usage:
#   ./load.sh list                         노드 목록 (노드 ID, 공인 IP, 상태)
#   ./load.sh cpu  <노드|all> [초=300]     CPU 100% 부하 (stress-ng --cpu 0)
#   ./load.sh mem  <노드|all> [초=300]     메모리 부하 (stress-ng --vm, 기본 사용률 90%)
#   ./load.sh disk <노드|all> [초=300]     디스크 채우기 (루트 파일시스템을 기본 92% 까지, 끝나면 지움)
#   ./load.sh stop <노드|all>              부하 중지 (stress-ng 종료, 채운 파일 삭제)
#   ./load.sh status <노드|all>            부하 상태와 CPU·메모리·디스크 사용률
#   ./load.sh ssh <노드>                   노드에 SSH 접속
#
# env:
#   NS=default            TB 네임스페이스 (웹콘솔 Project 의 ID)
#   INFRA=<infra ID>      비우면 네임스페이스에 Infra 가 하나일 때 그것을 쓴다
#   MEM_PERCENT=90        mem 부하의 목표 메모리 사용률
#   DISK_PERCENT=92       disk 부하의 목표 디스크 사용률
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
[ -n "$TB_USER" ] || die "TB API 계정을 못 읽었습니다 ($TB_CONTAINER 컨테이너 확인, 또는 TB_USER/TB_PASS 지정)"

tb() { curl -s -m 60 -u "$TB_USER:$TB_PASS" -H 'Content-Type: application/json' "$TB_URL$1"; }

if [ -z "${INFRA:-}" ]; then
  ids=$(tb "/ns/$NS/infra?option=id" | python3 -c 'import sys,json; d=json.load(sys.stdin); print(" ".join((d.get("output") or d.get("idList") or [])))' 2>/dev/null)
  [ -n "$ids" ] || die "네임스페이스 $NS 에 Infra 가 없습니다 (NS=<project ID> 지정)"
  [ "$(echo $ids | wc -w)" -eq 1 ] || die "Infra 가 여럿입니다: $ids  -> INFRA=<ID> 로 지정"
  INFRA=$ids
fi

# 노드 목록: id ip port user keyId status
nodes() {
  tb "/ns/$NS/infra/$INFRA" | python3 -c '
import sys, json
d = json.load(sys.stdin)
for v in d.get("node") or d.get("vm") or []:
    print(v.get("id"), v.get("publicIP") or "-", v.get("sshPort") or 22, v.get("vmUserName") or v.get("nodeUserName") or "cb-user", v.get("sshKeyId") or "-", v.get("status") or "-")'
}

KEYDIR=$(mktemp -d); chmod 700 "$KEYDIR"; trap 'rm -rf "$KEYDIR"' EXIT
keyfile() {
  local k=$KEYDIR/$1
  if [ ! -s "$k" ]; then
    tb "/ns/$NS/resources/sshKey/$1" | python3 -c 'import sys,json; print(json.load(sys.stdin).get("privateKey",""))' > "$k"
    chmod 600 "$k"
    [ -s "$k" ] && [ "$(wc -c < "$k")" -gt 50 ] || die "SSH 키 $1 를 못 받았습니다"
  fi
  echo "$k"
}

# targets <노드|all> -> "id ip port user keyId" 줄들
targets() {
  local want=$1
  nodes | while read -r id ip port user key st; do
    [ "$want" = all ] || [ "$want" = "$id" ] || continue
    [ "$ip" != "-" ] || { echo "SKIP $id: 공인 IP 없음" >&2; continue; }
    echo "$id $ip $port $user $key"
  done
}

rsh() { # rsh ip port user key cmd
  timeout "${SSH_TIMEOUT:-120}" ssh -n -i "$(keyfile "$4")" -p "$2" -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null \
    -o LogLevel=ERROR -o ConnectTimeout=15 "$3@$1" "$5"
}

ENSURE='command -v stress-ng >/dev/null || { for i in $(seq 1 30); do sudo fuser /var/lib/dpkg/lock-frontend >/dev/null 2>&1 || break; sleep 5; done; sudo apt-get update -qq >/dev/null; sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -qq stress-ng >/dev/null; }; command -v stress-ng >/dev/null || { echo "stress-ng 설치 실패"; exit 1; }'

STATUS='printf "cpu %s%%  mem %s%%  disk %s  stress-ng %s  fill %s\n" \
  "$(top -bn2 -d1 | grep "^%Cpu" | tail -1 | sed "s/.*, *\([0-9.]*\) *id.*/\1/" | awk "{printf \"%.0f\", 100-\$1}")" \
  "$(free | awk "/Mem:/{printf \"%.0f\", (\$2-\$7)/\$2*100}")" \
  "$(df -P / | awk "NR==2{print \$5}")" \
  "$(pgrep -c stress-ng || true)" \
  "$( [ -e '$FILL' ] && echo yes || echo no )"'

run() { # run <action> <node|all> [sec]
  local act=$1 want=${2:-}; local sec=${3:-300}
  [ -n "$want" ] || die "노드 ID 또는 all 을 주세요 (./load.sh list)"
  local cmd
  case $act in
    cpu)  cmd="$ENSURE; sudo nohup stress-ng --cpu 0 --cpu-load 100 --timeout ${sec}s >/dev/null 2>&1 & echo \"CPU 부하 시작 ${sec}s\"" ;;
    mem)  cmd="$ENSURE; t=\$(free -m | awk '/Mem:/{print \$2}'); u=\$(free -m | awk '/Mem:/{print \$2-\$7}'); m=\$(( t*$MEM_PERCENT/100 - u )); [ \$m -gt 64 ] || { echo \"이미 ${MEM_PERCENT}% 이상\"; exit 0; }; sudo nohup stress-ng --vm 1 --vm-bytes \${m}M --vm-keep --timeout ${sec}s >/dev/null 2>&1 & echo \"메모리 \${m}MB 점유 시작 ${sec}s (목표 ${MEM_PERCENT}%)\"" ;;
    disk) cmd="read sz av <<<\$(df -Pk / | awk 'NR==2{print \$2, \$4}'); used=\$(( sz-av )); need=\$(( sz*$DISK_PERCENT/100 - used )); [ \$need -gt 0 ] || { echo \"이미 ${DISK_PERCENT}% 이상\"; exit 0; }; sudo fallocate -l \${need}K $FILL || exit 1; sudo nohup sh -c 'echo \$\$ > $FILL.pid; sleep ${sec}; rm -f $FILL $FILL.pid' >/dev/null 2>&1 & echo \"디스크 \$(( need/1024 ))MB 채움 ${sec}s (목표 ${DISK_PERCENT}%)\"" ;;
    stop) cmd="sudo pkill -x stress-ng; [ -s $FILL.pid ] && sudo pkill -P \$(cat $FILL.pid) 2>/dev/null; [ -s $FILL.pid ] && sudo kill \$(cat $FILL.pid) 2>/dev/null; sudo rm -f $FILL $FILL.pid; echo 중지" ;;
    status) cmd="$STATUS" ;;
    *) die "알 수 없는 동작: $act" ;;
  esac
  local found=0
  while read -r id ip port user key; do
    found=1
    printf '%-16s %-16s ' "$id" "$ip"
    rsh "$ip" "$port" "$user" "$key" "$cmd" 2>&1 | tail -1
  done < <(targets "$want")
  [ $found -eq 1 ] || die "노드 $want 가 Infra $INFRA 에 없습니다 (./load.sh list)"
}

case ${1:-} in
  list) echo "NS=$NS INFRA=$INFRA"; printf '%-16s %-16s %s\n' NODE PUBLIC_IP STATUS; nodes | awk '{printf "%-16s %-16s %s\n", $1, $2, $6}' ;;
  cpu|mem|disk|stop|status) run "$@" ;;
  ssh) read -r id ip port user key < <(targets "${2:-}") || die "노드를 주세요"; ssh -i "$(keyfile "$key")" -p "$port" -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -o LogLevel=ERROR "$user@$ip" ;;
  *) sed -n '2,22p' "$0"; exit 1 ;;
esac
