#!/usr/bin/env bash
# Build darktable's OpenCL kernels to Vulkan SPIR-V with clspv (PLAN.md decision 2).
#
#   build_kernels.sh [--kernels DIR] [--out DIR] [--clspv PATH] [--jobs N] [--only a.cl,b.cl]
#
# One .spv per programs.conf entry (<name>.spv, same base name as the .cl), plus
# spektrafilm.nativefma.spv (--use-native-builtins=fma). Every output is validated with
# spirv-val --target-env vulkan1.1 and scanned for capabilities; a summary goes to
# <out>/BUILD_REPORT.txt and per file logs to <out>/logs/.
# Flags = phase0 REPORT.md flags (mirror of darktable's opencl.c with vendor UNKNOWN,
# DT_OPENCL_FAST=0) + --fp64=0 (unsuffixed double literals in colorspace.h would otherwise
# make basic.cl and blendop.cl require Float64, which phones lack).
set -u
HERE="$(cd "$(dirname "$0")" && pwd)"
KDIR=/home/claude/darktable/data/kernels
OUT="$HERE/spv"
CLSPV=/home/claude/tools/clspv/bin/clspv
JOBS=2
ONLY=""
while [ $# -gt 0 ]; do
  case "$1" in
    --kernels) KDIR="$2"; shift 2 ;;
    --out) OUT="$2"; shift 2 ;;
    --clspv) CLSPV="$2"; shift 2 ;;
    --jobs) JOBS="$2"; shift 2 ;;
    --only) ONLY="$2"; shift 2 ;;
    *) echo "unknown arg $1" >&2; exit 2 ;;
  esac
done
FLAGS=(-w -DUNKNOWN=1 -DDT_OPENCL_FAST=0 "-I$KDIR" --fp64=0)
mkdir -p "$OUT/logs"
export KDIR OUT CLSPV
export FLAGS_STR="${FLAGS[*]}"

build_one() {
  # $1 = file.cl, $2 = output name (without .spv), $3 = extra flags
  local cl="$1" name="$2" extra="${3:-}"
  local spv="$OUT/$name.spv" log="$OUT/logs/$name.log"
  local t0=$(date +%s)
  # shellcheck disable=SC2086
  if ! "$CLSPV" $FLAGS_STR $extra "$KDIR/$cl" -o "$spv.tmp" > "$log" 2>&1; then
    rm -f "$spv.tmp"
    echo "$name FAIL(compile) $(( $(date +%s) - t0 ))s"
    return
  fi
  if ! spirv-val --target-env vulkan1.1 "$spv.tmp" >> "$log" 2>&1; then
    mv "$spv.tmp" "$OUT/$name.invalid.spv"
    echo "$name FAIL(validate) $(( $(date +%s) - t0 ))s"
    return
  fi
  mv "$spv.tmp" "$spv"
  local caps
  caps=$(spirv-dis --no-color "$spv" | grep -oE 'OpCapability [A-Za-z0-9]+' | awk '{print $2}' | grep -v '^Shader$' | tr '\n' ' ')
  echo "$name OK $(( $(date +%s) - t0 ))s caps: $caps"
}
export -f build_one

# program list in programs.conf order
mapfile -t PROGS < <(grep -vE '^\s*(#|$)' "$KDIR/programs.conf" | awk '{print $1}')
JOBLIST=()
for cl in "${PROGS[@]}"; do
  if [ -n "$ONLY" ] && [[ ",$ONLY," != *",$cl,"* ]]; then continue; fi
  JOBLIST+=("$cl ${cl%.cl}")
done
if [ -z "$ONLY" ] || [[ ",$ONLY," == *",spektrafilm.cl,"* ]]; then
  JOBLIST+=("spektrafilm.cl spektrafilm.nativefma --use-native-builtins=fma")
fi

{
  echo "# kernel build $(date -Iseconds)"
  echo "# clspv: $CLSPV ($(readlink -f "$CLSPV"))"
  echo "# flags: $FLAGS_STR"
  echo "# kernels: $KDIR"
} > "$OUT/BUILD_REPORT.txt.tmp"
printf '%s\n' "${JOBLIST[@]}" | xargs -P "$JOBS" -I{} bash -c 'build_one {}' | sort >> "$OUT/BUILD_REPORT.txt.tmp"
mv "$OUT/BUILD_REPORT.txt.tmp" "$OUT/BUILD_REPORT.txt"
# copy programs.conf so the runtime can map ids without the .cl tree
cp "$KDIR/programs.conf" "$OUT/programs.conf"
echo "ok: $(grep -c ' OK ' "$OUT/BUILD_REPORT.txt")  failed: $(grep -c ' FAIL' "$OUT/BUILD_REPORT.txt")"
grep ' FAIL' "$OUT/BUILD_REPORT.txt" || true
grep -E '^(basic|blendop) ' "$OUT/BUILD_REPORT.txt" || true
