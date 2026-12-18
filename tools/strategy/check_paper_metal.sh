#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
d="$(mktemp -d)"
trap 'rm -rf "$d"' EXIT
a=app/src/main/assets
cp tools/strategy/MetalPaperAcceptance.swift "$d/main.swift"
swiftc -swift-version 5 -O ios/SilverLab/Engine/EnduraPaper.swift "$d/main.swift" -o "$d/probe"
for pair in endura 2383; do
    python3 tools/strategy/paper_double_oracle.py "$a" "$pair" > "$d/oracle-$pair.json"
    "$d/probe" "$a" "$d/oracle-$pair.json" "$pair"
done
