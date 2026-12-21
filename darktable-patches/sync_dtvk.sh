#!/usr/bin/env bash
# copy the canonical dtvk sources (dtandroid/shim/src) into a darktable tree
set -e
TREE=${1:-/home/claude/work/dt-host}
S=/home/claude/dtandroid/shim/src
D="$TREE/src/common/dtvk"
mkdir -p "$D"
cp "$S/dtvk_opencl.c" "$D/dtvk_core.c"
cp "$S/dtvk_core.h" "$S/dtvk_reflect.h" "$S/dtvk_reflect.c" "$D/"
echo "synced dtvk sources into $D"
