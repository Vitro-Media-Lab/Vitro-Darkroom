#!/bin/bash
# zlib comes from the NDK (libz.so is an Android system library); just give pkg-config a zlib.pc
set -euo pipefail; source /home/claude/dtandroid/android-native/env.sh
mkdir -p $PREFIX/lib/pkgconfig
V=$(grep '#define ZLIB_VERSION ' $SYSROOT/usr/include/zlib.h | awk '{print $3}' | tr -d '"')
cat > $PREFIX/lib/pkgconfig/zlib.pc <<PC
Name: zlib
Description: zlib from the Android NDK sysroot (system libz.so)
Version: $V
Libs: -lz
Cflags:
PC
