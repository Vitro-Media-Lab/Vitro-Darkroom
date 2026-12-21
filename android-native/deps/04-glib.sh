#!/bin/bash
# glib 2.80.x (meson): glib, gobject, gio, gmodule, gthread. Same minor as the host glib (2.80)
# so the host GTK/pango headers see the same glib API.
set -euo pipefail; source /home/claude/dtandroid/android-native/env.sh
V=2.80.5; S=$SRCROOT/glib-$V; B=$BUILDROOT/glib
an_fetch_tar https://download.gnome.org/sources/glib/2.80/glib-$V.tar.xz glib-$V.tar.xz $S
an_meson $S $B -Dtests=false -Dintrospection=disabled -Dselinux=disabled -Dxattr=false -Dlibmount=disabled \
  -Dman-pages=disabled -Ddocumentation=false -Dnls=disabled -Dlibelf=disabled -Dsysprof=disabled \
  -Ddtrace=false -Dsystemtap=false -Dglib_debug=disabled -Dglib_assert=true -Dglib_checks=true \
  -Dinstalled_tests=false -Dbsymbolic_functions=true
