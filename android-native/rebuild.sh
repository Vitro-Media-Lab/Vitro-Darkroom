#!/bin/bash
# One-shot: pick up the latest host patch series + engine sources, rebuild, restage, check.
set -euo pipefail
cd /home/claude/dtandroid/android-native
./sync-tree.sh
./build-darktable.sh configure > logs/dt-configure.log 2>&1 || { tail -20 logs/dt-configure.log; exit 1; }
./build-darktable.sh build
./stage-dist.sh > logs/stage.log 2>&1
python3 -I check-dist.py
