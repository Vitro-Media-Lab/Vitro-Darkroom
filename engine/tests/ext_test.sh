#!/usr/bin/env bash
# dte_ext API test (host): presets, styles, film list, through the GTK stub tree when STUB=1.
#   A: list + apply built-in presets (sigmoid, spektrafilm film look), a missing preset must
#      fail, save the edit as a .dtstyle and as XMP, list the films
#   B: fresh process, his ARW without preset, apply the .dtstyle: renders identical to A
#   C: fresh process, load A's XMP: renders identical to A
set -u
W=${W:-/tmp/dte-ext-test}
if [ "${STUB:-1}" = 1 ]; then T=/home/claude/work/dt-host-stub; D=/home/claude/work/dte-modtest-stub
else T=/home/claude/work/dt-host/build; D=/home/claude/work/dte-modtest; fi
export DTE_DATADIR=/home/claude/work/dt-host-data/share/darktable DTE_MODULEDIR=$T/lib/darktable
export DTE_LIBRARY=:memory: DTE_EXTRA_ARGS=
S=/home/claude/work/samples
rm -rf $W; mkdir -p $W
fails=0
chk() { if grep -q "$2" $W/$1.out; then echo "ok   $3"; else echo "FAIL $3"; fails=$((fails+1)); fi; }
DTE_TEST_DIR=$W/a $D $S/DSC01124.ARW $S/preset14.xmp presets:sigmoid presets:spektrafilm \
  "preset:sigmoid:_builtin_Reinhard" "preset:spektrafilm:_builtin_film|cinema" "preset:exposure:no such preset" \
  fit:800x533:$W/a.ppm "stylesave:$W/look.dtstyle:dte ext test" xmp:$W/a.xmp films hist > $W/a.out 2> $W/a.err
chk a '^presets:sigmoid: ok .*_builtin_Reinhard' "sigmoid built-in presets listed"
chk a '^presets:spektrafilm: ok .*film|cinema' "spektrafilm built-in presets listed (pack published)"
chk a '^preset:sigmoid:_builtin_Reinhard: ok' "apply sigmoid preset"
chk a '^preset:spektrafilm:_builtin_film|cinema: ok' "apply spektrafilm preset"
chk a "^preset:exposure:no such preset: ERR -1 module 'exposure' has no preset" "missing preset fails with text"
chk a '^stylesave:.*: ok' "save .dtstyle"
chk a '^films: ok .*"class":"slide"' "film list with classes"
chk a '"op":"spektrafilm"[^}]*"params":{"film_hash":[1-9]' "history carries the preset's film"
DTE_TEST_DIR=$W/b $D $S/DSC01124.ARW - styleapply:$W/look.dtstyle fit:800x533:$W/b.ppm diff:$W/a.ppm:$W/b.ppm > $W/b.out 2> $W/b.err
chk b "^styleapply:.*: ok style 'dte ext test'" "apply .dtstyle in a fresh process"
chk b 'max 0$' "style render identical"
DTE_TEST_DIR=$W/c $D $S/DSC01124.ARW $W/a.xmp fit:800x533:$W/c.ppm diff:$W/a.ppm:$W/c.ppm > $W/c.out 2> $W/c.err
chk c 'max 0$' "XMP render identical"
if grep -h "dtgtkstub: GUI stub called" $W/*.err; then echo "FAIL stub hit"; fails=$((fails+1)); else echo "ok   no GTK stub hit"; fi
echo "films: $(grep -o '"stock"' $W/a.out | wc -l) profiles"
[ $fails = 0 ] && echo "ALL PASS" || echo "$fails FAILED"
exit $fails
