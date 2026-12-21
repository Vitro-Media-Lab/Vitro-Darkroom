# dt-darkroom APK: how it is put together

Build: `dtandroid/apk/package.sh [out.apk]` (default /mnt/user-data/outputs/dt-darkroom.apk). Debug-signed.
Static check of any APK: `dtandroid/apk/tools/check_apk.sh app.apk [min_libs]`.

## Native code
- `app/src/main/cpp`: libdtjni (C, CMake via externalNativeBuild, NDK 30.0.16248370, arm64-v8a only).
  It does not link darktable: it dlopen()s `libdte.so` (then `libdarktable.so`) and dlsym()s the dte.h v1
  entry points. A missing or broken engine becomes a banner + FakeEngine instead of a crash, and optional
  newer entry points (`dte_set_gpu`) are used only when exported.
- Also in libdtjni: stdout/stderr -> logcat (tag `darktable`), Vulkan capability report (vkdiag.c),
  bitmap rendering (AndroidBitmap_lockPixels, RGBA8 written in place by dte_render), cancel flags.
- jniLibs = every `dist/lib/*.so` (49: libdarktable, libdte, deps, 21 libdtiop_*, libdtformat_*,
  libdtstorage_disk, libdtgtkstub, libomp, libc++_shared), staged by Gradle task `stageDtDist`.
- `useLegacyPackaging = true` (manifest extractNativeLibs=true): darktable lists its module dir, so the libs
  must exist as files in nativeLibraryDir; DTE_MODULEDIR points there. Plugins never live in filesDir
  (W^X blocks exec from app data for targetSdk >= 29). Old dist layouts with lib/darktable/plugins are still
  handled (renamed into jniLibs + symlink farm via assets/dt/plugins.txt).

## Data
- `assets/dt/darktable-data.zip` = dist/share (darktable/ with kernels-spv, rawspeed, spektrafilm pack 565f4ec4,
  configs; lensfun/), extracted to `filesDir/share` on first run and whenever the APK version changes.
- `assets/dt/preset.xmp` (preset14.xmp): applied to images whose history has no spektrafilm.
- `assets/dt/test-image.dng`: 1.4 MB synthetic RGGB DNG (tools/make_test_dng.py) for the diagnostics
  GPU vs CPU test; also opened at startup so there is a picture immediately.

## Runtime environment (set before dte_init, EngineFactory / DataInstaller)
HOME=filesDir, TMPDIR=cacheDir, XDG_CACHE_HOME=cacheDir, XDG_CONFIG_HOME=filesDir/config,
DTE_MODULEDIR=nativeLibraryDir, DTE_EXTRA_ARGS="--conf resourcelevel=small" on phones under 6 GB.
dte_init(datadir=filesDir/share/darktable, configdir=filesDir/config/darktable, cachedir=cacheDir/darktable,
use_gpu = Vulkan 1.1 device present). dte sets XDG_DATA_HOME=filesDir/share.

## Engine selection
RealEngine (GPU if dtvk started, else CPU) or FakeEngine with a banner saying why. Vulkan missing means
CPU darktable, not the fake engine (more useful; flag FAKE_WITHOUT_VULKAN in EngineFactory). The top bar
chip shows GPU / CPU / FAKE; tapping it opens diagnostics.

## Diagnostics (menu > diagnostics)
Backend and engine library, device RAM / app RSS / heaps, Vulkan device, driver, API, shaderFloat64,
variablePointers, int8 / 8-bit storage, float16, float controls, limits, memory heaps. "run test" renders
the test DNG + preset at 1024 px on the GPU (main process) and on the CPU (separate process :cpudiag,
because dte_init is once per process; in-process if dte_set_gpu exists) and shows both times, max / mean
per-channel difference, pixels off by more than 2, and per-module device/timing from dte_last_pipe_stats_json.

## Known limits (dte v1)
- No undo/history_end in dte: the Kotlin HistoryStack drives undo/redo/before-after and pushes diffs to the
  engine before each render. Array params (color calibration channel mixer rows, rawprepare black levels)
  are UI-only until dte can set arrays; diagnostics lists them.
- White balance temperature/tint is an approximation around as-shot (no camera-matrix call in dte).
- Spektrafilm stock list is the hard-coded one (hashes match darktable); dte has no pack listing call.
