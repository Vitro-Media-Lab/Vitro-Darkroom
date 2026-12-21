#!/usr/bin/env bash
# x86 stub check (PLAN decision 5): copy the dt-host build, generate libdtgtkstub.so from the
# GUI symbols the headless binaries reference, drop every GTK/GDK/pango/cairo/pixbuf/atk/
# harfbuzz/rsvg DT_NEEDED and link the stub instead, then the parity runs can use it.
set -e
B=${B:-/home/claude/work/dt-host/build}
S=${S:-/home/claude/work/dt-host-stub}
L=/usr/lib/x86_64-linux-gnu
rm -rf "$S"; mkdir -p "$S"
cp -a "$B/bin" "$B/lib" "$S/"
ELFS=$(find "$S/bin" "$S/lib" -type f \( -name '*.so' -o -name 'dte-cli' -o -name 'libdarktable.so' \) | sort)
GUI="libgtk-3.so.0 libgdk-3.so.0 libpangocairo-1.0.so.0 libpango-1.0.so.0 libpangoft2-1.0.so.0 libcairo.so.2 libcairo-gobject.so.2 libgdk_pixbuf-2.0.so.0 libatk-1.0.so.0 libharfbuzz.so.0 librsvg-2.so.2"
GUILIBS=""; for g in $GUI; do [ -e "$L/$g" ] && GUILIBS="$GUILIBS $L/$g"; done
# non GUI libs the binaries keep (exports subtracted before deciding what is missing)
KEEP=""
for e in $ELFS; do
  for n in $(readelf -d "$e" | sed -n 's/.*NEEDED.*\[\(.*\)\]/\1/p'); do
    case " $GUI " in *" $n "*) continue ;; esac
    p=$(ldconfig -p | awk -v n="$n" '$1==n {print $NF; exit}'); [ -n "$p" ] && KEEP="$KEEP $p"
  done
done
KEEP=$(echo $KEEP | tr ' ' '\n' | sort -u | tr '\n' ' ')
python3 -I /home/claude/dtandroid/engine/gen_stubs.py --target host --shared --nm nm \
  --out "$S/libdtgtkstub.c" --list "$S/libdtgtkstub.list" --objs $ELFS --libs $KEEP --gui-libs $GUILIBS
gcc -shared -fPIC -O1 -o "$S/lib/darktable/libdtgtkstub.so" "$S/libdtgtkstub.c"
for e in $ELFS; do
  changed=0
  for n in $GUI; do
    if readelf -d "$e" | grep -q "NEEDED.*\[$n\]"; then patchelf --remove-needed "$n" "$e"; changed=1; fi
  done
  if [ $changed = 1 ]; then patchelf --add-needed libdtgtkstub.so "$e"; fi
  patchelf --set-rpath "$S/lib/darktable:$S/bin" "$e"
done
echo "GUI libs still mapped by dte-cli:"; LD_LIBRARY_PATH= ldd "$S/bin/dte-cli" | grep -E "gtk|gdk|pango|cairo|atk|harfbuzz|rsvg" || echo "  none"
