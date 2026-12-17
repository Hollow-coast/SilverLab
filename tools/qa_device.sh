#!/bin/bash
# SilverLab device QA helper. See _devlog/QA_TOOLKIT.md for the coordinate map.
set -euo pipefail

ADB="${ADB:-/Users/mymacbook/Library/Android/sdk/platform-tools/adb}"
DEV="${DEV:-3B1F5DE5MS120EX4}"
OUT="${OUT:-/Users/mymacbook/.gemini/antigravity/scratch/SilverLab/_devlog/media/v0.40.1/qa}"
mkdir -p "$OUT"

cmd="${1:-help}"; shift || true

case "$cmd" in
  devices) "$ADB" devices -l ;;
  tap) "$ADB" -s "$DEV" shell input tap "$1" "$2" ;;
  swipe) "$ADB" -s "$DEV" shell input swipe "$1" "$2" "$3" "$4" "${5:-160}" ;;
  text) "$ADB" -s "$DEV" shell input text "$1" ;;
  key) "$ADB" -s "$DEV" shell input keyevent "$1" ;;
  shot) "$ADB" -s "$DEV" exec-out screencap -p > "$OUT/$1.png" ;;
  dump)
    "$ADB" -s "$DEV" shell uiautomator dump /sdcard/window.xml >/dev/null
    "$ADB" -s "$DEV" shell cat /sdcard/window.xml > "$OUT/$1.xml"
    ;;
  logclear) "$ADB" -s "$DEV" logcat -c ;;
  log)
    "$ADB" -s "$DEV" logcat -d -s SilverLabDiag:I VulkanCompute:I RawCamera:I FilmGpuEngine:I AndroidRuntime:E > "$OUT/$1.txt"
    ;;
  install) "$ADB" -s "$DEV" install -r "$1" ;;
  launch)
    "$ADB" -s "$DEV" shell am force-stop com.silverlab.film
    "$ADB" -s "$DEV" shell am start -n com.silverlab.film/.MainActivity
    ;;
  wait) "$ADB" -s "$DEV" shell sleep "${1:-5}" ;;
  *) printf '%s\n' \
      'usage: qa_device.sh <command> [args]' \
      '  devices' \
      '  tap X Y' \
      '  swipe X1 Y1 X2 Y2 [ms]' \
      '  text STRING | key KEYCODE' \
      '  shot NAME | dump NAME | logclear | log NAME' \
      '  install APK | launch | wait SECONDS' ;;
esac
