#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
d="$(mktemp -d)"
trap 'rm -rf "$d"' EXIT
export PYTHONDONTWRITEBYTECODE=1
python3 tools/strategy/rms48_phase_oracle.py fixture "$d/dng"
python3 tools/strategy/rms48_phase_oracle.py fixture-bits "$d/dng" > "$d/bits.json"
python3 tools/strategy/rms48_phase_oracle.py vectors > "$d/vectors.json"
cp tools/strategy/Rms48PhaseAcceptance.swift "$d/main.swift"
swiftc -O ios/SilverLab/Engine/Rms48Phases.swift "$d/main.swift" -o "$d/rms48"
"$d/rms48" "$d/dng" "$d/bits.json" "$d/vectors.json"
python3 tools/strategy/rms48_phase_oracle.py disk > "$d/disk.json"
cat "$d/disk.json"
python3 - "$d/disk.json" <<'PY'
import json,sys
r=json.load(open(sys.argv[1]))
assert r["seeds"]==16 and abs(r["analytic"]-1)<5e-7 and abs(r["mean"]-1)<=.05
PY
