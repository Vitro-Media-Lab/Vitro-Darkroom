#!/bin/bash
# expat (cmake), for exiv2 XMP
set -euo pipefail; source /home/claude/dtandroid/android-native/env.sh
T=R_2_7_1; S=$SRCROOT/libexpat; B=$BUILDROOT/expat
an_fetch_git https://github.com/libexpat/libexpat $T $S
an_cmake $S/expat $B -DEXPAT_BUILD_TOOLS=OFF -DEXPAT_BUILD_EXAMPLES=OFF -DEXPAT_BUILD_TESTS=OFF -DEXPAT_BUILD_DOCS=OFF \
  -DEXPAT_SHARED_LIBS=ON -DEXPAT_BUILD_PKGCONFIG=ON
