#!/bin/bash
# lib_test.sh: library API (LIBRARY_API.md, dte_ext.h) on a real library.db file, restarting the
# engine between steps (every dte-cli --lib call is a fresh process).
# Usage: engine/tests/lib_test.sh [workdir]     (prints PASS/FAIL per check, ALL PASS at the end)
# Env: BUILD (darktable host build dir with bin/dte-cli), DTE_DATADIR, SAMPLES (his ARWs + preset),
#      PHONE_JPG (a 50 MP phone JPEG; optional, else the 4096 render is used)
set -u
BUILD=${BUILD:-/home/claude/work/dt-host/build}
export DTE_DATADIR=${DTE_DATADIR:-/home/claude/work/dt-host-data/share/darktable}
SAMPLES=${SAMPLES:-/home/claude/work/samples}
PHONE_JPG=${PHONE_JPG:-/home/claude/work/r3/samples_phone50.jpg}
SMALL_JPG=${SMALL_JPG:-/home/claude/work/r3/out/arw4096.jpg}   # a 4096 px JPEG with EXIF
W=${1:-/home/claude/work/libtest-run}
rm -rf "$W"; mkdir -p "$W"/small "$W"/fifty "$W"/cfg "$W"/cache "$W"/tmp "$W"/out
export DTE_MODULEDIR=$BUILD/lib/darktable
export LD_LIBRARY_PATH=$DTE_MODULEDIR:$BUILD/bin
export DTE_LIBRARY=$W/library.db DTE_CONFIGDIR=$W/cfg DTE_CACHEDIR=$W/cache TMPDIR=$W/tmp
export DTE_EXTRA_ARGS="-d perf"
printf 'resource_small=64 2 24 400\nresourcelevel=small\n' > $W/cfg/darktablerc
O=$W/out

# test images: two raws, a JPEG, an unedited raw for the embedded thumbnail
ln -f $SAMPLES/DSC01124.ARW $W/small/A.ARW 2>/dev/null || cp $SAMPLES/DSC01124.ARW $W/small/A.ARW
ln -f $SAMPLES/DSC00396.ARW $W/small/B.ARW 2>/dev/null || cp $SAMPLES/DSC00396.ARW $W/small/B.ARW
ln -f $SAMPLES/DSC00396.ARW $W/small/E.ARW 2>/dev/null || cp $SAMPLES/DSC00396.ARW $W/small/E.ARW
if [ -f "$PHONE_JPG" ]; then cp "$PHONE_JPG" $W/small/C.jpg; fi
fails=0
pass() { echo "PASS $*"; }
fail() { echo "FAIL $*"; fails=$((fails + 1)); }
check() { if eval "$2"; then pass "$1"; else fail "$1 ($2)"; fi; }
lib() { "$BUILD/bin/dte-cli" --lib "$@" 2>>$O/stderr.log | tee -a $O/all.log; }
# value of field f of image id (from image:id)
field() { lib image:$1 | grep '^image:' | python3 -Ic "import sys,json; s=sys.stdin.read(); j=json.loads(s.split(' -> ',1)[1].rsplit(' (',1)[0]); print(j['$2'])"; }
same() { python3 -I - "$1" "$2" <<'EOF'
import sys
def rd(p):
    with open(p, 'rb') as f:
        d = f.read()
    # P6\nW H\n255\n
    parts = d.split(b'\n', 3)
    return parts[1], parts[3]
a, b = rd(sys.argv[1]), rd(sys.argv[2])
if a[0] != b[0]: print('size'); sys.exit(1)
d = sum(abs(x - y) for x, y in zip(a[1], b[1])) / len(a[1])
mx = max(abs(x - y) for x, y in zip(a[1][::7], b[1][::7]))
print(f'mean abs {d:.4f}')
sys.exit(0 if d == 0 else 1)
EOF
}

echo "== 1. import a folder (raw + JPEG), film rolls"
r=$(lib importdir:$W/small | grep '^importdir'); echo "$r"
F=$(echo "$r" | sed 's/.*film \([0-9-]*\).*/\1/')
check "import folder returns a film roll" "[ $F -gt 0 ]"
lib rolls > $O/rolls.txt
check "film roll listed with 4 images" "grep -q '\"count\":4' $O/rolls.txt && grep -q '\"name\":\"small\"' $O/rolls.txt"
lib images:$F | grep '^images' > $O/images.txt
id() { python3 -Ic "import json; j=json.loads(open('$O/images.txt').read().split(' -> ',1)[1].rsplit(' (',1)[0]); print([o['id'] for o in j if o['filename']=='$1' and o['version']==${2:-0}][0])"; }
A=$(id A.ARW); B=$(id B.ARW); C=$(id C.jpg); E=$(id E.ARW)
check "images in filename order, raw/ldr flags" "python3 -Ic \"import json; j=json.loads(open('$O/images.txt').read().split(' -> ',1)[1].rsplit(' (',1)[0]); assert [o['filename'] for o in j]==['A.ARW','B.ARW','C.jpg','E.ARW']; assert j[0]['is_raw'] and j[2]['is_ldr'] and not j[2]['is_raw']\""
check "re-import finds the same image" "[ \"\$(lib import:$W/small/A.ARW | grep ^import: | sed 's/.*-> //')\" = $A ]"

echo "== 2. ratings and reject, persisted across a restart"
lib rate:$A:3 rate:$B:4 reject:$B:1 > /dev/null
check "stars after restart" "[ \"\$(field $A stars)\" = 3 ]"
check "reject after restart" "[ \"\$(field $B rejected)\" = True ] && [ \"\$(field $B stars)\" = 4 ]"
lib reject:$B:0 > /dev/null
check "unreject keeps the stars" "[ \"\$(field $B rejected)\" = False ] && [ \"\$(field $B stars)\" = 4 ]"
lib rate:$B:2 > /dev/null
check "set stars" "[ \"\$(field $B stars)\" = 2 ]"

echo "== 3. duplicates: virgin vs with history"
lib open:$A loadxmp:$SAMPLES/preset14.xmp fit:720x480:$O/A.ppm close > /dev/null
check "A altered with a history hash" "[ \"\$(field $A altered)\" = True ] && [ -n \"\$(field $A history_hash)\" ]"
V=$(lib dup:$A:1 | grep '^dup' | sed 's/.*-> //'); H=$(lib dup:$A:0 | grep '^dup' | sed 's/.*-> //')
check "duplicates get new ids and versions 1, 2" "[ $V -gt 0 ] && [ $H -gt 0 ] && [ \"\$(field $V version)\" = 1 ] && [ \"\$(field $H version)\" = 2 ]"
check "duplicate sidecar names" "[ \"\$(field $V sidecar)\" = A_01.ARW.xmp ] && [ \"\$(field $H sidecar)\" = A_02.ARW.xmp ]"
check "virgin duplicate has no history" "[ \"\$(field $V history_end)\" = 0 ]"
check "duplicate keeps the history hash" "[ \"\$(field $H history_hash)\" = \"\$(field $A history_hash)\" ]"
lib open:$H fit:720x480:$O/H.ppm close open:$V fit:720x480:$O/V.ppm close > /dev/null
check "duplicate with history renders identical" "same $O/A.ppm $O/H.ppm"
check "virgin duplicate renders differently" "! same $O/A.ppm $O/V.ppm > /dev/null"
lib rate:$H:4 open:$H savexmp:$O/H.xmp close > /dev/null
check "XMP of a duplicate: rating, source file, history" "grep -q 'xmp:Rating=\"4\"' $O/H.xmp && grep -q 'xmpMM:DerivedFrom=\"A.ARW\"' $O/H.xmp && grep -q \"darktable:history_end=\\\"\$(field $A history_end)\\\"\" $O/H.xmp"
check "sidecars written next to the images (ratings, duplicates)" "[ -n \"\$(ls $W/small | grep -i xmp)\" ]"

echo "== 4. paste history: overwrite, append, selective"
V2=$(lib dup:$A:1 | grep '^dup' | sed 's/.*-> //'); V3=$(lib dup:$A:1 | grep '^dup' | sed 's/.*-> //'); V4=$(lib dup:$A:1 | grep '^dup' | sed 's/.*-> //')
r=$(lib paste:$A:$V2,$B:1 | grep '^paste'); echo "$r"
check "overwrite paste on 2 images" "echo '$r' | grep -q -- '-> 2 '"
r=$(lib paste:$A:$V3:0 | grep '^paste'); echo "$r"
check "append paste" "echo '$r' | grep -q -- '-> 1 '"
r=$(lib paste:$A:$V4:0:exposure | grep '^paste'); echo "$r"
check "selective paste" "echo '$r' | grep -q -- '-> 1 '"
lib open:$V2 fit:720x480:$O/V2.ppm close open:$V3 fit:720x480:$O/V3.ppm close open:$V4 fit:720x480:$O/V4.ppm params:exposure close open:$A params:exposure close > $O/p.txt
check "overwrite paste renders as the source" "same $O/A.ppm $O/V2.ppm"
check "append paste on a virgin copy renders as the source" "same $O/A.ppm $O/V3.ppm"
check "selective paste: exposure as the source's" "[ \"\$(grep '^params:exposure' $O/p.txt | sort -u | wc -l)\" = 1 ]"
check "selective paste: only exposure, render differs" "! same $O/A.ppm $O/V4.ppm > /dev/null"
check "pasted raw B is altered" "[ \"\$(field $B altered)\" = True ]"

echo "== 5. discard"
lib discard:$V2,$V3 > /dev/null
check "discard clears the history" "[ \"\$(field $V2 history_end)\" = 0 ] && [ -z \"\$(field $V3 history_hash)\" ]"
lib open:$V2 fit:720x480:$O/V2d.ppm close > /dev/null
check "discarded copy renders as the virgin duplicate" "same $O/V.ppm $O/V2d.ppm"

echo "== 6. apply a style to many images"
lib open:$A savestyle:$O/A.dtstyle:dte-libtest close > /dev/null
r=$(lib style:$O/A.dtstyle:$V,$V3,$C:1 | grep '^style'); echo "$r"
check "style applied to 3 images" "echo '$r' | grep -q -- '-> 3 '"
check "styled images are altered" "[ \"\$(field $V altered)\" = True ] && [ \"\$(field $C altered)\" = True ]"
lib open:$V fit:720x480:$O/Vs.ppm close > /dev/null
check "style (overwrite) of A's history renders as A" "same $O/A.ppm $O/Vs.ppm"

echo "== 7. thumbnails"
lib thumb:$E:512:$O/tE.jpg thumb:$A:512:$O/tA.jpg ${C:+thumb:$C:512:$O/tC.jpg} > $O/thumbs.txt; cat $O/thumbs.txt
grep "dte_lib_thumbnail" $O/thumbs.txt   # darktable's -d perf lines go to stdout
check "unaltered raw: embedded preview" "grep -q 'image $E .* embedded' $O/thumbs.txt"
check "altered raw: rendered" "grep -q 'image $A .* rendered' $O/thumbs.txt"
check "unaltered thumbnail is fast (< 300 ms)" "[ \$(grep 'image $E .* embedded' $O/thumbs.txt | sed 's/.* in \([0-9]*\) ms/\1/') -lt 300 ]"
check "thumbnail sizes <= 512" "python3 -Ic \"from PIL import Image; import sys; [sys.exit(1) for p in ['$O/tE.jpg','$O/tA.jpg'] if max(Image.open(p).size) > 512 or max(Image.open(p).size) < 256]\""

echo "== 8. remove"
r=$(lib rm:$V4 | grep '^rm'); check "remove a duplicate" "echo '$r' | grep -q -- '-> 0'"
check "removed image is gone" "! lib image:$V4 | grep -q '\"id\"'"
r=$(lib rm:$E | grep '^rm'); check "last version cannot be removed" "echo '$r' | grep -q -- '-> -'"

echo "== 9. import 50 images, thumbnails"
for i in $(seq -w 1 30); do ln -f $SAMPLES/DSC01124.ARW $W/fifty/R$i.ARW; done
for i in $(seq -w 1 20); do cp $SMALL_JPG $W/fifty/J$i.jpg; done
r=$(lib importdir:$W/fifty | grep '^importdir'); echo "import of 50 images: $r"
F2=$(echo "$r" | sed 's/.*film \([0-9-]*\).*/\1/')
lib images:$F2 | grep '^images' > $O/images50.txt
N=$(python3 -Ic "import json; print(len(json.loads(open('$O/images50.txt').read().split(' -> ',1)[1].rsplit(' (',1)[0])))")
check "50 images imported" "[ $N = 50 ]"
ids=$(python3 -Ic "import json; print(' '.join(str(o['id']) for o in json.loads(open('$O/images50.txt').read().split(' -> ',1)[1].rsplit(' (',1)[0])))")
args=""; for i in $ids; do args="$args thumb:$i:256:$O/t50_$i.jpg"; done
t0=$(date +%s%N); lib $args > $O/thumbs50.txt; t1=$(date +%s%N)
echo "TIMING thumbnails of 50 (256 px, embedded/decoded): $(( (t1 - t0) / 1000000 )) ms incl. engine start; per image: $(grep -o '([0-9]* ms)' $O/thumbs50.txt | tr -d '(ms)' | awk '{s+=$1} END {printf "%.0f ms avg", s/NR}')"
check "50 thumbnails written" "[ \$(ls $O/t50_*.jpg | wc -l) = 50 ]"

echo "== 10. remove a film roll"
r=$(lib rmroll:$F2 | grep '^rmroll'); check "film roll removed" "echo '$r' | grep -q -- '-> 0'"
check "film roll gone, files kept" "! lib rolls | grep -q '\"name\":\"fifty\"' && [ -f $W/fifty/R01.ARW ]"
check "first film roll still there after restart" "lib rolls | grep -q '\"name\":\"small\"'"

echo
[ $fails = 0 ] && echo "ALL PASS" || echo "$fails FAILED"
exit $fails
