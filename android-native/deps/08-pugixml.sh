#!/bin/bash
# pugixml (cmake), used by rawspeed (cameras.xml)
set -euo pipefail; source /home/claude/dtandroid/android-native/env.sh
T=v1.15; S=$SRCROOT/pugixml; B=$BUILDROOT/pugixml
an_fetch_git https://github.com/zeux/pugixml $T $S
an_cmake $S $B -DBUILD_SHARED_LIBS=ON -DPUGIXML_BUILD_TESTS=OFF
