#!/bin/bash
# libxml2 (cmake), minimal: darktable styles/presets XML import-export (a .dtstyle preset needs it)
set -euo pipefail; source /home/claude/dtandroid/android-native/env.sh
V=2.13.9; S=$SRCROOT/libxml2-$V; B=$BUILDROOT/libxml2
an_fetch_tar https://download.gnome.org/sources/libxml2/2.13/libxml2-$V.tar.xz libxml2-$V.tar.xz $S
an_cmake $S $B -DBUILD_SHARED_LIBS=ON -DLIBXML2_WITH_PYTHON=OFF -DLIBXML2_WITH_LZMA=OFF -DLIBXML2_WITH_ZLIB=OFF \
  -DLIBXML2_WITH_ICONV=ON -DLIBXML2_WITH_ICU=OFF -DLIBXML2_WITH_TESTS=OFF -DLIBXML2_WITH_PROGRAMS=OFF \
  -DLIBXML2_WITH_HTTP=OFF -DLIBXML2_WITH_FTP=OFF -DLIBXML2_WITH_MODULES=OFF -DLIBXML2_WITH_DEBUG=OFF
