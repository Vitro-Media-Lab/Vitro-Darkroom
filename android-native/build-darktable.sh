#!/bin/bash
# Cross-build darktable (lib_darktable + the iop/imageio plugins the headless pipe needs) for
# arm64-v8a / API 29 in /home/claude/work/dt-android, build dir /home/claude/work/build/dt-android.
#   build-darktable.sh configure   (re)run cmake
#   build-darktable.sh build       build the targets (default: configure if needed, then build)
set -euo pipefail; source /home/claude/dtandroid/android-native/env.sh
SRC=/home/claude/work/dt-android
BLD=$BUILDROOT/dt-android
# Elijah's 14 modules + what the default pipe always has + mask manager
# + every module in PRODUCTION.md's scope (modules agent, Dec 14)
IOPS="rawprepare temperature highlights demosaic denoiseprofile flip exposure colorin channelmixerrgb
      contrastntexture sharpen sigmoid spektrafilm colorout gamma finalscale demosaicscale crop
      overexposed rawoverexposed mask_manager
      hotpixels cacorrect lens ashift colorbalancergb toneequal filmicrgb agx rgbcurve rgblevels
      colorzones primaries bilat diffuse hazeremoval cacorrectrgb vignette grain borders dither"
IMAGEIO="jpeg tiff png disk"
TARGETS="lib_darktable $IOPS $IMAGEIO dte dte-cli"
ARCHFLAGS="-march=armv8-a -mtune=cortex-a78 -moutline-atomics"  # ARMv8.0-safe: Play installs on A53/A73-era phones; LSE via runtime dispatch
SHIM_INC=$PREFIX/gtkshim/include

configure() {
  mkdir -p $BLD
  env $PKG_CONFIG_TARGET_ENV cmake -S $SRC -B $BLD -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE=$CMAKE_TOOLCHAIN \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_INSTALL_PREFIX=/dtandroid \
    -DCMAKE_PREFIX_PATH=$PREFIX \
    -DCMAKE_C_FLAGS="$ARCHFLAGS" -DCMAKE_CXX_FLAGS="$ARCHFLAGS" \
    -DCMAKE_SHARED_LINKER_FLAGS="-L$PREFIX/lib -Wl,-z,max-page-size=16384" \
    -DCMAKE_MODULE_LINKER_FLAGS="-L$PREFIX/lib -Wl,-z,max-page-size=16384" \
    -DCMAKE_EXE_LINKER_FLAGS="-L$PREFIX/lib -Wl,-z,max-page-size=16384" \
    -DBINARY_PACKAGE_BUILD=ON \
    -DUSE_LUA=OFF -DUSE_MAP=OFF -DUSE_COLORD=OFF -DUSE_KWALLET=OFF -DUSE_LIBSECRET=OFF -DUSE_CAMERA_SUPPORT=OFF \
    -DUSE_GRAPHICSMAGICK=OFF -DUSE_IMAGEMAGICK=OFF -DUSE_OPENJPEG=OFF -DUSE_JXL=OFF -DUSE_WEBP=OFF -DUSE_AVIF=OFF \
    -DUSE_HEIF=OFF -DUSE_XCF=OFF -DUSE_ISOBMFF=OFF -DUSE_LIBRAW=OFF -DUSE_OPENEXR=OFF -DUSE_GMIC=OFF -DUSE_ICU=OFF \
    -DUSE_OPENCV=OFF -DUSE_SDL2=OFF -DUSE_PORTMIDI=OFF -DUSE_WAYLAND=OFF -DBUILD_PRINT=OFF -DBUILD_CMSTEST=OFF \
    -DBUILD_RS_IDENTIFY=OFF -DUSE_XMLLINT=OFF -DTESTBUILD_OPENCL_PROGRAMS=OFF -DUSE_OPENMP=ON -DUSE_MCP=OFF \
    -DUSE_AI=OFF -DUSE_UNITY=OFF -DBUILD_TESTING=OFF \
    -DDTE_SOURCE_DIR=/home/claude/dtandroid/engine \
    -DUSE_OPENCL=ON -DUSE_DTVK=ON -DDTVK_SPV_DIR=/home/claude/dtandroid/kernels/spv \
    -DPangoCairo_INCLUDE_DIR=$SHIM_INC/pango-1.0 -DPangoCairo_LIBRARY=$PREFIX/lib/libdtgtkstub.so \
    -DLIBXML2_LIBRARY=$PREFIX/lib/libxml2.so -DLIBXML2_INCLUDE_DIR=$PREFIX/include/libxml2 \
    -DRsvg2_INCLUDE_DIR=$SHIM_INC/librsvg-2.0 -DRsvg2_LIBRARY=$PREFIX/lib/libdtgtkstub.so \
    -DOpenMP_C_FLAGS="-fopenmp" -DOpenMP_CXX_FLAGS="-fopenmp" -DOpenMP_C_LIB_NAMES=omp -DOpenMP_CXX_LIB_NAMES=omp \
    -DOpenMP_omp_LIBRARY=$TC/lib/clang/21/lib/linux/aarch64/libomp.so \
    -DCURL_FOUND=OFF -DCMAKE_DISABLE_FIND_PACKAGE_CURL=ON -DCMAKE_DISABLE_FIND_PACKAGE_LibArchive=ON \
    -DCMAKE_DISABLE_FIND_PACKAGE_Potrace=ON -DCMAKE_DISABLE_FIND_PACKAGE_IsoCodes=ON \
    -DCMAKE_DISABLE_FIND_PACKAGE_Imath=ON -DCMAKE_DISABLE_FIND_PACKAGE_Gphoto2=ON \
    2>&1 | tee $AN_DIR/logs/dt-configure.log | tail -40
}

build() {
  # GUI symbols the stub does not cover yet show up as link errors: regenerate libdtgtkstub.so from
  # the objects and link again (at most twice: plugins only compile after libdarktable links)
  for pass in 1 2 3; do
    $NICE ninja -C $BLD -j$JOBS -k 0 $TARGETS > $AN_DIR/logs/dt-build.log 2>&1 && break
    grep -q "undefined symbol" $AN_DIR/logs/dt-build.log || break
    [ $pass = 3 ] && break
    $AN_DIR/make-gtkstub.sh > $AN_DIR/logs/gtkstub.log 2>&1 || { cat $AN_DIR/logs/gtkstub.log; break; }
  done
  grep -E "error|FAILED|^ninja" $AN_DIR/logs/dt-build.log | head -80
}

case "${1:-all}" in
  configure) configure ;;
  build) build ;;
  all) [ -f $BLD/build.ninja ] || configure; build ;;
esac
