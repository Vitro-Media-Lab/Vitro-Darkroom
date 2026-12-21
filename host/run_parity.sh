#!/usr/bin/env bash
# run_parity.sh <tag> <max_px> <hq 0|1> [budget_mb]   -> /home/claude/work/out/<tag>_{cpu,gpu}.pfm + logs
# CPU and GPU runs of the 14 module preset through dte-cli; GPU run with --opencl-diffstat
# (darktable reruns every GPU module on CPU with the same input and prints the difference).
set -u
TAG=$1; MAX=$2; HQ=$3; BUDGET=${4:-}
OUT=/home/claude/work/out; mkdir -p "$OUT"
B=${BUILD:-/home/claude/work/dt-host/build}
export DTE_DATADIR=/home/claude/work/dt-host-data/share/darktable DTE_MODULEDIR=$B/lib/darktable
export DTE_LIBRARY=:memory: DTE_EXPORT_MAX=$MAX DTE_HQ=$HQ DTVK_ALLOW_CPU=1
RAW=${RAW:-/home/claude/work/samples/DSC01124.ARW}; XMP=${XMP:-/home/claude/work/samples/preset14.xmp}
if [ "${SKIP_CPU:-0}" != 1 ]; then
  rm -rf /tmp/dte-config /tmp/dte-cache
  DTE_EXTRA_ARGS="-d perf" /usr/bin/time -v $B/bin/dte-cli "$RAW" "$XMP" "$OUT/${TAG}_cpu.pfm" --cpu > "$OUT/${TAG}_cpu.log" 2>&1
fi
rm -rf /tmp/dte-config /tmp/dte-cache
if [ -n "$BUDGET" ]; then export DTVK_BUDGET_MB=$BUDGET; fi
DTE_EXTRA_ARGS="-d perf -d opencl -d tiling ${DIFFSTAT:---opencl-diffstat}" /usr/bin/time -v $B/bin/dte-cli "$RAW" "$XMP" "$OUT/${TAG}_gpu.pfm" --gpu > "$OUT/${TAG}_gpu.log" 2>&1
python3 -I /home/claude/dtandroid/host/tools/pfm.py diff "$OUT/${TAG}_cpu.pfm" "$OUT/${TAG}_gpu.pfm" --json > "$OUT/${TAG}_diff.json"
cat "$OUT/${TAG}_diff.json"
