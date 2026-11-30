#!/usr/bin/env bash
# 互斥锁：lock.sh <build|emu> <cmd...>
# build 锁 = gradle；emu 锁 = adb install/am/logcat/dumpsys/screencap
# 环境变量：
#   LOCK_MAX_WAIT  最多等待多少秒（默认：build 40min / emu 25min，超时报 3）
#   LOCK_HOLDER    持有者标签（写进 owner 文件，默认 bench）
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
. "$HERE/env.sh"

usage() { echo "usage: lock.sh <build|emu> <command...>" >&2; exit 2; }
kind="${1:-}"; [ -n "$kind" ] || usage; shift || usage
if [ "$kind" = "status" ]; then
  # 只读状态查询：lock.sh status [build|emu]；FREE 退出 0，BUSY 退出 1
  sel="${1:-all}"; rc=0
  for k in build emu; do
    case "$k" in build) L="$BUILD_LOCK" ;; emu) L="$EMU_LOCK" ;; esac
    if [ "$sel" != "all" ] && [ "$sel" != "$k" ]; then continue; fi
    if [ -d "$L" ]; then
      echo "BUSY|$L|$(cat "$L/owner" 2>/dev/null | tr '\n' ' ')"
      rc=1
    else
      echo "FREE|$L"
    fi
  done
  exit "$rc"
fi
case "$kind" in
  build) LOCK="$BUILD_LOCK"; TTL_MIN=40 ;;
  emu)   LOCK="$EMU_LOCK";   TTL_MIN=25 ;;
  *) usage ;;
esac
[ "$#" -ge 1 ] || usage

# 锁父目录缺失/不可写时，mkdir 会一直失败；必须在进入等待循环前 fail fast。
if [ -z "$LOCK" ]; then
  echo "[lock] 锁路径为空；拒绝进入等待" >&2
  exit 4
fi
LOCK_PARENT="$(dirname -- "$LOCK")"
if [ ! -d "$LOCK_PARENT" ]; then
  echo "[lock] 锁父目录不存在：$LOCK_PARENT（锁：$LOCK）；拒绝进入等待，请先创建并确保可写" >&2
  exit 4
fi
if [ ! -w "$LOCK_PARENT" ]; then
  echo "[lock] 锁父目录不可写：$LOCK_PARENT（锁：$LOCK）；拒绝进入等待" >&2
  exit 4
fi
if [ -e "$LOCK" ] && [ ! -d "$LOCK" ]; then
  echo "[lock] 锁路径已存在但不是目录：$LOCK；拒绝进入等待" >&2
  exit 4
fi

MAX_WAIT="${LOCK_MAX_WAIT:-$((TTL_MIN * 60))}"
HOLDER="${LOCK_HOLDER:-bench}"

deadline=$(( $(date +%s) + MAX_WAIT ))
waited=0
while ! mkdir "$LOCK" 2>/dev/null; do
  # 陈旧锁自愈：owner pid 已死，或锁龄超过 TTL，则强制回收（避免死进程把所有人卡到超时）
  if [ -f "$LOCK/owner" ]; then
    opid=$(sed -n 's/^pid=\([0-9][0-9]*\).*/\1/p' "$LOCK/owner" 2>/dev/null | head -1)
    if [ -n "$opid" ] && ! kill -0 "$opid" 2>/dev/null; then
      echo "[lock] stale lock detected (pid=$opid dead) -> breaking $LOCK"
      rm -rf "$LOCK" 2>/dev/null
      continue
    fi
  fi
  if [ -d "$LOCK" ]; then
    age=$(( $(date +%s) - $(stat -c %Y "$LOCK" 2>/dev/null || date +%s) ))
    if [ "$age" -gt $((TTL_MIN * 60)) ]; then
      echo "[lock] stale lock detected (age ${age}s > TTL) -> breaking $LOCK"
      rm -rf "$LOCK" 2>/dev/null
      continue
    fi
  fi
  if [ "$waited" -eq 0 ]; then
    echo "[lock] $LOCK busy ($(cat "$LOCK/owner" 2>/dev/null | tr '\n' ' ')) -> waiting (max ${MAX_WAIT}s)"
  fi
  if [ "$(date +%s)" -ge "$deadline" ]; then
    echo "[lock] TIMEOUT: $LOCK still held after ${MAX_WAIT}s; owner=$(cat "$LOCK/owner" 2>/dev/null | tr '\n' ' ')" >&2
    exit 3
  fi
  sleep 2; waited=$((waited + 1))
done
printf 'pid=%s holder=%s at=%s cmd=%s cwd=%s\n' "$$" "$HOLDER" "$(date -Iseconds)" "$kind" "$(pwd)" > "$LOCK/owner"
trap 'rm -rf "$LOCK"' EXIT INT TERM HUP
"$@"
