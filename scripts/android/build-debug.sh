#!/usr/bin/env bash
# 构建 debug APK（离线 + build 锁），用于离线 E2E（pb_zlib_mirror 钩子 + cleartext 只在 debug 变体）。
# 用法: scripts/android/build-debug.sh [额外 gradle 参数...]
# 输出: android/app/build/outputs/apk/debug/app-debug.apk
# WT 默认由 spike2/env.sh 按脚本位置推导；显式 WT / GRADLE_BIN / 锁路径优先。
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"

. "$ROOT/scripts/android/spike2/env.sh" || { echo "[build] cannot source env.sh" >&2; exit 4; }
export WT="${WT:-$ROOT}"
GRADLE="${GRADLE_BIN:-${GRADLE:-/g/Android/gradle-9.8.2/bin/gradle}}"

pb_require_worktree || exit 4
pb_check_lock_parents || exit 4
[ -x "$GRADLE" ] || { echo "[build] gradle not executable: $GRADLE" >&2; exit 4; }
[ -d "${JAVA_HOME:-}" ] || { echo "[build] JAVA_HOME not found: ${JAVA_HOME:-}" >&2; exit 4; }
[ -f "$ROOT/scripts/android/spike2/lock.sh" ] || { echo "[build] lock.sh not found" >&2; exit 4; }
[ -d "$WT/android" ] || { echo "[build] android dir not found: $WT/android" >&2; exit 4; }

TASKS=(:app:assembleDebug)
cd "$WT/android" || { echo "[build] no android dir: $WT/android" >&2; exit 4; }
echo "[build] debug (offline, build lock) wt=$WT tasks=${TASKS[*]}"
exec bash "$ROOT/scripts/android/spike2/lock.sh" build "$GRADLE" --offline --console=plain "${TASKS[@]}" "$@"
