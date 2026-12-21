#!/bin/bash
# Stage the Android build into /home/claude/work/android-prefix/dist:
#   dist/lib/*.so                      jniLibs, flat: libdarktable, libdte, libdtgtkstub, deps, libomp, libc++_shared
#                                      and every darktable module as libdtiop_<op>.so, libdtformat_<name>.so,
#                                      libdtstorage_<name>.so (android patches 0003/0004). The JNI sets
#                                      DTE_MODULEDIR=applicationInfo.nativeLibraryDir; needs extracted native libs.
#   dist/share/darktable/              datadir (kernels-spv, rawspeed/cameras.xml, noiseprofiles.json, wb_presets.json,
#                                      darktableconfig.xml, spektrafilm/packs/<hash>/)
#   dist/share/lensfun/version_1/      lensfun db (darktable looks in <datadir>/../lensfun/version_N)
#   dist/include/dte.h
#   dist/bin/dte-cli                   engine test driver for adb shell (not packaged in the APK)
#   dist-debug/                        the same ELF files unstripped, for ndk-stack / addr2line
# Everything is stripped (--strip-unneeded) in dist/. Rerunnable; dist/ is recreated.
set -euo pipefail; source /home/claude/dtandroid/android-native/env.sh
B=$BUILDROOT/dt-android
SRC=/home/claude/work/dt-android
D=$PREFIX/dist; DBG=$PREFIX/dist-debug
rm -rf $D $DBG; mkdir -p $D/lib $D/share/darktable $D/include $DBG/lib
SYSLIBS="libc.so libm.so libdl.so liblog.so libvulkan.so libandroid.so libz.so"

put() { # src dst-dir  -> copies unstripped to dist-debug and stripped to dist
  local src=$1 rel=$2 name=${3:-$(basename $1)}
  mkdir -p $D/$rel $DBG/$rel
  cp -L $src $DBG/$rel/$name
  $STRIP_A --strip-unneeded -o $D/$rel/$name $src
}

# 1. darktable + plugins (+ libdte when built)
put $B/bin/libdarktable.so lib
if [ -f $B/lib/darktable/libdte.so ]; then put $B/lib/darktable/libdte.so lib; else echo "WARNING: libdte.so not built"; fi
# dte-cli: test driver for adb shell runs (not for the APK): LD_LIBRARY_PATH=<dir with dist/lib> ./dte-cli ...
[ -f $B/bin/dte-cli ] && put $B/bin/dte-cli bin
for f in $B/lib/darktable/plugins/libdtiop_*.so $B/lib/darktable/plugins/imageio/format/libdtformat_*.so \
         $B/lib/darktable/plugins/imageio/storage/libdtstorage_*.so; do
  put $f lib
done

# 2. NEEDED closure from the prefix, plus NDK runtime libs
OMP=$TC/lib/clang/21/lib/linux/aarch64/libomp.so
CXX=$SYSROOT/usr/lib/$TARGET/libc++_shared.so
declare -A done_
queue="$(find $D/lib -name '*.so') $(ls $D/bin/* 2>/dev/null)"
while [ -n "$queue" ]; do
  next=""
  for f in $queue; do
    for n in $($READELF_A -d $f | awk '/NEEDED/ {gsub(/[\[\]]/,"",$NF); print $NF}'); do
      [ -n "${done_[$n]:-}" ] && continue
      done_[$n]=1
      case " $SYSLIBS " in *" $n "*) continue ;; esac
      [ -f $D/lib/$n ] && continue
      if [ "$n" = libomp.so ]; then src=$OMP
      elif [ "$n" = libc++_shared.so ]; then src=$CXX
      elif [ -f $PREFIX/lib/$n ]; then src=$PREFIX/lib/$n
      else echo "WARNING: NEEDED $n (by $(basename $f)) not found"; continue; fi
      put $src lib $n
      next="$next $D/lib/$n"
    done
  done
  queue=$next
done

# 3. datadir
DD=$D/share/darktable
mkdir -p $DD/kernels-spv $DD/rawspeed
for f in /home/claude/dtandroid/kernels/spv/*.spv; do
  case $f in *.invalid.spv) continue ;; esac
  cp $f $DD/kernels-spv/
done
cp /home/claude/dtandroid/kernels/spv/programs.conf $DD/kernels-spv/
cp $SRC/src/external/rawspeed/data/cameras.xml $DD/rawspeed/
cp $SRC/data/noiseprofiles.json $SRC/data/wb_presets.json $DD/
[ -f $B/share/darktable/darktableconfig.xml ] && cp $B/share/darktable/darktableconfig.xml $B/share/darktable/darktableconfig.dtd $DD/ 2>/dev/null || \
  cp $B/data/darktableconfig.xml $DD/ 2>/dev/null || true
cp -r $PREFIX/share/spektrafilm-dist/spektrafilm $DD/
cp $PREFIX/share/spektrafilm-dist/SOURCE.txt $DD/spektrafilm/SOURCE.txt
mkdir -p $D/share/lensfun
cp -r $PREFIX/share/lensfun/version_1 $D/share/lensfun/

# 4. header
cp /home/claude/dtandroid/engine/dte.h /home/claude/dtandroid/engine/dte_ext.h $D/include/

# 5. manifest
{
  echo "darktable for Android, arm64-v8a, minSdk 29, NDK $NDK_VERSION"
  echo "darktable tree: $(git -C $SRC log --oneline | head -1) (base 022da78 + patches)"
  git -C $SRC log --format='  %s' $(git -C $SRC rev-list --max-parents=0 HEAD)..HEAD
  echo "spektrafilm pack: $(head -1 $PREFIX/share/spektrafilm-dist/SOURCE.txt)"
  echo
  echo "jniLibs (dist/lib/*.so, flat; darktable modules are libdtiop_* / libdtformat_* / libdtstorage_*):"
  (cd $D/lib && ls -1 *.so | sed 's/^/  /')
  echo "module dir: none. JNI sets DTE_MODULEDIR=applicationInfo.nativeLibraryDir before dte_init; the APK must"
  echo "  extract native libs (useLegacyPackaging=true / extractNativeLibs=true) so darktable can list that dir."
  echo "asset zip: dist/share -> <filesDir>/share. datadir = <filesDir>/share/darktable; lensfun: <filesDir>/share/lensfun"
  echo "sizes: $(du -sh $D/lib | cut -f1) jniLibs ($(ls $D/lib/libdt{iop,format,storage}_*.so | wc -l) modules), $(du -sh $D/share | cut -f1) share"
} > $D/MANIFEST.txt
cat $D/MANIFEST.txt | tail -5
