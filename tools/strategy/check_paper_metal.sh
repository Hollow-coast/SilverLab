#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
d="$(mktemp -d)"
trap 'rm -rf "$d"' EXIT
a=app/src/main/assets
python3 tools/strategy/paper_double_oracle.py "$a" > "$d/oracle.json"
cp tools/strategy/MetalPaperAcceptance.swift "$d/main.swift"
swiftc -O ios/SilverLab/Engine/EnduraPaper.swift "$d/main.swift" -o "$d/probe"
"$d/probe" "$a" "$d/oracle.json"
