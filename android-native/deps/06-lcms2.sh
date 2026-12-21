#!/bin/bash
# Little CMS 2 (meson)
set -euo pipefail; source /home/claude/dtandroid/android-native/env.sh
T=lcms2.17; S=$SRCROOT/lcms2; B=$BUILDROOT/lcms2
an_fetch_git https://github.com/mm2/Little-CMS $T $S
an_meson $S $B -Djpeg=disabled -Dtiff=disabled -Dtests=disabled -Dutils=false -Dfastfloat=false -Dthreaded=false
