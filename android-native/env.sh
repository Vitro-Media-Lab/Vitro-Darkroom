# Common environment for the arm64-v8a / API 29 cross builds. Source this.
export ANDROID_SDK_ROOT=/home/claude/tools/android-sdk
export NDK_VERSION=30.0.16248370
export ANDROID_NDK_ROOT=$ANDROID_SDK_ROOT/ndk/$NDK_VERSION
export ANDROID_NDK_HOME=$ANDROID_NDK_ROOT
export ANDROID_API=29
export ANDROID_ABI=arm64-v8a
export TARGET=aarch64-linux-android
export TC=$ANDROID_NDK_ROOT/toolchains/llvm/prebuilt/linux-x86_64
export SYSROOT=$TC/sysroot
export PREFIX=/home/claude/work/android-prefix
export SRCROOT=/home/claude/work/src
export BUILDROOT=/home/claude/work/build
export AN_DIR=/home/claude/dtandroid/android-native
export CMAKE_TOOLCHAIN=$AN_DIR/android-toolchain.cmake
export MESON_CROSS=$AN_DIR/android-cross.ini
export JOBS=2
# autotools style variables (used only by scripts that need them)
export CC_A="$TC/bin/${TARGET}${ANDROID_API}-clang"
export CXX_A="$TC/bin/${TARGET}${ANDROID_API}-clang++"
export AR_A=$TC/bin/llvm-ar
export RANLIB_A=$TC/bin/llvm-ranlib
export STRIP_A=$TC/bin/llvm-strip
export NM_A=$TC/bin/llvm-nm
export READELF_A=$TC/bin/llvm-readelf
# pkg-config for target builds: only the prefix, never host .pc files
export PKG_CONFIG_TARGET_ENV="PKG_CONFIG_LIBDIR=$PREFIX/lib/pkgconfig:$PREFIX/share/pkgconfig PKG_CONFIG_PATH= PKG_CONFIG_SYSROOT_DIR="
# nice for every build step (PLAN CPU budget)
NICE="nice -n 10"

# Helpers
an_fetch_git() { # url tag dir
  local url=$1 tag=$2 dir=$3
  if [ ! -d "$dir/.git" ]; then
    git -c advice.detachedHead=false clone --depth 1 --branch "$tag" "$url" "$dir"
  fi
}
an_fetch_tar() { # url file dir(strip 1)
  local url=$1 file=$2 dir=$3
  mkdir -p $SRCROOT/dl
  if [ ! -f "$SRCROOT/dl/$file" ]; then
    curl -fsSL -o "$SRCROOT/dl/$file.part" "$url" || { echo "download failed: $url"; return 1; }
    mv -f "$SRCROOT/dl/$file.part" "$SRCROOT/dl/$file"
  fi
  if [ ! -d "$dir" ]; then mkdir -p "$dir" && tar -xf "$SRCROOT/dl/$file" -C "$dir" --strip-components=1; fi
}
an_cmake() { # srcdir builddir [extra args]
  local src=$1 bld=$2; shift 2
  env $PKG_CONFIG_TARGET_ENV cmake -S "$src" -B "$bld" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE=$CMAKE_TOOLCHAIN \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_INSTALL_PREFIX=$PREFIX \
    -DCMAKE_INSTALL_LIBDIR=lib \
    -DCMAKE_PREFIX_PATH=$PREFIX \
    "$@"
  $NICE ninja -C "$bld" -j$JOBS
  ninja -C "$bld" install
}
an_meson() { # srcdir builddir [extra args]
  local src=$1 bld=$2; shift 2
  if [ ! -f "$bld/build.ninja" ]; then
    env $PKG_CONFIG_TARGET_ENV meson setup "$bld" "$src" --cross-file $MESON_CROSS \
      --prefix=$PREFIX --libdir=lib --buildtype=release -Ddefault_library=shared \
      --wrap-mode=nodownload "$@"
  else
    env $PKG_CONFIG_TARGET_ENV meson configure "$bld" "$@" >/dev/null
  fi
  env $PKG_CONFIG_TARGET_ENV $NICE ninja -C "$bld" -j$JOBS
  env $PKG_CONFIG_TARGET_ENV meson install -C "$bld" --no-rebuild
}
an_autotools_env() {
  export CC="$CC_A" CXX="$CXX_A" AR=$AR_A RANLIB=$RANLIB_A STRIP=$STRIP_A NM=$NM_A
  export CFLAGS="-O2 -fPIC" CXXFLAGS="-O2 -fPIC" CPPFLAGS="-I$PREFIX/include" LDFLAGS="-L$PREFIX/lib -Wl,-z,max-page-size=16384"
  export PKG_CONFIG_LIBDIR=$PREFIX/lib/pkgconfig:$PREFIX/share/pkgconfig PKG_CONFIG_PATH=
}
