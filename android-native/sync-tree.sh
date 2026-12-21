#!/bin/bash
# Rebuild the dt-android working tree from: base darktable release-5.8.0 (tag dt-base in this repo)
#   + host series   /home/claude/dtandroid/darktable-patches/series
#   + android series /home/claude/dtandroid/darktable-patches/android/*.patch
# git only rewrites files whose content changes, so unchanged files keep their mtime and
# ninja rebuilds only what the new patches touch.
#   sync-tree.sh            apply the latest series
#   sync-tree.sh export     write this tree's android commits to darktable-patches/android/
set -euo pipefail
T=/home/claude/work/dt-android
P=/home/claude/dtandroid/darktable-patches
G="git -C $T -c user.name=android-native -c user.email=an@localhost"
BASE=$($G rev-parse -q --verify dt-base^{commit} 2>/dev/null || $G rev-list --max-parents=0 HEAD)
if [ "${1:-}" = export ]; then
  # android commits are the ones whose subject starts with "android:"
  rm -f $P/android/*.patch
  n=1
  for c in $($G rev-list --reverse $BASE..HEAD); do
    subj=$($G log -1 --format=%s $c)
    case "$subj" in android:*) ;; *) continue ;; esac
    $G format-patch -q --zero-commit --no-signature --start-number $n -1 $c -o $P/android
    n=$((n+1))
  done
  ls $P/android
  exit 0
fi
$G checkout -q -B android-work $BASE 2>/dev/null || $G reset -q --hard $BASE
for f in $(cat $P/series); do $G am -q --3way $P/$f; done
for f in $P/android/*.patch; do [ -f "$f" ] && $G am -q --3way "$f"; done
$G log --oneline $BASE..HEAD
