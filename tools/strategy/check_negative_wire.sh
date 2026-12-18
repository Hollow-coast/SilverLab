#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
d="$(mktemp -d)"
trap 'rm -rf "$d"' EXIT
python3 tools/strategy/negative_wire.py fixture "$d/golden.slneg"
cp tools/strategy/NegativeWireAcceptance.swift "$d/main.swift"
swiftc -O ios/SilverLab/Engine/NegativeArchive.swift "$d/main.swift" -o "$d/negative"
"$d/negative" "$d/golden.slneg"
