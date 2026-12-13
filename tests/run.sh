#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
src=src/com/wangts/tclvoiceinput
mkdir -p build/tests
javac -encoding UTF-8 -d build/tests "$src/SearchKeyboard.java" "$src/Initials.java" "$src/VoiceTarget.java" "$src/VoiceSession.java" tests/SearchKeyboardTest.java tests/VoiceSessionTest.java
java -ea -cp build/tests com.wangts.tclvoiceinput.SearchKeyboardTest
java -ea -cp build/tests com.wangts.tclvoiceinput.VoiceSessionTest
