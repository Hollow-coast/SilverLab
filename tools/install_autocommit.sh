#!/bin/zsh
# Installs (or removes) the SilverLab auto-commit LaunchAgent.
#   tools/install_autocommit.sh              # install + start (every 20 s)
#   tools/install_autocommit.sh --uninstall  # stop + remove plist
# Note: some sandboxed/managed macOS sessions refuse launchctl bootstrap (error 5).
# In that case rely on `tools/autocommit.sh --now` at the end of every agent task
# and/or the hourly WorkBuddy automation; the script itself is identical.
set -eu
SCRIPT_DIR="${0:A:h}"
REPO="${SCRIPT_DIR:h}"
LABEL="com.silverlab.autocommit"
PLIST="$HOME/Library/LaunchAgents/$LABEL.plist"
UID_NUM="$(id -u)"

if [[ "${1:-}" == "--uninstall" ]]; then
  launchctl bootout "gui/$UID_NUM/$LABEL" 2>/dev/null || true
  rm -f "$PLIST"
  print "Auto-commit agent removed."
  exit 0
fi

chmod +x "$REPO/tools/autocommit.sh"
mkdir -p "$HOME/Library/LaunchAgents"
cat > "$PLIST" <<PLIST_EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Label</key><string>$LABEL</string>
  <key>ProgramArguments</key>
  <array>
    <string>/bin/zsh</string>
    <string>$REPO/tools/autocommit.sh</string>
  </array>
  <key>StartInterval</key><integer>20</integer>
  <key>RunAtLoad</key><true/>
  <key>ProcessType</key><string>Background</string>
  <key>LowPriorityIO</key><true/>
  <key>StandardOutPath</key><string>/tmp/silverlab-autocommit.out</string>
  <key>StandardErrorPath</key><string>/tmp/silverlab-autocommit.err</string>
</dict>
</plist>
PLIST_EOF

launchctl bootout "gui/$UID_NUM/$LABEL" 2>/dev/null || true
launchctl bootstrap "gui/$UID_NUM" "$PLIST"
launchctl enable "gui/$UID_NUM/$LABEL" 2>/dev/null || true
print "Auto-commit agent installed: $PLIST"
print "Repo: $REPO — checks every 20 s, commits after ${AUTOCOMMIT_QUIET:-45}s of quiet, pushes to origin/main."
