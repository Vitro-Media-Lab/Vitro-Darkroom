# Vitro Darkroom

A raw photo editor for Android that runs darktable's own processing engine on the phone.
Edits are darktable history, the modules are darktable's modules, and an edit round-trips through
an XMP sidecar with desktop darktable.

This is an independent port. It is not made or endorsed by the darktable project.

## What it does

- Opens raw files from most cameras (darktable's rawspeed decoder), plus JPEG, PNG and TIFF.
- Scene-referred workflow with darktable's modules: white balance, highlights, demosaic, denoise
  (profiled), lens correction (Lensfun database included), crop and rotate/perspective, exposure,
  color calibration, color balance rgb, tone equalizer, sigmoid, filmic rgb, AgX, spektrafilm
  (every film and paper profile in the installed pack), curves, levels, color zones, local contrast,
  diffuse or sharpen, sharpen, haze removal, vignette, grain, framing and more.
- Panels are generated from darktable's own parameter introspection, with hand-tuned layouts for
  the important modules. darktable's built-in module presets, `.dtstyle` styles (apply and save),
  undo/redo and history (compress, jump) backed by darktable's history.
- XMP sidecars read and written in desktop darktable's format.
- Export JPEG or 16-bit TIFF at 2048, 4096 or full size, in the background with progress and cancel.

Not in the app (stated in About): drawn and parametric masks, retouch and liquify, HDR merge and
panorama, the tone equalizer masking view. GPU processing (darktable's OpenCL kernels on Vulkan) is
experimental and off by default.

## Privacy

No network access at all (the app does not request the INTERNET permission), no accounts, no
analytics, no ads. Photos are read through Android's file picker and exports go to
`Pictures/Vitro Darkroom`. Crash reports are written to the app's private storage and only leave the
phone if you copy them out yourself. See [PRIVACY.md](PRIVACY.md).

## How it is built

```
darktable (release-5.8.0 + darktable-patches/)    cross-built for arm64-v8a, API 29, NDK r30
  libdarktable.so + one .so per module            headless: GTK calls go to a logging stub
  libdte.so (engine/)                             small C API the app calls: open, params JSON,
                                                  history, render into a bitmap, export, XMP
app (ui/android)                                  Kotlin + Jetpack Compose
  libdtjni.so (app/src/main/cpp)                  JNI glue; dlopen()s libdte at runtime
```

| path | what |
| --- | --- |
| `engine/` | the dte engine API (dte.h, dte_ext.h) over libdarktable, its tests and module catalog |
| `darktable-patches/` | every change to darktable, as a numbered patch series |
| `android-native/` | cross-build scripts: dependencies (`deps/`), darktable, the GTK stub, `dist/` staging and checks |
| `kernels/` | darktable's OpenCL kernels compiled to SPIR-V with clspv (experimental GPU path) |
| `shim/` | dtvk: darktable's OpenCL layer implemented on Vulkan compute |
| `ui/android/` | the Android app (Gradle project) |
| `apk/` | packaging and static checks for the APK |
| `host/` | the same engine built for x86 Linux, used for tests against desktop darktable |

### Requirements

- Linux x86_64, JDK 17 or newer, Gradle 8.13 (or the wrapper), Android SDK 36,
  NDK 30.0.16248370, CMake 3.22+, Ninja, Python 3.
- About 15 GB of disk for the dependency and darktable builds.

### Steps

1. Dependencies: `android-native/deps/build-all.sh` (glib, json-glib, exiv2, lcms2, libjpeg-turbo,
   libpng, libtiff, lensfun, libxml2, sqlite, pugixml, expat, pcre2, libffi, proxy-libintl).
2. darktable: apply `darktable-patches/*.patch` to darktable at the tag `release-5.8.0`
   (https://github.com/darktable-org/darktable), then
   `android-native/build-darktable.sh` and `android-native/stage-dist.sh`. `android-native/check-dist.py`
   checks the result (every NEEDED resolvable, no unresolved symbols, 16 KB aligned segments).
3. Optional GPU kernels: `kernels/build_kernels.sh` (needs clspv).
4. App: `apk/package.sh out.apk` builds the debug APK and runs `apk/tools/check_apk.sh` on it.
   Release bundle: `cd ui/android && gradle bundleRelease` (see the signing note below).
   Unit tests: `gradle testDebugUnitTest`.

Inputs can be overridden with Gradle properties or environment variables (`dt.dist` / `DT_DIST`
and others, documented at the top of `ui/android/app/build.gradle.kts`).

### Signing

Release builds are signed with the key given by `-Pdt.release.storeFile`, `-Pdt.release.storePassword`,
`-Pdt.release.keyAlias` and `-Pdt.release.keyPassword` (or `DT_RELEASE_*` environment variables).
No signing keys are in this repository; without one, build the debug variant.

## License

GNU General Public License, version 3 or (at your option) any later version. See [LICENSE](LICENSE).

The app bundles third-party code and data under their own licenses (LGPL, MIT, BSD, Apache 2.0 and
others); the app's *open source licenses* screen lists every component with its full license text
(`ui/android/app/src/main/assets/licenses/`). Data:

- spektrafilm film and paper profiles and spectral table by Andrea Volpato, CC BY-SA 4.0,
  redistributed unmodified (https://github.com/andreavolpato/spektrafilm).
- Lensfun lens database, CC BY-SA 3.0.

The Google Play build is built from this repository. Each release is tagged with its version
name, and the tag holds the corresponding source for that build.

The build scripts were written on one machine and carry its paths (`/home/claude/work/...` for the
darktable trees and the dependency prefix). Adjust them to your own layout.
