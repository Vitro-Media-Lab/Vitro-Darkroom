#!/bin/bash
# lensfun 0.3.4 (cmake, glib from the prefix) + its version_1 database in share/lensfun
set -euo pipefail; source /home/claude/dtandroid/android-native/env.sh
T=v0.3.4; S=$SRCROOT/lensfun; B=$BUILDROOT/lensfun
an_fetch_git https://github.com/lensfun/lensfun $T $S
an_cmake $S $B -DBUILD_STATIC=OFF -DBUILD_TESTS=OFF -DBUILD_LENSTOOL=OFF -DBUILD_DOC=OFF -DBUILD_FOR_SSE=OFF -DBUILD_FOR_SSE2=OFF \
  -DINSTALL_HELPER_SCRIPTS=OFF -DINSTALL_PYTHON_MODULE=OFF -DLENSFUN_INSTALL_DATA_DIR=share/lensfun
