#!/usr/bin/env bash
# 构建（自动加 build 锁；默认 offline）
#   bash scripts/android/spike2/build.sh spikes/spike2-pdf :app:assembleDebug
#   PB_ONLINE=1 ...  # 需要拉新依赖时
# 项目目录可相对 WT 解析，因此不再依赖调用者当前目录。
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
. "$HERE/env.sh" || { echo "[build] cannot source env.sh: $HERE/env.sh" >&2; exit 4; }

PROJ="${1:-}"; [ -n "$PROJ" ] || { echo "usage: build.sh <projectDir> [gradle tasks...]" >&2; exit 2; }
shift
TASKS=("$@"); [ ${#TASKS[@]} -eq 0 ] && TASKS=(:app:assembleDebug)

pb_require_worktree || exit 4
pb_check_lock_parents || exit 4
[ -x "${GRADLE:-}" ] || { echo "[build] gradle not executable: ${GRADLE:-}" >&2; exit 4; }
[ -d "${JAVA_HOME:-}" ] || { echo "[build] JAVA_HOME not found: ${JAVA_HOME:-}" >&2; exit 4; }
[ -f "$HERE/lock.sh" ] || { echo "[build] lock.sh not found: $HERE/lock.sh" >&2; exit 4; }

# 相对项目名优先按 WT 解析，WT 下没有时才回退当前目录；显式 WT 不被同名 cwd 目录顶掉。
case "$PROJ" in
  /*|[A-Za-z]:/*) ;;
  *) [ -d "$WT/$PROJ" ] && PROJ="$WT/$PROJ" ;;
esac
[ -d "$PROJ" ] || { echo "[build] no such project dir: $PROJ (WT=$WT)" >&2; exit 4; }

ARGS=(--console=plain -q)
[ "${PB_ONLINE:-0}" != "1" ] && ARGS=(--offline "${ARGS[@]}")
ARGS+=("${TASKS[@]}")

cd "$PROJ" || { echo "[build] no such project dir: $PROJ" >&2; exit 4; }
echo "[build] wt=$WT proj=$(pwd) tasks=${TASKS[*]} offline=$([ "${PB_ONLINE:-0}" != "1" ] && echo 1 || echo 0)"
exec bash "$HERE/lock.sh" build "$GRADLE" "${ARGS[@]}"
