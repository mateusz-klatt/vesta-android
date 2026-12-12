#!/bin/sh
# Diagnostics for vesta-android#82, not for master. Needs one running API 37 emulator without a screen lock.
# Usage: locked-key-probe.sh <master checkout> <fix checkout>
# Each checkout needs LockedProbeTest.kt and a finished :app:assembleDebug :app:assembleDebugAndroidTest.
# It uninstalls Vesta from the emulator first, and sets and clears the PIN 1234.
set -eu
pkg=ie.klatt.vesta
put() { for apk in "$1"/app/build/outputs/apk/debug/*.apk "$1"/app/build/outputs/apk/androidTest/debug/*.apk; do adb install -r -t "$apk" >/dev/null; done; }
probe() { adb shell am instrument -w -e class "$pkg.LockedProbeTest#$1" "$pkg.test/androidx.test.runner.AndroidJUnitRunner" | grep -E "^OK|FAILURES|Error" || true; }
lock() { adb shell input keyevent KEYCODE_SLEEP; sleep 8; }
unlock() { adb shell input keyevent KEYCODE_WAKEUP; sleep 1; adb shell wm dismiss-keyguard; sleep 1; adb shell input text 1234; adb shell input keyevent KEYCODE_ENTER; sleep 3; }
adb get-serialno | grep -q '^emulator-' || { echo "not an emulator"; exit 1; }
adb uninstall "$pkg" >/dev/null 2>&1 || true
adb shell locksettings set-pin 1234
trap 'adb shell locksettings clear --old 1234' EXIT
adb logcat -c
lock; unlock
put "$1"; probe save; lock; probe read     # master, locked: expect Unavailable
put "$2"; probe read                       # updated while still locked: expect Unavailable, format 1->1
unlock; probe read                         # first unlocked read: expect Found, format 1->2
lock; probe read                           # fix, locked: expect Found, format 2->2
unlock
adb logcat -d -s LockedProbe
