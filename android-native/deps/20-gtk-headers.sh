#!/bin/bash
# GTK3 header shim (PLAN decision 5). Copies the host GTK3/pango/cairo/gdk-pixbuf/atk/harfbuzz/librsvg
# headers into $PREFIX/gtkshim/include, replaces gdkconfig.h with one that defines no windowing backend,
# and writes .pc files whose Libs point at libdtgtkstub.so. The Android glib headers come from the
# Requires: on glib-2.0/gio-2.0 (prefix), so they are the only glib headers on the include path.
# A placeholder libdtgtkstub.so is created if none exists yet (real one: gen_gtkstub.py after linking).
set -euo pipefail; source /home/claude/dtandroid/android-native/env.sh
SH=$PREFIX/gtkshim/include
rm -rf $SH; mkdir -p $SH
for d in gtk-3.0 pango-1.0 harfbuzz cairo gdk-pixbuf-2.0 atk-1.0 librsvg-2.0; do
  cp -a /usr/include/$d $SH/
done
# windowing backends and their headers are not wanted at all
rm -rf $SH/gtk-3.0/gdk/x11 $SH/gtk-3.0/gdk/wayland $SH/gtk-3.0/gdk/broadway $SH/gtk-3.0/unix-print \
       $SH/gtk-3.0/gdk/gdkx.h $SH/gtk-3.0/gdk/gdkwayland.h $SH/gtk-3.0/gdk/gdkbroadway.h \
       $SH/cairo/cairo-xlib*.h $SH/cairo/cairo-xcb.h $SH/cairo/cairo-ft.h $SH/cairo/cairo-gl.h \
       $SH/pango-1.0/pango/pangoxft*.h $SH/pango-1.0/pango/pangofc-*.h $SH/pango-1.0/pango/pangoft2.h
cat > $SH/gtk-3.0/gdk/gdkconfig.h <<'H'
/* gdkconfig.h for darktable on Android (dtandroid): no windowing backend.
 * GTK is never initialised there; all gtk/gdk/pango/cairo/rsvg symbols resolve to
 * libdtgtkstub.so, whose functions log their name and abort. */
#ifndef __GDKCONFIG_H__
#define __GDKCONFIG_H__
#if !defined (__GDK_H_INSIDE__) && !defined (GDK_COMPILATION)
#error "Only <gdk/gdk.h> can be included directly."
#endif
#include <glib.h>
G_BEGIN_DECLS
#undef GDK_WINDOWING_X11
#undef GDK_WINDOWING_BROADWAY
#undef GDK_WINDOWING_WAYLAND
#undef GDK_WINDOWING_WIN32
#undef GDK_WINDOWING_QUARTZ
#define GDK_WINDOWING_DTANDROID_NONE 1
G_END_DECLS
#endif
H
# features headers: no X/xcb/ft/fc backends advertised
sed -i -E 's/^#define (CAIRO_HAS_(XLIB|XCB|FT|FC|GL|EGL|GLX)[A-Z_]*) 1/\/* dtandroid: \1 off *\//' $SH/cairo/cairo-features.h
PC=$PREFIX/lib/pkgconfig
ver() { pkg-config --modversion $1; }
mkpc() { # name version requires cflags
  cat > $PC/$1.pc <<P
prefix=$PREFIX
libdir=\${prefix}/lib
includedir=\${prefix}/gtkshim/include
Name: $1
Description: host headers + libdtgtkstub (dtandroid, no GTK at runtime)
Version: $2
Requires: $3
Libs: -L\${libdir} -ldtgtkstub
Cflags: $4
P
}
I='-I${includedir}'
mkpc harfbuzz "$(ver harfbuzz)" "" "$I/harfbuzz"
mkpc cairo "$(ver cairo)" "" '-I${includedir} -I${includedir}/cairo'
mkpc cairo-gobject "$(ver cairo-gobject)" "cairo gobject-2.0" "$I/cairo"
mkpc pango "$(ver pango)" "glib-2.0 gobject-2.0 gio-2.0 harfbuzz" "$I/pango-1.0"
mkpc pangocairo "$(ver pangocairo)" "pango cairo" "$I/pango-1.0"
mkpc gdk-pixbuf-2.0 "$(ver gdk-pixbuf-2.0)" "glib-2.0 gobject-2.0 gio-2.0 gmodule-no-export-2.0" "$I/gdk-pixbuf-2.0"
mkpc atk "$(ver atk)" "glib-2.0 gobject-2.0" "$I/atk-1.0"
mkpc gdk-3.0 "$(ver gdk-3.0)" "pango pangocairo cairo cairo-gobject gdk-pixbuf-2.0 gio-2.0" "$I/gtk-3.0"
mkpc gtk+-3.0 "$(ver gtk+-3.0)" "gdk-3.0 atk cairo cairo-gobject gdk-pixbuf-2.0 gio-2.0 pango pangocairo" "$I/gtk-3.0"
mkpc librsvg-2.0 "$(ver librsvg-2.0)" "gio-2.0 gdk-pixbuf-2.0 cairo" "$I/librsvg-2.0"
# placeholder stub library so the first link can happen
if [ ! -f $PREFIX/lib/libdtgtkstub.so ]; then
  echo 'void dtgtkstub_placeholder(void) {}' > /tmp/dtgtkstub_placeholder.c
  $CC_A -shared -fPIC -Wl,-soname,libdtgtkstub.so -o $PREFIX/lib/libdtgtkstub.so /tmp/dtgtkstub_placeholder.c
fi
echo "gtk shim headers in $SH"
