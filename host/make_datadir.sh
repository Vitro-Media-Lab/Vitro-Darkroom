#!/usr/bin/env bash
# Assemble an x86 darktable datadir for dte (same layout the APK asset zip uses):
#   <root>/share/darktable/{darktableconfig.xml, noiseprofiles.json, ..., kernels-spv/,
#                           rawspeed/cameras.xml, spektrafilm/packs/<lut hash>/}
# dte_init(datadir=<root>/share/darktable) sets XDG_DATA_HOME=<root>/share, so spektrafilm
# finds the pack at $XDG_DATA_HOME/darktable/spektrafilm.
set -e
BUILD=${1:-/home/claude/work/dt-host/build}
SRC=${2:-/home/claude/work/dt-host}
ROOT=${3:-/home/claude/work/dt-host-data}
# spektrafilm in the download layout (same as the Android build): <datadir>/spektrafilm/packs/<lut hash>/
# with the hand-install dir <datadir>/spektrafilm itself left empty
SFDIST=${SFDIST:-/home/claude/work/android-prefix/share/spektrafilm-dist/spektrafilm}
D="$ROOT/share/darktable"
rm -rf "$D"
mkdir -p "$D/rawspeed"
cp -a "$BUILD/share/darktable/." "$D/"
rm -rf "$D/CMakeFiles" "$D/cmake_install.cmake"
cp "$SRC/src/external/rawspeed/data/cameras.xml" "$D/rawspeed/"
rm -rf "$D/kernels-spv" && cp -a /home/claude/dtandroid/kernels/spv "$D/kernels-spv" && rm -rf "$D/kernels-spv/logs"
if [ -d "$SFDIST/packs" ]; then
  mkdir -p "$D/spektrafilm" && cp -a "$SFDIST/." "$D/spektrafilm/"
  ls "$D/spektrafilm/packs"
else
  echo "warning: no spektrafilm dist at $SFDIST" >&2
fi
du -sh "$D" | cut -f1
