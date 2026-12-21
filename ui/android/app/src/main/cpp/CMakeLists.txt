# libdtjni: JNI layer between RealEngine.kt and the darktable engine (dte.h).
#
# libdte / libdarktable are NOT linked here. dtjni dlopen()s them at runtime and
# resolves the dte_* entry points with dlsym, so:
#  - this library builds before the prebuilt darktable libs exist,
#  - a missing or broken native engine is reported to the UI (dlerror text) and
#    the app falls back to FakeEngine instead of crashing in System.loadLibrary,
#  - optional newer entry points (e.g. dte_set_gpu) are used only when present.
cmake_minimum_required(VERSION 3.22)
project(dtjni C)

set(CMAKE_C_STANDARD 11)
add_library(dtjni SHARED dtjni.c dtjni_lib.c vkdiag.c crash.c)
target_compile_options(dtjni PRIVATE -Wall -Wextra -Wno-unused-parameter -O2)
target_link_libraries(dtjni PRIVATE android jnigraphics log dl vulkan)
