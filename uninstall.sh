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

"$ADB" connect "$TV_ADDR"
# Only reset the voice mode when the assistant is currently bound. Android removes
# its own accessibility entry on uninstall. Never rewrite other services.
if "$ADB" -s "$TV_ADDR" shell settings get secure enabled_accessibility_services | grep -Fq "$PKG/"; then
    "$ADB" -s "$TV_ADDR" shell am broadcast -a com.iflytek.xiri.ime.view -p com.tcl.walleve --ez visible false
    "$ADB" -s "$TV_ADDR" shell am broadcast -a com.tcl.walleve.action.normal -p com.tcl.walleve
fi
"$ADB" -s "$TV_ADDR" uninstall "$PKG"
