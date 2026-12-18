#!/bin/zsh
# LaunchAgent and WorkBuddy entry point. Keep the existing flags and repo override.
set -eu
export PATH="/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"
export GIT_TERMINAL_PROMPT=0
exec python3 "${0:A:h}/autocommit.py" "$@"
