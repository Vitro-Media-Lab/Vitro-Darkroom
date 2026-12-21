# CMake toolchain wrapper: arm64-v8a, API 29, NDK r30, prefix /home/claude/work/android-prefix.
# Wraps the NDK's own android.toolchain.cmake and pins the search roots to our prefix.
set(ANDROID_NDK "/home/claude/tools/android-sdk/ndk/30.0.16248370" CACHE PATH "")
set(ANDROID_ABI "arm64-v8a" CACHE STRING "")
set(ANDROID_PLATFORM "android-29" CACHE STRING "")
set(ANDROID_STL "c++_shared" CACHE STRING "")
set(ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES ON CACHE BOOL "")
include("${ANDROID_NDK}/build/cmake/android.toolchain.cmake")

set(AN_PREFIX "/home/claude/work/android-prefix")
# find_* look in the NDK sysroot and our prefix only, never in host /usr
list(APPEND CMAKE_FIND_ROOT_PATH "${AN_PREFIX}")
set(CMAKE_FIND_ROOT_PATH_MODE_PROGRAM NEVER)
set(CMAKE_FIND_ROOT_PATH_MODE_LIBRARY ONLY)
set(CMAKE_FIND_ROOT_PATH_MODE_INCLUDE ONLY)
set(CMAKE_FIND_ROOT_PATH_MODE_PACKAGE ONLY)
# pkg-config: only .pc files from our prefix
set(ENV{PKG_CONFIG_LIBDIR} "${AN_PREFIX}/lib/pkgconfig:${AN_PREFIX}/share/pkgconfig")
set(ENV{PKG_CONFIG_PATH} "")
set(ENV{PKG_CONFIG_SYSROOT_DIR} "")
set(PKG_CONFIG_EXECUTABLE "/usr/bin/pkg-config" CACHE FILEPATH "")
# no RUNPATH pointing at the build machine; the APK loader finds libs in the app's lib dir
set(CMAKE_SKIP_RPATH ON CACHE BOOL "")
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
