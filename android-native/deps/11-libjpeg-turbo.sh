#!/bin/bash
# libjpeg-turbo (cmake), shared libjpeg.so only
set -euo pipefail; source /home/claude/dtandroid/android-native/env.sh
T=3.1.2; S=$SRCROOT/libjpeg-turbo; B=$BUILDROOT/libjpeg-turbo
an_fetch_git https://github.com/libjpeg-turbo/libjpeg-turbo $T $S
an_cmake $S $B -DENABLE_SHARED=ON -DENABLE_STATIC=OFF -DWITH_TURBOJPEG=OFF -DWITH_JPEG8=ON -DWITH_TOOLS=OFF -DWITH_TESTS=OFF \
  -DCMAKE_SYSTEM_PROCESSOR=aarch64
