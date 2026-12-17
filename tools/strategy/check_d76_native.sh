#!/bin/bash
# Requires a real Apple GPU, an ANGLE EGL/GLES dylib pair and existing Kotlin
# debug classes (./gradlew :app:compileDebugKotlin). Uses only synthetic input.
set -euo pipefail
cd "$(dirname "$0")/../.."
d="${1:?provide a new/empty output directory}"
angle="${ANGLE_LIBS:?directory containing libEGL.dylib and libGLESv2.dylib}"
headers="${GLES_HEADERS:?include directory containing EGL, GLES3, KHR}"
kotlin="${KOTLIN_STDLIB_JAR:?Gradle kotlin-stdlib jar used to build this version}"
mkdir -p "$d"; d="$(cd "$d" && pwd)"
test -z "$(ls -A "$d")" || { echo "Output directory is not empty" >&2; exit 1; }
python3 tools/strategy/d76.py --check
python3 tools/strategy/check_d76_values.py make "$d"
"${JAVA_HOME:+$JAVA_HOME/bin/}java" -cp "app/build/tmp/kotlin-classes/debug:app/src/main/resources:$kotlin" \
  tools/strategy/PrintD76Shader.java > "$d/production.frag"
swiftc -O tools/strategy/D76MetalProbe.swift -o "$d/metal-check"
"$d/metal-check" "$d/wedge.f32" "$d/metal"
"${CXX:-clang++}" -std=c++17 -O2 -I"$headers" tools/strategy/D76GlesProbe.cpp -L"$angle" \
  -lEGL -lGLESv2 -Wl,-rpath,"$angle" -o "$d/gles-check"
(cd "$angle"; "$d/gles-check" "$d/production.frag" "$d/wedge.f32" "$d/gles")
python3 tools/strategy/check_d76_values.py check "$d" | tee "$d/result.txt"

