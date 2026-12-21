#!/bin/bash
# spektrafilm film data packs from github.com/darktable-org/darktable-spektrafilm (ref main), laid out the way
# spektra_fetch.c installs a download: <user data>/darktable/spektrafilm/packs/<%08x pack_hash or lut_hash>/
# with the manifest's files (pack.json, spectra_lut.f32, profiles/*.json), each checked against the manifest
# sha256 and size. Output: $PREFIX/share/spektrafilm-dist/spektrafilm/packs/... (copied into dist by stage-dist.sh)
set -euo pipefail; source /home/claude/dtandroid/android-native/env.sh
S=$SRCROOT/darktable-spektrafilm
[ -d $S/.git ] || GIT_LFS_SKIP_SMUDGE=1 git clone -q --depth 1 https://github.com/darktable-org/darktable-spektrafilm $S
OUT=$PREFIX/share/spektrafilm-dist
rm -rf $OUT; mkdir -p $OUT/spektrafilm/packs
python3 -I - "$S" "$OUT/spektrafilm/packs" <<'PY'
import hashlib, json, os, shutil, sys
src, dst = sys.argv[1], sys.argv[2]
m = json.load(open(os.path.join(src, 'manifest.json')))
for p in m['packs']:
    key = p.get('pack_hash') or p['lut_hash']
    d = os.path.join(dst, key.lower())
    for f in p['files']:
        sp = os.path.join(src, p['base'], f['path'])
        data = open(sp, 'rb').read()
        if data.startswith(b'version https://git-lfs'):
            sys.exit('LFS pointer, not data: ' + sp)
        if len(data) != f['size'] or hashlib.sha256(data).hexdigest() != f['sha256']:
            sys.exit('checksum/size mismatch: ' + sp)
        os.makedirs(os.path.dirname(os.path.join(d, f['path'])), exist_ok=True)
        shutil.copyfile(sp, os.path.join(d, f['path']))
    print('pack %s (%s, %s): %d files verified -> %s' % (key, p.get('lut_id'), p['base'], len(p['files']), d))
PY
echo "commit $(git -C $S rev-parse HEAD)" > $OUT/SOURCE.txt
echo "repo https://github.com/darktable-org/darktable-spektrafilm ref main" >> $OUT/SOURCE.txt
cat $OUT/SOURCE.txt
