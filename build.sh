#!/usr/bin/env bash
set -euo pipefail

# Lightweight zero-Gradle build script for TclVoiceInput.
# Requirements: JDK 17 (javac, java, keytool), Android SDK (platforms + build-tools), zip.
#
# Optional environment overrides:
#   JAVA_HOME    - Path to JDK directory (auto-detected from javac if unset)
#   ANDROID_SDK  - Path to Android SDK (defaults to $ANDROID_HOME / $ANDROID_SDK_ROOT / ~/Android/Sdk)
#   BUILD_TOOLS  - Path to build-tools/<ver> (auto-selects 30.0.3 or newest installed)
#   ANDROID_JAR  - Path to platforms/android-<api>/android.jar (auto-selects android-30 or newest)
#   KEYSTORE     - Path to signing keystore (defaults to ~/.android/debug.keystore, auto-created if absent)
#   KS_PASS      - Keystore password (default: android)
#   KEY_PASS     - Key password (default: android)
#   KEY_ALIAS    - Key alias (default: androiddebugkey)

PROJECT_DIR="$(cd "$(dirname "$0")" && pwd)"

# 1. Locate JDK
if [ -z "${JAVA_HOME:-}" ]; then
    if command -v javac >/dev/null 2>&1; then
        JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")"
    else
        echo "ERROR: JAVA_HOME is not set and 'javac' was not found in PATH." >&2
        exit 1
    fi
fi

# 2. Locate Android SDK
ANDROID_SDK="${ANDROID_SDK:-${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}}"
if [ ! -d "$ANDROID_SDK" ]; then
    echo "ERROR: Android SDK not found at '$ANDROID_SDK'." >&2
    echo "Set ANDROID_HOME or ANDROID_SDK to your Android SDK directory." >&2
    exit 1
fi

# 3. Locate build-tools (prefer 30.0.3, fallback to newest available)
if [ -z "${BUILD_TOOLS:-}" ]; then
    if [ -d "$ANDROID_SDK/build-tools/30.0.3" ]; then
        BUILD_TOOLS="$ANDROID_SDK/build-tools/30.0.3"
    else
        BUILD_TOOLS="$(find "$ANDROID_SDK/build-tools" -mindepth 1 -maxdepth 1 -type d 2>/dev/null | sort -V | tail -n 1 || true)"
    fi
fi
if [ -z "${BUILD_TOOLS:-}" ] || [ ! -x "$BUILD_TOOLS/aapt2" ]; then
    echo "ERROR: Android build-tools (with aapt2) not found under '$ANDROID_SDK/build-tools'." >&2
    exit 1
fi

# 4. Locate android.jar (prefer android-30, fallback to newest installed >= 26)
if [ -z "${ANDROID_JAR:-}" ]; then
    if [ -f "$ANDROID_SDK/platforms/android-30/android.jar" ]; then
        ANDROID_JAR="$ANDROID_SDK/platforms/android-30/android.jar"
    else
        ANDROID_JAR="$(find "$ANDROID_SDK/platforms" -maxdepth 2 -name "android.jar" 2>/dev/null | sort -V | tail -n 1 || true)"
    fi
fi
if [ -z "${ANDROID_JAR:-}" ] || [ ! -f "$ANDROID_JAR" ]; then
    echo "ERROR: android.jar not found under '$ANDROID_SDK/platforms'." >&2
    exit 1
fi

# 5. Locate or generate debug keystore
KEYSTORE="${KEYSTORE:-$HOME/.android/debug.keystore}"
KS_PASS="${KS_PASS:-android}"
KEY_PASS="${KEY_PASS:-android}"
KEY_ALIAS="${KEY_ALIAS:-androiddebugkey}"

if [ ! -f "$KEYSTORE" ]; then
    umask 077
    mkdir -p "$(dirname "$KEYSTORE")"
    echo "[0/5] Generating debug keystore at $KEYSTORE..."
    "$JAVA_HOME/bin/keytool" -genkey -v \
        -keystore "$KEYSTORE" \
        -storepass "$KS_PASS" \
        -alias "$KEY_ALIAS" \
        -keypass "$KEY_PASS" \
        -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=Android Debug,O=Android,C=US"
fi

BUILD_DIR="$PROJECT_DIR/build"
rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR/res_compiled" "$BUILD_DIR/gen" "$BUILD_DIR/classes" "$BUILD_DIR/dex"

echo "Using JAVA_HOME   : $JAVA_HOME"
echo "Using BUILD_TOOLS : $BUILD_TOOLS"
echo "Using ANDROID_JAR : $ANDROID_JAR"

echo "[1/5] Compiling resources with aapt2..."
"$BUILD_TOOLS/aapt2" compile --dir "$PROJECT_DIR/res" -o "$BUILD_DIR/res_compiled/resources.zip"

echo "[2/5] Linking APK resources & generating R.java..."
"$BUILD_TOOLS/aapt2" link \
    -o "$BUILD_DIR/unsigned.apk" \
    -I "$ANDROID_JAR" \
    --manifest "$PROJECT_DIR/AndroidManifest.xml" \
    --java "$BUILD_DIR/gen" \
    --min-sdk-version 26 \
    --target-sdk-version 30 \
    "$BUILD_DIR/res_compiled/resources.zip"

echo "[3/5] Compiling Java sources..."
mapfile -t JAVA_FILES < <(find "$PROJECT_DIR/src" "$BUILD_DIR/gen" -name "*.java" | sort)
"$JAVA_HOME/bin/javac" \
    --release 8 \
    -encoding UTF-8 \
    -classpath "$ANDROID_JAR" \
    -d "$BUILD_DIR/classes" \
    "${JAVA_FILES[@]}"

echo "[4/5] Dexing with d8..."
mapfile -t CLASS_FILES < <(find "$BUILD_DIR/classes" -name "*.class" | sort)
"$JAVA_HOME/bin/java" -cp "$BUILD_TOOLS/lib/d8.jar" com.android.tools.r8.D8 \
    --min-api 26 \
    --lib "$ANDROID_JAR" \
    --output "$BUILD_DIR/dex" \
    "${CLASS_FILES[@]}"

echo "[5/5] Packaging, zipaligning, and signing APK..."
(cd "$BUILD_DIR/dex" && zip -q "$BUILD_DIR/unsigned.apk" classes.dex)
"$BUILD_TOOLS/zipalign" -f 4 "$BUILD_DIR/unsigned.apk" "$BUILD_DIR/aligned.apk"
"$JAVA_HOME/bin/java" -jar "$BUILD_TOOLS/lib/apksigner.jar" sign \
    --ks "$KEYSTORE" \
    --ks-pass "pass:$KS_PASS" \
    --key-pass "pass:$KEY_PASS" \
    --ks-key-alias "$KEY_ALIAS" \
    --out "$BUILD_DIR/TclVoiceInput-debug.apk" \
    "$BUILD_DIR/aligned.apk"

"$JAVA_HOME/bin/java" -jar "$BUILD_TOOLS/lib/apksigner.jar" verify --verbose "$BUILD_DIR/TclVoiceInput-debug.apk" | head -n 6
ls -lh "$BUILD_DIR/TclVoiceInput-debug.apk"
