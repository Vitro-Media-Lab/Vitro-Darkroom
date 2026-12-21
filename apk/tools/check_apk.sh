#!/usr/bin/env bash
# Static checks on a built APK: native libs present, NEEDED and undefined symbols resolve
# against the APK's own libs + the NDK API-29 system stubs, dtjni's dlsym targets exist in
# libdte.so, manifest extracts native libs, asset zip carries kernels, spektrafilm pack, lensfun.
set -u
APK=${1:?apk}; MINLIBS=${2:-49}
NDK=${NDK:-/home/claude/tools/android-sdk/ndk/30.0.16248370}
SYS=$NDK/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/29
NM=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-nm
RE=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf
AAPT=${AAPT:-/home/claude/tools/android-sdk/build-tools/35.0.0/aapt2}
T=$(mktemp -d); trap 'rm -rf $T' EXIT
fail=0; say() { echo "$*"; }; bad() { echo "FAIL: $*"; fail=1; }
unzip -q -o "$APK" 'lib/arm64-v8a/*' 'assets/dt/*' -d $T
L=$T/lib/arm64-v8a; n=$(ls $L/*.so | wc -l); say "native libs: $n"; [ "$n" -ge "$MINLIBS" ] || bad "expected >= $MINLIBS libs"
# defined dynamic symbols: APK libs + system stubs
{ for f in $L/*.so $SYS/libc.so $SYS/libm.so $SYS/libdl.so $SYS/liblog.so $SYS/libandroid.so $SYS/libvulkan.so \
    $SYS/libz.so $SYS/libjnigraphics.so $SYS/libEGL.so $SYS/libGLESv2.so $SYS/libnativewindow.so; do
    [ -f "$f" ] && $NM -D --defined-only "$f" 2>/dev/null | awk '{print $NF}'; done; } | sed 's/@.*//' | sort -u > $T/defined
sysl="libc.so libm.so libdl.so liblog.so libandroid.so libvulkan.so libz.so libjnigraphics.so libEGL.so libGLESv2.so libnativewindow.so"
for f in $L/*.so; do
  b=$(basename $f)
  for need in $($RE -d $f | sed -n 's/.*(NEEDED).*\[\(.*\)\]/\1/p'); do
    [ -f "$L/$need" ] || [[ " $sysl " == *" $need "* ]] || bad "$b needs $need (not in APK, not a system lib)"
  done
  $NM -D --undefined-only $f | awk '$1=="U"{print $2}' | sed 's/@.*//' | sort -u > $T/u
  miss=$(comm -23 $T/u $T/defined | head -5)
  [ -z "$miss" ] || bad "$b unresolved: $(echo $miss | tr '\n' ' ')"
done
# dtjni dlsyms (strings "dte_*" in libdtjni) must be exported by libdte.so
for s in $(strings $L/libdtjni.so | grep -E '^dte_[a-z_0-9]+$' | sort -u); do
  case $s in dte_set_gpu|dte_export2|dte_export_progress|dte_cancel_export|dte_trim_memory|dte_render_progress|dte_module_info_json|dte_module_presets_json|dte_apply_preset|dte_apply_style_file|dte_save_style_file|dte_list_film_profiles_json|dte_set_history_end|dte_compress_history|dte_lib_*|dte_open_id|dte_image_id)
    $NM -D --defined-only $L/libdte.so | awk '{print $NF}' | grep -qx "$s" || echo "note: optional $s not in libdte.so (app falls back)"
    continue;; esac
  $NM -D --defined-only $L/libdte.so | awk '{print $NF}' | grep -qx "$s" || bad "libdte.so lacks $s"
done
$AAPT dump xmltree "$APK" --file AndroidManifest.xml | grep -q 'extractNativeLibs(0x010104ea)=true' || bad "extractNativeLibs not true"
Z=$T/assets/dt/darktable-data.zip
spv=$(unzip -l $Z | awk '{print $4}' | grep -c '^darktable/kernels-spv/.*\.spv$')
pack=$(unzip -l $Z | awk '{print $4}' | grep -c '^darktable/spektrafilm/packs/565f4ec4/')
lf=$(unzip -l $Z | awk '{print $4}' | grep -c '^lensfun/')
say "asset zip (extracted to filesDir/share): $spv kernels-spv/*.spv, $pack spektrafilm pack files, $lf lensfun files"
[ "$spv" -gt 0 ] && [ "$pack" -gt 0 ] && [ "$lf" -gt 0 ] || bad "asset zip incomplete"
[ $fail = 0 ] && say "APK checks: OK" || say "APK checks: FAILED"
exit $fail
