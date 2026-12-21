#!/bin/bash
# proxy-libintl: libintl.h + a tiny libintl that returns msgids untranslated (bionic has no libintl).
# The engine needs no translations; gettext() calls just pass strings through.
set -euo pipefail; source /home/claude/dtandroid/android-native/env.sh
T=0.5; S=$SRCROOT/proxy-libintl; B=$BUILDROOT/proxy-libintl
an_fetch_git https://github.com/frida/proxy-libintl $T $S
an_meson $S $B
