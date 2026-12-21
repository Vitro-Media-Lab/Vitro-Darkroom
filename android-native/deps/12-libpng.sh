#!/bin/bash
# libpng (cmake), zlib from the NDK
set -euo pipefail; source /home/claude/dtandroid/android-native/env.sh
T=v1.6.50; S=$SRCROOT/libpng; B=$BUILDROOT/libpng
an_fetch_git https://github.com/pnggroup/libpng $T $S
an_cmake $S $B -DPNG_SHARED=ON -DPNG_STATIC=OFF -DPNG_TESTS=OFF -DPNG_TOOLS=OFF -DPNG_FRAMEWORK=OFF -DPNG_HARDWARE_OPTIMIZATIONS=ON
