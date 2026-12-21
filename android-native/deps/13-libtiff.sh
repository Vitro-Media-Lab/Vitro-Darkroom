#!/bin/bash
# libtiff (cmake): jpeg + zlib only
set -euo pipefail; source /home/claude/dtandroid/android-native/env.sh
T=v4.7.0; S=$SRCROOT/libtiff; B=$BUILDROOT/libtiff
an_fetch_git https://gitlab.com/libtiff/libtiff.git $T $S
an_cmake $S $B -DBUILD_SHARED_LIBS=ON -Dtiff-tools=OFF -Dtiff-tests=OFF -Dtiff-contrib=OFF -Dtiff-docs=OFF -Dtiff-opengl=OFF \
  -Djbig=OFF -Dlerc=OFF -Dlzma=OFF -Dzstd=OFF -Dwebp=OFF -Dlibdeflate=OFF -Djpeg=ON -Dzlib=ON -Dpixarlog=ON -Dcxx=OFF -Djpeg12=OFF
