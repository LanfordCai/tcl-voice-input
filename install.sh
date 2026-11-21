#!/usr/bin/env bash
set -euo pipefail

# One-click ADB installer & TCL system permission configurator for TclVoiceInput.
# Usage:
#   ./install.sh <TV_IP[:PORT]> [--apk /path/to/TclVoiceInput.apk] [--keep-farfield]
# Examples:
#   ./install.sh 192.168.1.100
#   ./install.sh 192.168.1.100:5555 --apk ./TclVoiceInput-v1.0.1.apk

usage() {
    cat <<EOF
Usage: $0 <TV_IP[:PORT]> [--apk /path/to/TclVoiceInput.apk] [--keep-farfield]

Options:
  <TV_IP[:PORT]>     TCL TV IP address (port defaults to 5555 if omitted)
  --apk <path>       Use a prebuilt APK (e.g. downloaded from GitHub Releases)
  --keep-farfield    Do not disable TCL far-field wakeword ("小T小T")
  -h, --help         Show this help message
EOF
}

TV_ADDR="${TV_ADDR:-}"
APK=""
DISABLE_FARFIELD=1

while [ $# -gt 0 ]; do
    case "$1" in
        -h|--help)
            usage
            exit 0
            ;;
        --apk)
            APK="${2:-}"
            shift 2
            ;;
        --keep-farfield)
            DISABLE_FARFIELD=0
            shift
            ;;
        *)
            if [ -z "$TV_ADDR" ]; then
                TV_ADDR="$1"
                shift
            else
                echo "Unknown argument: $1" >&2
                usage
                exit 1
            fi
            ;;
    esac
done

if [ -z "$TV_ADDR" ]; then
    usage
    exit 1
fi

if [[ "$TV_ADDR" != *:* ]]; then
    TV_ADDR="${TV_ADDR}:5555"
fi

ADB="${ADB:-$(command -v adb || true)}"
if [ -z "$ADB" ] || [ ! -x "$ADB" ]; then
    echo "ERROR: 'adb' not found in PATH. Install android-platform-tools or set ADB=/path/to/adb." >&2
    exit 1
fi

PROJECT_DIR="$(cd "$(dirname "$0")" && pwd)"
PKG="com.wangts.tclvoiceinput"
SVC="$PKG/$PKG.VoiceHijackAccessibilityService"

if [ -z "$APK" ]; then
    if [ -f "$PROJECT_DIR/build/TclVoiceInput-debug.apk" ]; then
        APK="$PROJECT_DIR/build/TclVoiceInput-debug.apk"
    else
        echo "No prebuilt APK found; running ./build.sh..."
        "$PROJECT_DIR/build.sh"
        APK="$PROJECT_DIR/build/TclVoiceInput-debug.apk"
    fi
fi

if [ ! -f "$APK" ]; then
    echo "ERROR: APK file not found: $APK" >&2
    exit 1
fi

echo "[1/5] Connecting to $TV_ADDR..."
"$ADB" connect "$TV_ADDR"

echo "[2/5] Installing $APK..."
"$ADB" -s "$TV_ADDR" install -r "$APK"

echo "[3/5] Granting TCL auto-start, overlay BAL exemption, and Doze whitelist..."
"$ADB" -s "$TV_ADDR" shell "appops set $PKG SYSTEM_ALERT_WINDOW allow"
"$ADB" -s "$TV_ADDR" shell "appops set $PKG APP_AUTO_START allow" >/dev/null 2>&1 || true
"$ADB" -s "$TV_ADDR" shell "appops set $PKG APP_ASSOC_START allow" >/dev/null 2>&1 || true
"$ADB" -s "$TV_ADDR" shell "dumpsys deviceidle whitelist +$PKG" >/dev/null 2>&1 || true

echo "[4/5] Ensuring TCL Walleve voice engine is enabled..."
"$ADB" -s "$TV_ADDR" shell "pm enable com.tcl.walleve >/dev/null 2>&1 || true"
if [ "$DISABLE_FARFIELD" -eq 1 ]; then
    "$ADB" -s "$TV_ADDR" shell "settings put system tcl_app_walleve_farfield_switch false" >/dev/null 2>&1 || true
fi
"$ADB" -s "$TV_ADDR" shell "am startservice -n com.tcl.walleve/.SpeechService >/dev/null 2>&1 || true"

echo "[5/5] Enabling accessibility service (preserving existing services)..."
CUR=$("$ADB" -s "$TV_ADDR" shell "settings get secure enabled_accessibility_services" | tr -d '\r\n')
if [ -z "$CUR" ] || [ "$CUR" = "null" ]; then
    NEW="$SVC"
elif echo "$CUR" | grep -q "$SVC"; then
    NEW="$CUR"
else
    NEW="$CUR:$SVC"
fi
"$ADB" -s "$TV_ADDR" shell "settings put secure enabled_accessibility_services '$NEW'"
"$ADB" -s "$TV_ADDR" shell "settings put secure accessibility_enabled 1"
"$ADB" -s "$TV_ADDR" shell "ime enable $PKG/.VoiceBridgeImeService >/dev/null 2>&1 || true"

echo ""
echo "Done! Bound accessibility services:"
"$ADB" -s "$TV_ADDR" shell "dumpsys accessibility | grep -A 5 'Bound services:'"
