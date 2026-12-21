#!/bin/bash
# json-glib (meson); darktable reads noiseprofiles.json, wb_presets.json, spektra manifests with it
set -euo pipefail; source /home/claude/dtandroid/android-native/env.sh
V=1.10.8; S=$SRCROOT/json-glib-$V; B=$BUILDROOT/json-glib
an_fetch_tar https://download.gnome.org/sources/json-glib/1.10/json-glib-$V.tar.xz json-glib-$V.tar.xz $S
an_meson $S $B -Dintrospection=disabled -Dgtk_doc=disabled -Dman=false -Dtests=false -Dnls=disabled -Dconformance=false
