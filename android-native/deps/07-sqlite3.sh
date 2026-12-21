#!/bin/bash
# SQLite amalgamation, compiled straight into libsqlite3.so (no build system needed)
set -euo pipefail; source /home/claude/dtandroid/android-native/env.sh
V=3550000; Y=2026; S=$SRCROOT/sqlite-$V; B=$BUILDROOT/sqlite3
mkdir -p $SRCROOT/dl
[ -f $SRCROOT/dl/sqlite-amalgamation-$V.zip ] || curl -fsSL -o $SRCROOT/dl/sqlite-amalgamation-$V.zip https://www.sqlite.org/$Y/sqlite-amalgamation-$V.zip
[ -d $S ] || { mkdir -p $S && cd $S && python3 -I -m zipfile -e $SRCROOT/dl/sqlite-amalgamation-$V.zip . && mv sqlite-amalgamation-$V/* . && rmdir sqlite-amalgamation-$V; }
rm -rf $B; mkdir -p $B; cd $B
DEFS="-DSQLITE_ENABLE_COLUMN_METADATA -DSQLITE_ENABLE_FTS3 -DSQLITE_ENABLE_FTS3_PARENTHESIS -DSQLITE_ENABLE_FTS4 -DSQLITE_ENABLE_FTS5 \
 -DSQLITE_ENABLE_RTREE -DSQLITE_ENABLE_UNLOCK_NOTIFY -DSQLITE_ENABLE_DBSTAT_VTAB -DSQLITE_SECURE_DELETE -DSQLITE_THREADSAFE=1 \
 -DSQLITE_ENABLE_MATH_FUNCTIONS -DSQLITE_DQS=3 -DHAVE_USLEEP=1 -DHAVE_FDATASYNC=1 -DHAVE_LOCALTIME_R=1"
$NICE $CC_A -O2 -fPIC -g0 $DEFS -c $S/sqlite3.c -o sqlite3.o
$CC_A -shared -Wl,-soname,libsqlite3.so -Wl,-z,max-page-size=16384 -o libsqlite3.so sqlite3.o -lm -ldl -llog
install -m 644 $S/sqlite3.h $S/sqlite3ext.h $PREFIX/include/
install -m 755 libsqlite3.so $PREFIX/lib/
VER=$(grep '#define SQLITE_VERSION ' $S/sqlite3.h | awk '{print $3}' | tr -d '"')
cat > $PREFIX/lib/pkgconfig/sqlite3.pc <<PC
prefix=$PREFIX
libdir=\${prefix}/lib
includedir=\${prefix}/include
Name: SQLite
Description: SQL database engine
Version: $VER
Libs: -L\${libdir} -lsqlite3
Cflags: -I\${includedir}
PC
