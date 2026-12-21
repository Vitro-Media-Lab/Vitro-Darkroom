#!/usr/bin/env bash
# Build dt-darkroom.apk: real darktable engine (dist/) + UI (dtandroid/ui/android).
#   package.sh [out.apk]
# Inputs (env overrides, see app/build.gradle.kts): DT_DIST, DT_KERNELS, DT_SPEKTRA_PACK, DT_PRESET,
# DT_TEST_IMAGE. Builds the debug variant (debug-signed, installable with adb install / a file manager).
# CPU budget (PLAN.md): nice 15, Gradle limits in $GRADLE_USER_HOME/gradle.properties.
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
. "$HERE/env.sh"
APP=/home/claude/dtandroid/ui/android
OUT=${1:-/mnt/user-data/outputs/dt-darkroom.apk}
DIST=${DT_DIST:-/home/claude/work/android-prefix/dist}

[ -d "$DIST/lib" ] || { echo "no $DIST/lib: build the native side first" >&2; exit 1; }
# keep the vendored engine header in sync with the host agent's
cmp -s /home/claude/dtandroid/engine/dte.h "$APP/app/src/main/cpp/dte.h" || cp /home/claude/dtandroid/engine/dte.h "$APP/app/src/main/cpp/dte.h"
# dte.h includes dte_ext.h (modules agent) when it exists
for h in dte_ext.h; do
  [ -f "/home/claude/dtandroid/engine/$h" ] && { cmp -s "/home/claude/dtandroid/engine/$h" "$APP/app/src/main/cpp/$h" || cp "/home/claude/dtandroid/engine/$h" "$APP/app/src/main/cpp/$h"; }
done
# small synthetic raw for the diagnostics GPU/CPU test
TI=${DT_TEST_IMAGE:-/home/claude/work/samples/test-small.dng}
[ -f "$TI" ] || python3 -I "$HERE/tools/make_test_dng.py" "$TI"
# this box: SDK + system cmake (Android Studio uses its own SDK cmake instead)
printf "sdk.dir=%s\ncmake.dir=/usr\n" "$ANDROID_HOME" > "$APP/local.properties"

cd "$APP"
nice -n 15 "$GRADLE" assembleDebug --console=plain -q 2>&1 | grep -v "Picked up" || true
APK=$APP/app/build/outputs/apk/debug/app-debug.apk
[ -f "$APK" ] || { echo "build failed" >&2; exit 1; }
"$HERE/tools/check_apk.sh" "$APK" "$(ls "$DIST"/lib/*.so | wc -l)"
mkdir -p "$(dirname "$OUT")"
cp "$APK" "$OUT"
"$GRADLE" --stop -q 2>/dev/null | grep -v "Picked up" || true   # free the daemon's memory for the other agents
echo "$OUT ($(du -h "$OUT" | cut -f1))"
