#!/bin/bash
# Uses an installed iOS runtime, creates/deletes only its own disposable simulator.
# Output directory must be new or empty. No user photos, accounts, signing or uploads.
set -euo pipefail
cd "$(dirname "$0")/../.."
out="${1:?pass an empty output directory}"
mkdir -p "$out"; out="$(cd "$out" && pwd)"
test -z "$(ls -A "$out")" || { echo "Output directory is not empty" >&2; exit 1; }
d="$(mktemp -d)"; udid=""
cleanup(){ if [[ -n "$udid" ]]; then xcrun simctl shutdown "$udid" >/dev/null 2>&1 || true; xcrun simctl delete "$udid" >/dev/null || true; fi; rm -rf "$d"; }
trap cleanup EXIT

# A byte-exact dismissal marker is mandatory, even when the host is slow.
wait_for_panel_close() {
  local marker="$1" destination="$2" expected="$3" i
  for ((i=0;i<40;i++)); do
    [[ -s "$marker" ]] && break
    sleep 1
  done
  if [[ ! -s "$marker" ]]; then
    echo "Missing $expected close marker after 40s: $marker" >&2
    return 1
  fi
  cp "$marker" "$destination"
  if [[ "$(cat "$destination")" != "$expected" ]]; then
    echo "Unexpected close marker in $destination (expected $expected)" >&2
    return 1
  fi
}
xcrun simctl list devices available -j >"$d/devices.json"
read -r runtime devtype < <(python3 - "$d/devices.json" <<'PY'
import json,re,sys
all=json.load(open(sys.argv[1]))['devices']
for key in sorted((k for k in all if 'SimRuntime.iOS-' in k),key=lambda k:tuple(map(int,re.findall(r'\d+',k))),reverse=True):
    for dev in all[key]:
        if dev.get("isAvailable") and dev.get("name","").startswith("iPhone") and dev.get("deviceTypeIdentifier"):
            print(key,dev["deviceTypeIdentifier"]); sys.exit(0)
sys.exit("No supported iPhone simulator/runtime installed")
PY
)
udid="$(xcrun simctl create "SilverLab-Scientific-Smoke-$$" "$devtype" "$runtime")"
xcrun simctl boot "$udid"
xcodebuild -project ios/SilverLab.xcodeproj -scheme SilverLab -configuration Debug -destination "id=$udid" -derivedDataPath "$d/build" CODE_SIGNING_ALLOWED=NO build
xcrun simctl bootstatus "$udid" -b
bid=com.silverlab.film.ios
xcrun simctl install "$udid" "$d/build/Build/Products/Debug-iphonesimulator/SilverLab.app"
docs="$(xcrun simctl get_app_container "$udid" "$bid" data)/Documents"
mkdir -p "$docs"
python3 - "$docs/sl-fixture.png" <<'PY'
import sys,zlib,struct
def chunk(name,data): return struct.pack('>I',len(data))+name+data+struct.pack('>I',zlib.crc32(name+data))
w,h=1728,256
data=b''.join(b'\0'+bytes(min(230,28+118*x//w+64*((x//40+y//40)%2)+18*c) for x in range(w) for c in range(3)) for y in range(h))
open(sys.argv[1],'wb').write(b'\x89PNG\r\n\x1a\n'+chunk(b'IHDR',struct.pack('>IIBBBBB',w,h,8,2,0,0,0))+chunk(b'IDAT',zlib.compress(data))+chunk(b'IEND',b''))
PY
python3 tools/strategy/hp5_fixture.py "$docs" --single ten-seconds
python3 - "$docs/hp5-ten-seconds.dng" "$docs/sl-rms48-rotated.dng" <<'PY_ROTATE'
from pathlib import Path
import struct, sys
b=bytearray(Path(sys.argv[1]).read_bytes())
assert b[:2] == b"II"
at=struct.unpack_from("<I", b, 4)[0]
n=struct.unpack_from("<H", b, at)[0]
matches=[at+2+12*i+8 for i in range(n)
         if struct.unpack_from("<HHI",b,at+2+i*12)==(274,3,1)]
assert len(matches)==1 and struct.unpack_from("<H",b,matches[0])[0]==1
struct.pack_into("<H",b,matches[0],6)
Path(sys.argv[2]).write_bytes(b)
PY_ROTATE
python3 tools/strategy/ptc_fixture.py "$docs/c05" --metadata-only
PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/paper_fixture.py "$docs/sl-paper-color.dng"
PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/rms48_phase_oracle.py fixture "$docs/phase"
python3 tools/strategy/hp5_fixture.py "$docs/phase" --single multi
xcrun simctl launch "$udid" "$bid" --silverlab-smoke
for ((i=0;i<100;i++)); do test -s "$docs/sl-result.txt" && break; sleep 1; done
cp "$docs/sl-result.txt" "$out/status.txt"
status="$(cat "$out/status.txt")"
if [[ "$status" == IMPORTED_RENDERED ]]; then
    for ((i=0;i<25;i++)); do test -s "$docs/sl-paper-ui.txt" && break; sleep 1; done
    cp "$docs/sl-paper-ui.txt" "$out/paper-ui.txt"
fi
xcrun simctl io "$udid" screenshot "$out/darkroom.png"
if [[ -f "$docs/sl-c05-noise.txt" ]]; then cp "$docs/sl-c05-noise.txt" "$out/c05-noise.txt"; fi
case "$status" in
  IMPORTED_RENDERED)
    # Before any other smoke launch can ask for camera permission, exercise RAW
    # panels in the same disposable simulator. The existing generic smoke flag
    # suppresses initial AVCapture; the more specific RAW branch takes precedence.
    PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/ios_raw_code_fixture.py fixtures "$docs"
    PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/ios_sof3_fixture.py fixtures "$docs"
    cp "$docs/sl-m14-oracle.json" "$docs/sl-m16-oracle.json" "$out/"
    swiftc tools/strategy/CheckSOF3Preview.swift -o "$d/so-framework-check"
    for variant in rggb bggr denied m16-native12 m16-plain12 m16-native16 m16-plain16 m16-incomplete m16-multi; do
      # Markers are per launch, written by the real visible RAW panel and dismiss handler.
      rm -f "$docs/sl-m14-visible-levels.json" "$docs/sl-m14-close.mock" "$docs/sl-m14-closed.txt" "$docs/sl-m14-import-error.txt" "$docs/sl-m16-full.png" "$docs/sl-m16-owned.txt"
      xcrun simctl terminate "$udid" "$bid"
      xcrun simctl launch "$udid" "$bid" --silverlab-smoke --silverlab-raw-levels-smoke "$variant"
      for ((i=0;i<70;i++)); do
        test -s "$docs/sl-m14-visible-levels.json" && break
        if [[ -s "$docs/sl-m14-import-error.txt" ]]; then cat "$docs/sl-m14-import-error.txt" >&2; exit 1; fi
        sleep 1
      done
      if [[ ! -s "$docs/sl-m14-visible-levels.json" ]]; then
        echo "Missing visible RAW levels for $variant" >&2; exit 1
      fi
      panel=ready
      case "$variant" in denied|m16-incomplete|m16-multi) panel=refused;; esac
      prefix="sl-m14-$variant"
      if [[ "$variant" == m16-* ]]; then prefix="sl-$variant"; fi
      # Freeze the appearance, then release the visible sheet before host OCR
      # or numerical verification. Both checks still use this launch's evidence.
      xcrun simctl io "$udid" screenshot "$out/$prefix-panel.png"
      touch "$docs/sl-m14-close.mock"
      cp "$docs/sl-m14-visible-levels.json" "$out/$prefix-visible.json"
      if [[ "$variant" == m16-* ]]; then
        mode=${variant#m16-}
        cp "$docs/sl-m16-full.png" "$out/$prefix-full.png"
        cp "$docs/sl-m16-owned.txt" "$out/$prefix-owned.txt"
        cp "$docs/$prefix.dng" "$out/$prefix.dng"
        PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/ios_sof3_fixture.py verify "$out/sl-m16-oracle.json" \
          "$out/$prefix-visible.json" "$out/$prefix-owned.txt" "$mode" | tee "$out/$prefix-proof.txt"
      else
        PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/ios_raw_code_fixture.py verify \
          "$out/sl-m14-oracle.json" "$out/$prefix-visible.json" "$variant" | tee "$out/$prefix-proof.txt"
      fi
      "$d/so-framework-check" panel "$out/$prefix-panel.png" "$panel" | tee "$out/$prefix-screen-proof.txt"
      wait_for_panel_close "$docs/sl-m14-closed.txt" "$out/$prefix-closed.txt" RAW_LEVELS_CLOSED_UNCHANGED
    done
    for precision in 12 16; do
      "$d/so-framework-check" pair "$out/sl-m16-native$precision-full.png" "$out/sl-m16-plain$precision-full.png" \
        | tee "$out/sl-m16-$precision-bits-render-proof.txt"
    done
    # iOS C08: the existing RAW panel runs the same button action only in this
    # launch-specific debug route. Close and reopen against the same Files identity.
    PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/ios_sfr_fixture.py fixtures "$docs"
    cp "$docs/sl-m18-oracle.json" "$out/"
    for mode in vertical sharp black flat; do
      prefix="sl-m18-$mode"
      rm -f "$docs/sl-m18-error.txt" "$docs/sl-m18-full.png" "$docs/sl-m18-owned.txt" \
        "$docs"/sl-m18-r{1,2}-{visible.json,close.mock,closed.txt}
      xcrun simctl terminate "$udid" "$bid"
      xcrun simctl launch "$udid" "$bid" --silverlab-smoke --silverlab-sfr-smoke "$mode"
      for round in 1 2; do
        run_marker="sl-m18-r$round"
        for ((i=0;i<70;i++)); do
          test -s "$docs/$run_marker-visible.json" && break
          if [[ -s "$docs/sl-m18-error.txt" ]]; then cat "$docs/sl-m18-error.txt" >&2; exit 1; fi
          sleep 1
        done
        if [[ ! -s "$docs/$run_marker-visible.json" ]]; then
          echo "Missing visible SFR panel for $mode round $round" >&2; exit 1
        fi
        if [[ "$round" == 1 ]]; then
          panel=ready
          case "$mode" in sharp) panel=no-crossing;; black|flat) panel=refused;; esac
          xcrun simctl io "$udid" screenshot "$out/$prefix-panel.png"
        fi
        touch "$docs/$run_marker-close.mock"
        cp "$docs/$run_marker-visible.json" "$out/$prefix-r$round-visible.json"
        cp "$docs/sl-m18-owned.txt" "$out/$prefix-owned.txt"
        PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/ios_sfr_fixture.py verify "$out/sl-m18-oracle.json" \
          "$out/$prefix-r$round-visible.json" "$out/$prefix-owned.txt" "$mode" | tee "$out/$prefix-r$round-proof.txt"
        if [[ "$round" == 1 ]]; then
          "$d/so-framework-check" sfr-panel "$out/$prefix-panel.png" "$panel" | tee "$out/$prefix-screen-proof.txt"
        fi
        wait_for_panel_close "$docs/$run_marker-closed.txt" "$out/$prefix-r$round-closed.txt" SFR_CLOSED_UNCHANGED
      done
      cmp "$out/$prefix-r1-visible.json" "$out/$prefix-r2-visible.json"
      cp "$docs/sl-m18-full.png" "$out/$prefix-full.png"
      cp "$docs/$prefix.dng" "$out/"
      expected=371x333
      case "$mode" in sharp|black) expected=333x371;; esac
      "$d/so-framework-check" sfr-raster "$out/$prefix-full.png" "$expected" | tee "$out/$prefix-render-proof.txt"
    done
    # Run before any legacy launch can show the system camera permission prompt.
    # Open the same negative viewer via the production Files importer. The
    # Debug launch calls the same report action as the app button.
    PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/ios_density_roi_fixture.py fixtures "$docs"
    for mode in odd mixed too-small corrupt; do
      prefix="sl-m20-$mode"
      rm -f "$docs"/sl-m20-{visible.json,close.mock,closed.txt,gray16.png,rejected.txt,error.txt}
      cp "$docs/$prefix.slneg" "$out/$prefix.slneg"
      xcrun simctl terminate "$udid" "$bid"
      xcrun simctl launch "$udid" "$bid" --silverlab-smoke --silverlab-negative-density-smoke "$mode"
      expected="$docs/sl-m20-visible.json"
      if [[ "$mode" == corrupt ]]; then expected="$docs/sl-m20-rejected.txt"; fi
      for ((i=0;i<60;i++)); do
        if [[ -s "$docs/sl-m20-error.txt" ]]; then cat "$docs/sl-m20-error.txt" >&2; exit 1; fi
        [[ -s "$expected" ]] && break
        sleep 1
      done
      if [[ ! -s "$expected" ]]; then echo "Missing Files density result: $mode" >&2; exit 1; fi
      if [[ "$mode" == corrupt ]]; then
        cp "$expected" "$out/$prefix-rejected.txt"
        test ! -e "$docs/sl-m20-visible.json"
        test ! -e "$docs/sl-m20-closed.txt"
        test ! -e "$docs/sl-m20-gray16.png"
      else
        xcrun simctl io "$udid" screenshot "$out/$prefix-panel.png"
        touch "$docs/sl-m20-close.mock"
        cp "$expected" "$out/$prefix-visible.json"
        PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/ios_density_roi_fixture.py verify "$mode" "$out/$prefix.slneg" "$out/$prefix-visible.json" | tee "$out/$prefix-proof.txt"
        "$d/so-framework-check" density-panel "$out/$prefix-panel.png" "$mode" | tee "$out/$prefix-screen-proof.txt"
        wait_for_panel_close "$docs/sl-m20-closed.txt" "$out/$prefix-closed.txt" DENSITY_CLOSED_UNCHANGED
        cp "$docs/sl-m20-gray16.png" "$out/$prefix-gray16.png"
      fi
      cmp "$docs/$prefix.slneg" "$out/$prefix.slneg"
    done
    PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/ios_density_roi_fixture.py verify-files "$out" | tee "$out/sl-m20-gray16-proof.txt"
    # Same app presentation and read-only action, using synthetic B from this
    # disposable container instead of a manual system picker interaction.
    PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/ios_ptc_pair_fixture.py fixtures "$docs"
    cp "$docs/sl-m22-oracle.json" "$out/"
    for mode in flat swap mismatch duplicate clip; do
      prefix="sl-m22-$mode"
      cp "$docs/sl-m22-A-$mode.dng" "$docs/sl-m22-B-$mode.dng" "$out/"
      rm -f "$docs"/sl-m22-r{1,2}-{visible.json,close.mock,closed.txt} "$docs"/sl-m22-{full.png,owned-A.txt,error.txt}
      xcrun simctl terminate "$udid" "$bid"
      xcrun simctl launch "$udid" "$bid" --silverlab-smoke --silverlab-ptc-pair-smoke "$mode"
      rounds=(1)
      if [[ "$mode" == flat ]]; then rounds=(1 2); fi
      for round in "${rounds[@]}"; do
        r="sl-m22-r$round"
        for ((i=0;i<70;i++)); do
          if [[ -s "$docs/sl-m22-error.txt" ]]; then cat "$docs/sl-m22-error.txt" >&2; exit 1; fi
          [[ -s "$docs/$r-visible.json" ]] && break
          sleep 1
        done
        if [[ ! -s "$docs/$r-visible.json" ]]; then
          echo "Missing visible PTC report for $mode round $round" >&2; exit 1
        fi
        if [[ "$round" == 1 ]]; then xcrun simctl io "$udid" screenshot "$out/$prefix-panel.png"; fi
        touch "$docs/$r-close.mock"
        cp "$docs/$r-visible.json" "$out/$prefix-r$round-visible.json"
        cp "$docs/sl-m22-owned-A.txt" "$out/$prefix-owned-A.txt"
        PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/ios_ptc_pair_fixture.py verify "$out/sl-m22-oracle.json" "$mode" "$out/$prefix-r$round-visible.json" "$out/$prefix-owned-A.txt" | tee "$out/$prefix-r$round-proof.txt"
        if [[ "$round" == 1 ]]; then
          "$d/so-framework-check" ptc-panel "$out/$prefix-panel.png" "$mode" | tee "$out/$prefix-screen-proof.txt"
        fi
        wait_for_panel_close "$docs/$r-closed.txt" "$out/$prefix-r$round-closed.txt" PTC_PAIR_CLOSED_UNCHANGED
      done
      if [[ "$mode" == flat ]]; then cmp "$out/$prefix-r1-visible.json" "$out/$prefix-r2-visible.json"; fi
      cp "$docs/sl-m22-full.png" "$out/$prefix-full.png"
      "$d/so-framework-check" sfr-raster "$out/$prefix-full.png" 371x333 | tee "$out/$prefix-render-proof.txt"
      cmp "$docs/sl-m22-A-$mode.dng" "$out/sl-m22-A-$mode.dng"
      cmp "$docs/sl-m22-B-$mode.dng" "$out/sl-m22-B-$mode.dng"
    done
    # M24: the production Files importer and verified compact source must
    # complete before the explicit debug action; all earlier smoke stays intact.
    PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/ios_lossless_sfr_fixture.py fixtures "$docs"
    swiftc -swift-version 5 -D DEBUG -O -parse-as-library ios/SilverLab/Engine/{BayerCodeLevels,StrictBayerSOF3,SlantedEdgeSFR,PtcDngReader}.swift       tools/strategy/CheckLosslessSfr.swift -o "$d/m24-native-check"
    "$d/m24-native-check" "$docs" | tee "$out/sl-m24-host-proof.txt"
    cp "$docs/m24-oracle.json" "$out/"
    for mode in vertical12 sharp16 no-eoi12 nr00-16 clip12; do
      prefix="sl-m24-$mode"
      cp "$docs/m24-$mode-wire.dng" "$out/"
      rm -f "$docs"/sl-m24-r{1,2}-{visible.json,close.mock,closed.txt} "$docs"/sl-m24-{full.png,owned.json,ingress.json,error.txt}
      xcrun simctl terminate "$udid" "$bid"
      xcrun simctl launch "$udid" "$bid" --silverlab-smoke --silverlab-sof3-sfr-smoke "$mode"
      for ((i=0;i<70;i++)); do
        if [[ -s "$docs/sl-m24-error.txt" ]]; then cat "$docs/sl-m24-error.txt" >&2; exit 1; fi
        if [[ -s "$docs/sl-m24-ingress.json" || -s "$docs/sl-m24-owned.json" ]]; then break; fi
        sleep 1
      done
      if [[ -s "$docs/sl-m24-ingress.json" ]]; then
        test "$mode" = no-eoi12
        test ! -e "$docs/sl-m24-owned.json"
        test ! -e "$docs/sl-m24-full.png"
        test ! -e "$docs/sl-m24-r1-visible.json"
        cp "$docs/sl-m24-ingress.json" "$out/$prefix-ingress.json"
        PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/ios_lossless_sfr_fixture.py verify "$out/m24-oracle.json" "$mode" "$out/$prefix-ingress.json" | tee "$out/$prefix-proof.txt"
        cmp "$docs/m24-$mode-wire.dng" "$out/m24-$mode-wire.dng"
        continue
      fi
      test -s "$docs/sl-m24-owned.json"
      cp "$docs/sl-m24-owned.json" "$out/$prefix-owned.json"
      identity="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["captureID"])' "$out/$prefix-owned.json")"
      rounds=(1)
      if [[ "$mode" == vertical12 ]]; then rounds=(1 2); fi
      for round in "${rounds[@]}"; do
        r="sl-m24-r$round"
        for ((i=0;i<70;i++)); do
          if [[ -s "$docs/sl-m24-error.txt" ]]; then cat "$docs/sl-m24-error.txt" >&2; exit 1; fi
          [[ -s "$docs/$r-visible.json" ]] && break
          sleep 1
        done
        if [[ ! -s "$docs/$r-visible.json" ]]; then
          echo "Missing visible SOF3 SFR report for $mode round $round" >&2; exit 1
        fi
        # Reject a report from an older capture before taking its screenshot.
        observed_id="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["captureID"])' "$docs/$r-visible.json")"
        test "$observed_id" = "$identity"
        if [[ "$round" == 1 ]]; then xcrun simctl io "$udid" screenshot "$out/$prefix-panel.png"; fi
        touch "$docs/$r-close.mock"
        cp "$docs/$r-visible.json" "$out/$prefix-r$round-visible.json"
        pane="$(PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/ios_lossless_sfr_fixture.py verify           "$out/m24-oracle.json" "$mode" "$out/$prefix-owned.json" "$out/$prefix-r$round-visible.json")"
        printf '%s\n' "$pane" | tee "$out/$prefix-r$round-proof.txt"
        if [[ "$round" == 1 ]]; then
          "$d/so-framework-check" sfr-panel "$out/$prefix-panel.png" "$pane" | tee "$out/$prefix-screen-proof.txt"
        fi
        wait_for_panel_close "$docs/$r-closed.txt" "$out/$prefix-r$round-closed.txt" "SFR_CLOSED_UNCHANGED $identity"
      done
      if [[ "$mode" == vertical12 ]]; then cmp "$out/$prefix-r1-visible.json" "$out/$prefix-r2-visible.json"; fi
      cp "$docs/sl-m24-full.png" "$out/$prefix-full.png"
      expected=371x333
      case "$mode" in sharp16|nr00-16) expected=333x371;; esac
      "$d/so-framework-check" sfr-raster "$out/$prefix-full.png" "$expected" | tee "$out/$prefix-render-proof.txt"
      cmp "$docs/m24-$mode-wire.dng" "$out/m24-$mode-wire.dng"
    done
    # M26: two selections in one proof-backed panel, then actual close/reopen;
    # a second original in direct U16 storage has the same physical G_R codes.
    PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/ios_field_sfr_fixture.py fixtures "$docs"
    swiftc -swift-version 5 -D DEBUG -O -parse-as-library ios/SilverLab/Engine/{BayerCodeLevels,StrictBayerSOF3,SlantedEdgeSFR,PtcDngReader}.swift \
      tools/strategy/CheckFieldSfr.swift -o "$d/m26-native-check"
    "$d/m26-native-check" "$docs" | tee "$out/sl-m26-host-proof.txt"
    cp "$docs/m26-oracle.json" "$out/"
    field_visible() {
      local round="$1" field="$2" signal="$3" n marker evidence
      marker="$docs/sl-m26-r$round-$field-visible.json"
      evidence="$prefix-r$round-$field"
      for ((n=0;n<85;n++)); do
        if [[ -s "$docs/sl-m26-error.txt" ]]; then cat "$docs/sl-m26-error.txt" >&2; return 1; fi
        [[ -s "$marker" ]] && break
        sleep 1
      done
      if [[ ! -s "$marker" ]]; then echo "Missing visible field report for $mode round $round $field" >&2; return 1; fi
      test "$(python3 -c 'import json,sys; r=json.load(open(sys.argv[1])); assert r["field"]==sys.argv[2]; print(r["captureID"])' "$marker" "$field")" = "$identity"
      xcrun simctl io "$udid" screenshot "$out/$evidence-panel.png"
      touch "$docs/sl-m26-r$round-$signal.mock"
      cp "$marker" "$out/$evidence-visible.json"
      PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/ios_field_sfr_fixture.py verify \
        "$out/m26-oracle.json" "$mode" "$field" "$out/$prefix-owned.json" "$out/$evidence-visible.json" \
        | tee "$out/$evidence-proof.txt"
      "$d/so-framework-check" sfr-field-panel "$out/$evidence-panel.png" "$out/$evidence-visible.json" \
        | tee "$out/$evidence-screen-proof.txt"
    }
    for mode in wire12 plain-o8; do
      prefix="sl-m26-$mode"
      cp "$docs/m26-$mode.dng" "$out/"
      rm -f "$docs"/sl-m26-r{1,2}-{center,topLeft,bottomRight}-visible.json \
        "$docs"/sl-m26-r{1,2}-{change.mock,close.mock,closed.txt} "$docs"/sl-m26-{full.png,owned.json,error.txt}
      xcrun simctl terminate "$udid" "$bid"
      xcrun simctl launch "$udid" "$bid" --silverlab-smoke --silverlab-field-sfr-smoke "$mode"
      for ((i=0;i<85;i++)); do
        if [[ -s "$docs/sl-m26-error.txt" ]]; then cat "$docs/sl-m26-error.txt" >&2; exit 1; fi
        [[ -s "$docs/sl-m26-owned.json" ]] && break
        sleep 1
      done
      test -s "$docs/sl-m26-owned.json"
      cp "$docs/sl-m26-owned.json" "$out/$prefix-owned.json"
      identity="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["captureID"])' "$out/$prefix-owned.json")"
      if [[ "$mode" == wire12 ]]; then
        field_visible 1 center change
        field_visible 1 topLeft close
        wait_for_panel_close "$docs/sl-m26-r1-closed.txt" "$out/$prefix-r1-closed.txt" "SFR_FIELD_CLOSED_UNCHANGED $identity"
        field_visible 2 bottomRight close
        wait_for_panel_close "$docs/sl-m26-r2-closed.txt" "$out/$prefix-r2-closed.txt" "SFR_FIELD_CLOSED_UNCHANGED $identity"
        python3 - "$out/$prefix-r1-center-visible.json" "$out/$prefix-r1-topLeft-visible.json" "$out/$prefix-r2-bottomRight-visible.json" <<'M26REQ'
import json,sys
reports=[json.load(open(f)) for f in sys.argv[1:]]
assert len({r["request"] for r in reports})==3
assert len({r["captureID"] for r in reports})==1
assert all(r["strictWalks"]==1 and r["bankWrites"]==147456 for r in reports)
M26REQ
      else
        field_visible 1 bottomRight close
        wait_for_panel_close "$docs/sl-m26-r1-closed.txt" "$out/$prefix-r1-closed.txt" "SFR_FIELD_CLOSED_UNCHANGED $identity"
      fi
      cp "$docs/sl-m26-full.png" "$out/$prefix-full.png"
      "$d/so-framework-check" sfr-field-raster "$out/$prefix-full.png" 1101x1201 | tee "$out/$prefix-render-proof.txt"
      cmp "$docs/m26-$mode.dng" "$out/m26-$mode.dng"
    done
    # M28: explicit synthetic negative/open/dark through the production Files
    # reader, with a visible fixture-backed report and UUID-bound dismissal.
    PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/ios_density_profile_fixture.py fixtures "$docs"
    swiftc -swift-version 5 -D DEBUG -O -parse-as-library ios/SilverLab/Engine/{PtcDngReader,PtcPairStats,DngDensityProfile,DensityProfileFiles,StrictBayerSOF3}.swift \
      tools/strategy/CheckDngDensityProfile.swift -o "$d/m28-native-check"
    "$d/m28-native-check" "$docs" | tee "$out/sl-m28-host-proof.txt"
    cp "$docs/m28-oracle.json" "$out/"
    for mode in profile duplicate; do
      prefix="sl-m28-$mode"
      for role in negative open dark; do cp "$docs/m28-$mode-$role.dng" "$out/"; done
      rm -f "$docs"/sl-m28-r{1,2}-{visible.json,close.mock,closed.txt,after.png,after.jpg,after-rgb16.png} \
        "$docs"/sl-m28-{owned.json,error.txt,before.png,before.jpg,before-rgb16.png}
      xcrun simctl terminate "$udid" "$bid"
      xcrun simctl launch "$udid" "$bid" --silverlab-smoke --silverlab-density-profile-smoke "$mode"
      for ((i=0;i<85;i++)); do
        if [[ -s "$docs/sl-m28-error.txt" ]]; then cat "$docs/sl-m28-error.txt" >&2; exit 1; fi
        [[ -s "$docs/sl-m28-owned.json" ]] && break
        sleep 1
      done
      test -s "$docs/sl-m28-owned.json"
      cp "$docs/sl-m28-owned.json" "$out/$prefix-owned.json"
      identity="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["captureID"])' "$out/$prefix-owned.json")"
      rounds=(1)
      if [[ "$mode" == profile ]]; then rounds+=(2); fi
      for round in "${rounds[@]}"; do
        r="sl-m28-r$round"
        record="$out/$prefix-r$round"
        for ((i=0;i<85;i++)); do
          if [[ -s "$docs/sl-m28-error.txt" ]]; then cat "$docs/sl-m28-error.txt" >&2; exit 1; fi
          [[ -s "$docs/$r-visible.json" ]] && break
          sleep 1
        done
        if [[ ! -s "$docs/$r-visible.json" ]]; then echo "Missing M28 visible $mode panel round $round" >&2; exit 1; fi
        xcrun simctl io "$udid" screenshot "$record-panel.png"
        touch "$docs/$r-close.mock"
        cp "$docs/$r-visible.json" "$record-visible.json"
        PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/ios_density_profile_fixture.py verify \
          "$out/m28-oracle.json" "$mode" "$out/$prefix-owned.json" "$record-visible.json" | tee "$record-proof.txt"
        "$d/so-framework-check" raw-profile-panel "$record-panel.png" "$record-visible.json" | tee "$record-screen-proof.txt"
        wait_for_panel_close "$docs/$r-closed.txt" "$record-closed.txt" "DENSITY_PROFILE_CLOSED_UNCHANGED $identity"
        for ext in .png .jpg -rgb16.png; do
          cp "$docs/$r-after$ext" "$record-after$ext"
          cmp "$docs/sl-m28-before$ext" "$record-after$ext"
        done
      done
      for ext in .png .jpg -rgb16.png; do cp "$docs/sl-m28-before$ext" "$out/$prefix-before$ext"; done
      for role in negative open dark; do cmp "$docs/m28-$mode-$role.dng" "$out/m28-$mode-$role.dng"; done
      "$d/so-framework-check" sfr-raster "$out/$prefix-before.png" 267x301 | tee "$out/$prefix-render-proof.txt"
      PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/ios_density_profile_fixture.py exports \
        "$out/$prefix-before.jpg" "$out/$prefix-before-rgb16.png" | tee "$out/$prefix-color-proof.txt"
    done
    python3 - "$out/sl-m28-profile-r1-visible.json" "$out/sl-m28-profile-r2-visible.json" <<'M28REQ'
import json,sys
first,second=[json.load(open(f)) for f in sys.argv[1:]]
assert first.pop("request") != second.pop("request")
assert first == second and first["state"] == "ready"
M28REQ

    # M30 follows the unchanged U16 proof: actual shared/odd SOF3 and
    # a native Files original which the ordinary preview reads but EOI rejects.
    PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/ios_density_sof3_fixture.py fixtures "$docs"
    swiftc -swift-version 5 -D DEBUG -O -parse-as-library \
      ios/SilverLab/Engine/{BayerCodeLevels,StrictBayerSOF3,SlantedEdgeSFR,PtcDngReader,PtcPairStats,DngDensityProfile,DensityProfileFiles}.swift \
      tools/strategy/CheckSof3DensityProfile.swift -o "$d/m30-native-check"
    "$d/m30-native-check" "$docs" | tee "$out/sl-m30-host-proof.txt"
    cp "$docs/m30-oracle.json" "$out/"
    for mode in sof12 sof16 sof3-missing-eoi; do
      prefix="sl-m30-$mode"
      for role in negative open dark; do cp "$docs/m30-$mode-$role.dng" "$out/"; done
      rm -f "$docs"/sl-m28-r{1,2}-{visible.json,close.mock,closed.txt,after.png,after.jpg,after-rgb16.png} \
        "$docs"/sl-m28-{owned.json,error.txt,before.png,before.jpg,before-rgb16.png}
      xcrun simctl terminate "$udid" "$bid"
      xcrun simctl launch "$udid" "$bid" --silverlab-smoke --silverlab-density-profile-smoke "$mode"
      for ((i=0;i<85;i++)); do
        if [[ -s "$docs/sl-m28-error.txt" ]]; then cat "$docs/sl-m28-error.txt" >&2; exit 1; fi
        [[ -s "$docs/sl-m28-owned.json" && -s "$docs/sl-m28-r1-visible.json" ]] && break
        sleep 1
      done
      if [[ ! -s "$docs/sl-m28-r1-visible.json" ]]; then echo "Missing M30 $mode visible panel" >&2; exit 1; fi
      cp "$docs/sl-m28-owned.json" "$out/$prefix-owned.json"
      identity="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["captureID"])' "$out/$prefix-owned.json")"
      xcrun simctl io "$udid" screenshot "$out/$prefix-panel.png"
      touch "$docs/sl-m28-r1-close.mock"
      cp "$docs/sl-m28-r1-visible.json" "$out/$prefix-visible.json"
      PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/ios_density_sof3_fixture.py verify "$out/m30-oracle.json" \
        "$mode" "$out/$prefix-owned.json" "$out/$prefix-visible.json" | tee "$out/$prefix-proof.txt"
      "$d/so-framework-check" raw-profile-panel "$out/$prefix-panel.png" "$out/$prefix-visible.json" \
        | tee "$out/$prefix-screen-proof.txt"
      wait_for_panel_close "$docs/sl-m28-r1-closed.txt" "$out/$prefix-closed.txt" "DENSITY_PROFILE_CLOSED_UNCHANGED $identity"
      for ext in .png .jpg -rgb16.png; do
        cp "$docs/sl-m28-before$ext" "$out/$prefix-before$ext"
        cp "$docs/sl-m28-r1-after$ext" "$out/$prefix-after$ext"
        cmp "$out/$prefix-before$ext" "$out/$prefix-after$ext"
      done
      for role in negative open dark; do cmp "$docs/m30-$mode-$role.dng" "$out/m30-$mode-$role.dng"; done
      width=270; height=304
      if [[ "$mode" == sof16 ]]; then width=267; height=301; fi
      "$d/so-framework-check" sfr-raster "$out/$prefix-before.png" "${width}x${height}" \
        | tee "$out/$prefix-render-proof.txt"
      PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/ios_density_sof3_fixture.py exports \
        "$out/$prefix-before.jpg" "$out/$prefix-before-rgb16.png" "$width" "$height" \
        | tee "$out/$prefix-color-proof.txt"
    done

    cp "$docs/sl-result.png" "$docs/sl-control.png" "$docs/sl-d76-6.png" "$docs/sl-d76-10.png" "$docs/sl-hp5-off.png" "$docs/sl-hp5-on.png" "$out"
    cp "$docs/sl-export.jpg" "$docs/sl-paper-export.jpg" "$out"
    cp "$docs/sl-rms48-geometry.txt" "$docs/sl-rms48-rotated-on.png" "$docs/sl-rms48-rotated-off.png" "$out"
    swift tools/strategy/CheckImages.swift "$out/sl-rms48-rotated-on.png" "$out/sl-rms48-rotated-off.png" "RMS48 rotated Bayer" 256 384 | tee "$out/rms48-rotated-pixels.txt"
    cp "$docs/sl-optics-on.png" "$docs/sl-optics-off.png" "$out"
    swift tools/strategy/CheckImages.swift "$out/sl-optics-on.png" "$out/sl-optics-off.png" "Conservative optics: rotated Bayer vs zero strength" 256 384 | tee "$out/optics-rotated-pixels.txt"
    python3 - "$out/sl-result.png" "$out/sl-export.jpg" "$out/sl-paper-export.jpg" <<'PY_CHECK' | tee "$out/export-format.txt"
from pathlib import Path
import struct, sys

png = Path(sys.argv[1]).read_bytes()
assert png[:8] == b"\x89PNG\r\n\x1a\n" and png[12:16] == b"IHDR"
png_w, png_h, png_depth = struct.unpack_from(">IIB", png, 16)
assert (png_w, png_h, png_depth) == (1728, 256, 8)
def jpeg_check(path, expected):
    jpg = Path(path).read_bytes()
    assert jpg[:2] == b"\xff\xd8"
    at = 2
    while at < len(jpg):
        assert jpg[at] == 0xff, "missing JPEG marker"
        while jpg[at] == 0xff:
            at += 1
        tag = jpg[at]
        at += 1
        size = struct.unpack_from(">H", jpg, at)[0]
        assert 2 <= size <= len(jpg) - at
        if tag in (0xc0, 0xc1, 0xc2):
            depth, height, width = struct.unpack_from(">BHH", jpg, at + 2)
            assert (width, height, depth) == expected
            break
        assert tag not in (0xda, 0xd9), "missing JPEG frame precision"
        at += size
    else:
        raise AssertionError("missing JPEG frame")
jpeg_check(sys.argv[2], (1728, 256, 8))
jpeg_check(sys.argv[3], (384, 256, 8))
print("Darkroom render PNG verification artifact: 1728x256 PNG 8-bit")
print("Production Photos encoder (before saving): 1728x256 JPEG 8-bit")
print("Production Photos encoder, current Endura C1+C2 (before saving): 384x256 JPEG 8-bit")
PY_CHECK
    swift tools/strategy/CheckImages.swift "$out/sl-result.png" "$out/sl-control.png" | tee "$out/pixels.txt"
    swift tools/strategy/CheckImages.swift "$out/sl-d76-6.png" "$out/sl-d76-10.png" "D-76: 6 vs 10 min" | tee "$out/d76-pixels.txt"
    cp "$docs/sl-paper-on.png" "$docs/sl-paper-analytic.png" "$docs/sl-paper-with-output-lut.png" "$docs/sl-paper-route.txt" "$out"
    swift tools/strategy/CheckImages.swift "$out/sl-paper-on.png" "$out/sl-paper-analytic.png" "Endura C1+C2 vs analytic paper, native Bayer" 384 256 | tee "$out/paper-pixels.txt"
    swift tools/strategy/CheckImages.swift "$out/sl-paper-on.png" "$out/sl-paper-with-output-lut.png" "Endura plus separate output 3D LUT" 384 256 | tee "$out/paper-output-lut-pixels.txt"
    swift tools/strategy/CheckImages.swift "$out/sl-hp5-off.png" "$out/sl-hp5-on.png" "HP5: base vs confirmed 10 s" 384 256 | tee "$out/hp5-pixels.txt"
    cp "$docs/sl-phase-a.png" "$docs/sl-phase-b.png" "$docs/sl-phase-off.png" "$docs/sl-phase-status.txt" "$out"
    swift tools/strategy/CheckImages.swift "$out/sl-phase-a.png" "$out/sl-phase-b.png" "Distinct native Bayer container RMS48 phases" 384 256 | tee "$out/phase-pixels.txt"
    python3 tools/strategy/negative_wire.py fixture "$docs/sl-negative-independent.slneg"
    PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/linear_transmission.py fixture "$docs/sl-negative-all-codes.slneg"
    xcrun simctl terminate "$udid" "$bid"
    for orientation in 1 3 6 8; do
      PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/d76_archive_orientation.py fixture "$docs/sl-d76-orientation-o$orientation.dng" "$orientation"
    done
    xcrun simctl launch "$udid" "$bid" --silverlab-negative-smoke
    for ((i=0;i<60;i++)); do test -s "$docs/sl-negative-result.txt" && break; sleep 1; done
    cp "$docs/sl-negative-result.txt" "$out/negative-status.txt"
    test "$(cat "$out/negative-status.txt")" = DENSITY_FILES_ROUNDTRIP
    for ((i=0;i<25;i++)); do test -s "$docs/sl-negative-ui.txt" && break; sleep 1; done
    cp "$docs/sl-negative-ui.txt" "$out/negative-ui.txt"
    xcrun simctl io "$udid" screenshot "$out/negative-view.png"
    cp "$docs/sl-negative-native.slneg" "$docs/sl-negative-independent.slneg" "$docs/sl-negative-old-transmission.png" "$docs/sl-negative-archive-transmission.png" "$docs/sl-negative-independent-transmission.png" "$out"
    swift tools/strategy/CheckImages.swift "$out/sl-negative-old-transmission.png" "$out/sl-negative-archive-transmission.png" "New D-76 archive vs upright native light table, no alignment" 256 384 1 | tee "$out/negative-transmission-pixels.txt"
    for orientation in 1 3 6 8; do
      prefix=sl-d76-orientation-o$orientation
      cp "$docs/$prefix.slneg" "$docs/$prefix-archive.png" "$docs/$prefix-light.png" "$docs/$prefix-gray16.png" "$out"
      PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/d76_archive_orientation.py inspect "$out/$prefix.slneg" "$orientation" | tee "$out/$prefix-density.json"
      w=384; h=256
      if ((orientation>=5)); then w=256; h=384; fi
      swift tools/strategy/CheckImages.swift "$out/$prefix-light.png" "$out/$prefix-archive.png" "Upright D-76, EXIF $orientation" "$w" "$h" 1 | tee "$out/$prefix-light.txt"
      PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/linear_transmission.py verify "$out/$prefix.slneg" "$out/$prefix-gray16.png" | tee "$out/$prefix-linear.json"
    done
    python3 tools/strategy/negative_wire.py inspect "$out/sl-negative-native.slneg" | tee "$out/negative-density.json"
    python3 - "$out/negative-density.json" <<'PY_NEGATIVE'
import json,sys
a=json.load(open(sys.argv[1]))
assert (a["width"],a["height"],a["centimin"],a["milli_ev"])==(256,384,875,-333)
assert .15<a["min_D"]<.4 and a["max_D"]>1. and a["max_D"]-a["min_D"]>.3
PY_NEGATIVE
    cp "$docs/sl-negative-all-codes.slneg" "$docs/sl-linear-native.png" "$docs/sl-linear-independent.png" "$docs/sl-linear-all-codes.png" "$docs/sl-linear-stage.txt" "$out"
    for variant in native independent all-codes; do
      PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/linear_transmission.py verify "$out/sl-negative-$variant.slneg" "$out/sl-linear-$variant.png" | tee "$out/linear-$variant.json"
    done
    python3 - "$docs/sl-paper-color.dng" "$docs/sl-2383-portrait.dng" <<'PY_2383_ORIENTATION'
from pathlib import Path
import struct,sys
b=bytearray(Path(sys.argv[1]).read_bytes())
assert b[:4]==b"II*\0"
at=struct.unpack_from("<I",b,4)[0]
hits=[at+2+12*i+8 for i in range(struct.unpack_from("<H",b,at)[0])
      if struct.unpack_from("<HHI",b,at+2+12*i)==(274,3,1)]
assert len(hits)==1 and struct.unpack_from("<H",b,hits[0])[0]==1
struct.pack_into("<H",b,hits[0],6)
Path(sys.argv[2]).write_bytes(b)
PY_2383_ORIENTATION
    xcrun simctl terminate "$udid" "$bid"
    xcrun simctl launch "$udid" "$bid" --silverlab-projection-smoke
    for ((i=0;i<65;i++)); do test -s "$docs/sl-2383-status.txt" && break; sleep 1; done
    cp "$docs/sl-2383-status.txt" "$out/vision-2383-status.txt"
    test "$(cat "$out/vision-2383-status.txt")" = VISION500T_2383_PROJECTION_RENDERED
    for ((i=0;i<25;i++)); do test -s "$docs/sl-2383-ui.txt" && break; sleep 1; done
    cp "$docs/sl-2383-ui.txt" "$docs/sl-vision-2383.png" "$docs/sl-vision-cineon.png" "$docs/sl-vision-post-lut.png" "$docs/sl-vision-2383.jpg" "$docs/sl-vision-2383-o6.png" "$out"
    xcrun simctl io "$udid" screenshot "$out/vision-2383-ui.png"
    swift tools/strategy/CheckImages.swift "$out/sl-vision-2383.png" "$out/sl-vision-cineon.png" "Vision3 to 2383 vs analytic Cineon" 384 256 | tee "$out/vision-2383-pixels.txt"
    swift tools/strategy/CheckImages.swift "$out/sl-vision-2383.png" "$out/sl-vision-post-lut.png" "Vision3 to 2383 plus separate post-sRGB LUT" 384 256 | tee "$out/vision-2383-lut-pixels.txt"
    python3 - "$out/sl-vision-2383.jpg" <<'PY_2383_JPEG' | tee "$out/vision-2383-jpeg.txt"
from pathlib import Path
import struct,sys
j=Path(sys.argv[1]).read_bytes()
assert j[:2]==b"\xff\xd8"
at=2
while at<len(j):
    assert j[at]==255
    while j[at]==255: at+=1
    marker=j[at]
    at+=1
    size=struct.unpack_from(">H",j,at)[0]
    assert 2<=size<=len(j)-at
    if marker in (192,193,194):
        assert struct.unpack_from(">BHH",j,at+2)==(8,256,384)
        print("Vision3 → 2383 production JPEG encoder: 384×256, 8-bit; not saved in Photos")
        break
    assert marker not in (0xda,0xd9)
    at+=size
else:
    raise ValueError("missing JPEG frame header")
PY_2383_JPEG
    for orientation in 1 6 8; do
      PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/color16_master.py fixture \
        "$docs/sl-color16-o$orientation.dng" --orientation "$orientation"
    done
    xcrun simctl terminate "$udid" "$bid"
    xcrun simctl launch "$udid" "$bid" --silverlab-color16-smoke
    for ((i=0;i<65;i++)); do test -s "$docs/sl-color16-status.txt" && break; sleep 1; done
    cp "$docs/sl-color16-status.txt" "$out/color16-status.txt"
    test "$(cat "$out/color16-status.txt")" = S_RGB16_FILES_RENDERED
    for ((i=0;i<25;i++)); do test -s "$docs/sl-color16-ui.txt" && break; sleep 1; done
    cp "$docs/sl-color16-ui.txt" "$docs/sl-color16-legacy.jpg" "$out"
    xcrun simctl io "$udid" screenshot "$out/color16-darkroom.png"
    for orientation in 1 6 8; do
      cp "$docs/sl-color16-o$orientation.png" "$out/"
      PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/color16_master.py inspect \
        "$out/sl-color16-o$orientation.png" --require-ramp --fixture-orientation "$orientation" | tee "$out/color16-o$orientation.json"
    done
    cp "$docs/sl-color16-o1-post.png" "$out/"
    PYTHONDONTWRITEBYTECODE=1 python3 tools/strategy/color16_master.py inspect \
      "$out/sl-color16-o1-post.png" --require-ramp | tee "$out/color16-o1-post.json"
    cmp "$out/sl-color16-o1.png" "$docs/sl-color16-o1-after-loupe.png"
    python3 - "$out" <<'PY_COLOR_MASTER'
import json, struct, sys
from pathlib import Path
p=Path(sys.argv[1])
metrics=[json.loads((p/("color16-"+s+".json")).read_text()) for s in ("o1","o6","o8","o1-post")]
assert [(v["width"],v["height"]) for v in metrics] == [(384,256),(256,384),(256,384),(384,256)]
assert metrics[0]["pixel_sha256"]!=metrics[-1]["pixel_sha256"],"expected a distinct selected post-LUT result"
j=(p/"sl-color16-legacy.jpg").read_bytes()
assert j[:2]==b"\xff\xd8"
pos=2
while pos<len(j):
    assert j[pos]==255
    while j[pos]==255:pos+=1
    marker=j[pos];pos+=1
    size=struct.unpack_from(">H",j,pos)[0]
    assert 2<=size<=len(j)-pos
    if marker in (192,193,194):
        assert struct.unpack_from(">BHH",j,pos+2)==(8,256,384)
        break
    assert marker not in (0xda,0xd9)
    pos+=size
else:
    raise ValueError("missing JPEG frame header")
PY_COLOR_MASTER
    PYTHONDONTWRITEBYTECODE=1 python3 - "$docs" <<'PY_ORIENTATION'
from pathlib import Path
import sys
sys.path.insert(0,"tools/strategy")
from color16_master import fixture
root=Path(sys.argv[1])
for o in (1,3,6,8):
    fixture(root/f"sl-m11-bayer-o{o}.dng",o)
PY_ORIENTATION
    swift tools/strategy/OrientationCheck.swift generate "$docs"
    xcrun simctl terminate "$udid" "$bid"
    xcrun simctl launch "$udid" "$bid" --silverlab-orientation-smoke
    for ((i=0;i<65;i++)); do test -s "$docs/sl-m11-status.txt" && break; sleep 1; done
    cp "$docs/sl-m11-status.txt" "$out/m11-status.txt"
    test "$(cat "$out/m11-status.txt")" = UPRIGHT_DARKROOM_JPEG
    for ((i=0;i<25;i++)); do test -s "$docs/sl-m11-ui.txt" && break; sleep 1; done
    cp "$docs/sl-m11-ui.txt" "$docs"/sl-m11-*-full.png "$docs"/sl-m11-*-full.jpg "$docs"/sl-m11-*-preview.png "$docs"/sl-m11-*-offset-crop.png "$out"
    swift tools/strategy/OrientationCheck.swift verify "$out" | tee "$out/m11-orientation.txt"
    xcrun simctl io "$udid" screenshot "$out/m11-portrait-darkroom.png"
    ;;

  IMPORTED_NO_METAL) echo "::notice::iOS launch and file import succeeded; this simulator exposes no Metal GPU. No simulator render claimed.";;
  *) echo "iOS import/render did not pass: $status" >&2; exit 1;;
esac
printf '%s\n%s\n%s\n' "$runtime" "$devtype" "$status" | tee "$out/runtime.txt"

