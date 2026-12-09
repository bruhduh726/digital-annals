#!/bin/sh
# Digital Annals PC live viewer: connects to the tablet over USB and opens the viewer in the browser.
set -e
PORT=8765
ADB="${ANDROID_HOME:-$HOME/Android/Sdk}/platform-tools/adb"
[ -x "$ADB" ] || ADB=adb
"$ADB" forward tcp:$PORT localabstract:inknotes-live
URL="http://localhost:$PORT/"
if command -v xdg-open >/dev/null 2>&1; then xdg-open "$URL"; elif command -v open >/dev/null 2>&1; then open "$URL"; else echo "Open $URL"; fi
