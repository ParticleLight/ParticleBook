#!/usr/bin/env bash
# Spike2 共用环境（source 用）；路径与设备坐标唯一来源
# 工作树根从本文件位置推导（scripts/android/spike2 -> 仓库根），不再硬编码盘符；
# 显式 WT / BUILD_LOCK / EMU_LOCK 环境变量仍优先。
_PB_ENV_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" >/dev/null 2>&1 && pwd)"
_PB_DEFAULT_WT=""
if [ -n "$_PB_ENV_DIR" ]; then
  _PB_DEFAULT_WT="$(cd -- "$_PB_ENV_DIR/../../.." >/dev/null 2>&1 && pwd)"
fi

export SDK="${SDK:-/g/Android/sdk}"
export ADB="${ADB:-$SDK/platform-tools/adb.exe}"
export SERIAL="${SERIAL:-emulator-5554}"
# Gradle 9 是 AGP 9 的硬要求（AGP 9.5 起 Kotlin 支持内建）；旧分支复现请显式设置 GRADLE。
export GRADLE="${GRADLE:-/g/Android/gradle-9.8.2/bin/gradle}"
export GRADLE_USER_HOME="${GRADLE_USER_HOME:-/g/Android/gradle-home}"
export JAVA_HOME="${JAVA_HOME:-/c/Program Files/Microsoft/JDK21}"
export WT="${WT:-$_PB_DEFAULT_WT}"
# 锁默认放工作区，避免 G: 盘切换/清理后 mkdir 失败卡到 TTL；显式 BUILD_LOCK/EMU_LOCK 仍优先。
export BUILD_LOCK="${BUILD_LOCK:-/d/VScode/Read/.agents/tmp/pb-build.lock}"
export EMU_LOCK="${EMU_LOCK:-/d/VScode/Read/.agents/tmp/pb-emu.lock}"
export RESULT_DIR="${RESULT_DIR:-${WT:+$WT/spikes/spike2-results}}"
unset _PB_ENV_DIR _PB_DEFAULT_WT

adb_() { "$ADB" -s "$SERIAL" "$@"; }

# 等待设备回到 device 状态（adb server 重启后模拟器需要几秒重连）
wait_device() {
  local i=0
  while [ "$i" -lt 60 ]; do
    if [ "$("$ADB" -s "$SERIAL" get-state 2>/dev/null)" = "device" ]; then return 0; fi
    "$ADB" start-server >/dev/null 2>&1
    # 20:23 事故：模拟器进程在跑但 adb 显示 offline，单靠 start-server 不够，必须 reconnect offline
    if "$ADB" devices 2>/dev/null | grep -qE "^$SERIAL[[:space:]]+offline"; then
      "$ADB" reconnect offline >/dev/null 2>&1 || true
    fi
    sleep 1; i=$((i + 1))
  done
  echo "[env] device $SERIAL not ready after 45s" >&2
  return 1
}

# 调用方在真正进入 lock.sh 前调用：WT 缺失/盘符迁移时立即失败，而不是等到锁超时。
pb_require_worktree() {
  [ -n "${WT:-}" ] || { echo "[env] WT unresolved; set WT to the worktree root" >&2; return 1; }
  [ -d "$WT" ] || { echo "[env] WT not found: $WT" >&2; return 1; }
}

# 调用方预检；lock.sh 自身也会在父目录缺失/不可写时 fail-fast（exit 4）。
pb_check_lock_parents() {
  local lock parent
  for lock in "${BUILD_LOCK:-}" "${EMU_LOCK:-}"; do
    [ -n "$lock" ] || { echo "[env] empty lock path" >&2; return 1; }
    parent="$(dirname -- "$lock")"
    [ -d "$parent" ] || { echo "[env] lock parent missing: $parent (lock=$lock)" >&2; return 1; }
    [ -w "$parent" ] || { echo "[env] lock parent not writable: $parent" >&2; return 1; }
    if [ -e "$lock" ] && [ ! -d "$lock" ]; then
      echo "[env] lock path exists but is not a directory: $lock" >&2
      return 1
    fi
  done
}

now_ms() { date +%s%3N; }
