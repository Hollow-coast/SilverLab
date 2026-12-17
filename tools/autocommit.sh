#!/bin/zsh
# SilverLab auto-commit agent.
# Commits a quiet working tree on `main` and pushes it to origin; GitHub Actions CI
# then runs unit tests and builds debug/release APKs for the new commit.
#
# Usage:  tools/autocommit.sh            # scheduled run (waits 45 s of quiet)
#         tools/autocommit.sh --now      # commit immediately (call at end of an agent task)
#         tools/autocommit.sh --dry-run  # show what would be committed
# Pause:  touch .git/autocommit.pause     Resume: rm .git/autocommit.pause
# Log:    .git/autocommit.log             Heartbeat: .git/autocommit.heartbeat
set -u
export PATH="/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"
export GIT_TERMINAL_PROMPT=0

SCRIPT_DIR="${0:A:h}"
REPO="${SILVERLAB_REPO:-${SCRIPT_DIR:h}}"
cd "$REPO" || exit 0
GIT_DIR_ABS="$(git rev-parse --git-dir 2>/dev/null)" || exit 0
[[ "$GIT_DIR_ABS" != /* ]] && GIT_DIR_ABS="$REPO/$GIT_DIR_ABS"
LOG="$GIT_DIR_ABS/autocommit.log"
HEARTBEAT="$GIT_DIR_ABS/autocommit.heartbeat"
QUIET_SECONDS="${AUTOCOMMIT_QUIET:-45}"
MAX_FILE_BYTES=20971520
DRY_RUN=0
for arg in "$@"; do
  case "$arg" in
    --dry-run) DRY_RUN=1 ;;
    --now) QUIET_SECONDS=0 ;;
  esac
done

date '+%s' > "$HEARTBEAT"

log() { print -r -- "[$(date '+%Y-%m-%d %H:%M:%S')] $*" >> "$LOG"; }

[[ -e "$GIT_DIR_ABS/autocommit.pause" ]] && exit 0

# Never interfere with an ongoing git operation or a stale index lock.
for f in index.lock MERGE_HEAD REBASE_HEAD CHERRY_PICK_HEAD REVERT_HEAD BISECT_LOG rebase-merge rebase-apply; do
  [[ -e "$GIT_DIR_ABS/$f" ]] && exit 0
done

BRANCH="$(git symbolic-ref --short -q HEAD)" || exit 0
[[ "$BRANCH" == "main" ]] || exit 0

STATUS="$(git -c core.quotepath=false status --porcelain --untracked-files=all 2>/dev/null)" || exit 0
[[ -z "$STATUS" ]] && exit 0

# One instance at a time (a stale lock older than 120 s is dropped).
LOCK="$GIT_DIR_ABS/autocommit.lock"
if ! mkdir "$LOCK" 2>/dev/null; then
  lock_mtime=$(stat -f %m "$LOCK" 2>/dev/null || echo 0)
  if (( $(date +%s) - lock_mtime > 120 )); then
    rmdir "$LOCK" 2>/dev/null
    mkdir "$LOCK" 2>/dev/null || exit 0
  else
    exit 0
  fi
fi
trap 'rmdir "$LOCK" 2>/dev/null' EXIT

now=$(date +%s)
newest=0
paths=()
while IFS= read -r line; do
  [[ -z "$line" ]] && continue
  p="${line[4,-1]}"
  [[ "$p" == *" -> "* ]] && p="${p##* -> }"
  [[ "$p" == \"*\" ]] && p="${p[2,-2]}"
  case "$p" in
    keystore.properties|*.jks|*.keystore|.env|.env.*)
      log "SKIP: secret-like path in working tree: $p"; exit 0 ;;
  esac
  [[ -e "$p" ]] || continue
  if [[ -f "$p" ]]; then
    size=$(stat -f %z "$p" 2>/dev/null || echo 0)
    if (( size > MAX_FILE_BYTES )); then
      log "SKIP: file larger than 20 MB: $p ($size bytes)"; exit 0
    fi
    m=$(stat -f %m "$p" 2>/dev/null || echo 0)
    (( m > newest )) && newest=$m
  fi
  paths+=("$p")
done <<< "$STATUS"

# Debounce: let editors/agents finish writing before committing.
if (( QUIET_SECONDS > 0 && now - newest < QUIET_SECONDS )); then
  exit 0
fi

count=${#paths[@]}
if (( DRY_RUN )); then
  print -r -- "DRY-RUN: would commit $count path(s): ${paths[*]:0:8}"
  exit 0
fi

git add -A || { log "ERROR: git add failed"; exit 1; }
git diff --cached --quiet && exit 0

files="$(git diff --cached --name-only)"
count=$(print -r -- "$files" | grep -c .)
subject="$(print -r -- "$files" | head -n 3 | tr '\n' ' ' | cut -c1-58)"
[[ $count -gt 3 ]] && subject="$subject (+$((count - 3)) more)"
body="$(print -r -- "$files" | head -n 25)"
stamp="$(date '+%Y-%m-%d %H:%M')"
git commit -q -m "auto: $subject" -m "$body" -m "Auto-committed by tools/autocommit.sh at $stamp ($count file(s))." || { log "ERROR: git commit failed"; exit 1; }
hash="$(git rev-parse --short HEAD)"

if git -c http.lowSpeedLimit=1000 -c http.lowSpeedTime=30 push -q origin HEAD:main 2>>"$LOG"; then
  log "pushed $hash ($count files): $subject"
else
  log "ERROR: push failed for $hash (commit kept locally): $subject"
fi
