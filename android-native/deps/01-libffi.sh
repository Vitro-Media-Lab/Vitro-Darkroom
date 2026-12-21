#!/bin/bash
# libffi (autotools release tarball) -> shared libffi.so
set -euo pipefail; source /home/claude/dtandroid/android-native/env.sh
V=3.8.3; S=$SRCROOT/libffi-$V; B=$BUILDROOT/libffi
an_fetch_tar https://github.com/libffi/libffi/releases/download/v$V/libffi-$V.tar.gz libffi-$V.tar.gz $S
an_autotools_env
rm -rf $B; mkdir -p $B; cd $B
$S/configure --host=$TARGET --prefix=$PREFIX --libdir=$PREFIX/lib --enable-shared --disable-static --disable-docs --disable-multi-os-directory
$NICE make -j$JOBS
make install
