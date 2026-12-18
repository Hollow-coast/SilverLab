#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
d="$(mktemp -d)"
trap 'rm -rf "$d"' EXIT
cp tools/strategy/MetalAcceptance.swift "$d/main.swift"
swiftc -O ios/SilverLab/Engine/ReferenceCatalog.swift ios/SilverLab/Engine/Rms48Geometry.swift "$d/main.swift" -o "$d/probe"
"$d/probe"


bash tools/strategy/check_paper_metal.sh
