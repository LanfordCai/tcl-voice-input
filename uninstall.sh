#!/usr/bin/env bash
set -euo pipefail

# Cleanly uninstall TclVoiceInput and restore TCL native Walleve voice behavior.
# Usage: ./uninstall.sh <TV_IP[:PORT]>

TV_ADDR="${1:-${TV_ADDR:-}}"
if [ -z "$TV_ADDR" ] || [ "$TV_ADDR" = "-h" ] || [ "$TV_ADDR" = "--help" ]; then
    echo "Usage: $0 <TV_IP[:PORT]>"
    exit 1
fi

if [[ "$TV_ADDR" != *:* ]]; then
    TV_ADDR="${TV_ADDR}:5555"
fi

ADB="${ADB:-$(command -v adb || true)}"
if [ -z "$ADB" ] || [ ! -x "$ADB" ]; then
    echo "ERROR: 'adb' not found in PATH." >&2
    exit 1
fi

PKG="com.wangts.tclvoiceinput"
SVC="$PKG/$PKG.VoiceHijackAccessibilityService"

echo "[1/3] Connecting to $TV_ADDR and restoring TCL Walleve native voice mode..."
"$ADB" connect "$TV_ADDR"
"$ADB" -s "$TV_ADDR" shell "am broadcast -a com.iflytek.xiri.ime.view -p com.tcl.walleve --ez visible false" >/dev/null 2>&1 || true
"$ADB" -s "$TV_ADDR" shell "am broadcast -a com.tcl.walleve.action.normal -p com.tcl.walleve" >/dev/null 2>&1 || true

echo "[2/3] Removing TclVoiceInput from enabled_accessibility_services (preserving others)..."
CUR=$("$ADB" -s "$TV_ADDR" shell "settings get secure enabled_accessibility_services" | tr -d '\r\n')
if [ -n "$CUR" ] && [ "$CUR" != "null" ]; then
    NEW=$(echo "$CUR" | tr ':' '\n' | grep -vxF "$SVC" | paste -sd ':' - || true)
    if [ -n "$NEW" ]; then
        "$ADB" -s "$TV_ADDR" shell "settings put secure enabled_accessibility_services '$NEW'"
    else
        "$ADB" -s "$TV_ADDR" shell "settings delete secure enabled_accessibility_services"
    fi
fi

echo "[3/3] Uninstalling $PKG..."
"$ADB" -s "$TV_ADDR" uninstall "$PKG" || true
echo "Done! TCL native voice search has been restored."
