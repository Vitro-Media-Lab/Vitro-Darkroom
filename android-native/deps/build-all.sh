#!/bin/bash
# Run every dep script in order (or the ones given as args). Logs in ../logs/.
cd /home/claude/dtandroid/android-native/deps
mkdir -p ../logs
for s in ${@:-[0-9][0-9]-*.sh}; do
  n=$(basename $s .sh)
  if ./$s > ../logs/$n.log 2>&1; then echo "OK   $n"; else echo "FAIL $n (see logs/$n.log)"; exit 1; fi
done
