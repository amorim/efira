#!/bin/sh
# Motorola telephony probe: runs the debug build's rig as the shell user (no Shizuku needed) and prints what
# motoexttelephony answers. Usage: tools/moto-probe.sh [slot] [echolocate-index]
# The debug build (com.efira.app.debug) must be installed; adb uses ANDROID_SERIAL when set.
set -eu
slot=${1:-0}
index=${2:-}
pkg=com.efira.app.debug
apk=$(adb shell pm path "$pkg" | sed -n 's/^package://p' | head -n 1 | tr -d '\r')
if [ -z "$apk" ]; then
  echo "debug build $pkg is not installed" >&2
  exit 1
fi
cmd="CLASSPATH=$apk app_process /system/bin com.efira.app.modem.shizuku.ForcingRig moto $slot"
if [ -n "$index" ]; then cmd="$cmd $index"; fi
exec adb shell "$cmd"
