#!/usr/bin/env bash
# Regenerate the host patch series from the commits in /home/claude/work/dt-host on top of
# release-5.8.0. Patch file names come from the commit subjects; `series` lists the apply order.
# Apply to a fresh tree with:  git am /home/claude/dtandroid/darktable-patches/0*.patch
set -e
TREE=${1:-/home/claude/work/dt-host}
OUT=$(cd "$(dirname "$0")" && pwd)
rm -f "$OUT"/0[0-9][0-9][0-9]-*.patch
git -C "$TREE" format-patch -q --zero-commit --no-signature release-5.8.0 -o "$OUT"
(cd "$OUT" && ls 0[0-9][0-9][0-9]-*.patch > series)
cat "$OUT/series"
