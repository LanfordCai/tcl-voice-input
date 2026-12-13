#!/usr/bin/env bash
set -euo pipefail

# APK-only installer for TclVoiceInput.
# Usage:
#   ./install.sh <TV_IP[:PORT]> [--apk /path/to/TclVoiceInput.apk] [--keep-farfield]
# Examples:
#   ./install.sh 192.168.1.100
#   ./install.sh 192.168.1.100:5555 --apk ./TclVoiceInput-debug.apk

usage() {
    cat <<EOF
Usage: $0 <TV_IP[:PORT]> [--apk /path/to/TclVoiceInput.apk] [--keep-farfield]

Options:
  <TV_IP[:PORT]>     TCL TV IP address (port defaults to 5555 if omitted)
  --apk <path>       Use an existing local build
  --keep-farfield    Accepted for compatibility. Far-field settings are always preserved.
  -h, --help         Show this help message
EOF
}

TV_ADDR="${TV_ADDR:-}"
APK=""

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

"$ADB" connect "$TV_ADDR"
"$ADB" -s "$TV_ADDR" install -r "$APK"
echo "APK installed. No settings changed. Enable voice input in Accessibility on the TV if desired."
