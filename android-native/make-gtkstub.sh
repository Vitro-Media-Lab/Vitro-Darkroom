#!/bin/bash
# Regenerate and build libdtgtkstub.so from the compiled darktable objects (lib_darktable, static libs,
# plugins compiled so far). Run after a link fails on GUI symbols; rerun after plugins compile.
set -euo pipefail; source /home/claude/dtandroid/android-native/env.sh
B=$BUILDROOT/dt-android
OUT=$BUILDROOT/dtgtkstub; mkdir -p $OUT
H=/usr/lib/x86_64-linux-gnu
GUI="$H/libgtk-3.so.0 $H/libgdk-3.so.0 $H/libpango-1.0.so.0 $H/libpangocairo-1.0.so.0 $H/libcairo.so.2
     $H/libcairo-gobject.so.2 $H/libgdk_pixbuf-2.0.so.0 $H/libatk-1.0.so.0 $H/libharfbuzz.so.0 $H/librsvg-2.so.2"
SYSLIB=$SYSROOT/usr/lib/$TARGET
REAL="$(ls $PREFIX/lib/lib*.so | grep -v libdtgtkstub) $SYSLIB/$ANDROID_API/libc.so $SYSLIB/$ANDROID_API/libm.so
      $SYSLIB/$ANDROID_API/libdl.so $SYSLIB/$ANDROID_API/liblog.so $SYSLIB/$ANDROID_API/libvulkan.so
      $SYSLIB/$ANDROID_API/libandroid.so $SYSLIB/$ANDROID_API/libz.so $SYSLIB/libc++_shared.so
      $TC/lib/clang/21/lib/linux/aarch64/libomp.so"
python3 -I $AN_DIR/gen_gtkstub.py --nm $NM_A --out $OUT/libdtgtkstub.c --list $OUT/symbols.txt \
  --objs $B/bin $B/lib --libs $REAL --gui-libs $GUI || rc=$?
$CC_A -O1 -g0 -shared -fPIC -Wl,-soname,libdtgtkstub.so -Wl,-z,max-page-size=16384 \
  -o $PREFIX/lib/libdtgtkstub.so $OUT/libdtgtkstub.c -llog
cp $OUT/libdtgtkstub.c $OUT/symbols.txt $AN_DIR/ 2>/dev/null || true
echo "libdtgtkstub.so: $(grep -c '^F' $OUT/symbols.txt) functions, $(grep -c '^D' $OUT/symbols.txt) data"
exit ${rc:-0}
