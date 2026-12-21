#!/usr/bin/env python3
"""Generate libdtgtkstub.c: abort-stubs for every GUI symbol darktable references (PLAN decision 5).

Shared by the Android build (android-native) and the x86 stub check (host). Derived from
android-native/gen_gtkstub.py; adds --target host|android (log call) and --shared mode
(scan linked .so/executables with nm -D instead of object files).

Works on object files, before linking, so it does not depend on a failing link:
  undefined symbols of all objects/archives given with --objs
  minus symbols defined by those objects/archives
  minus symbols exported by the real shared libs given with --libs (deps, NDK system libs)
  = what is still missing.
Each missing symbol is looked up in the host GUI libraries (--gui-libs, x86 GTK3 etc. used only as an
oracle for "is this a GUI symbol, function or data, what size"). GUI functions get a stub that logs
its name with __android_log_print and aborts; GUI data objects get zero-filled storage of the host size.
Symbols that are missing and NOT GUI symbols are printed and make the script exit 2 (real link errors).

usage: gen_stubs.py [--target android|host] [--shared] --nm NM --out libdtgtkstub.c
                    --objs DIR_OR_FILE... --libs SO... --gui-libs SO...
  --shared: --objs are linked ELF files (.so / executables); undefined/defined come from their
            dynamic symbol tables (nm -D). Default: object files and archives.
"""
import argparse, os, subprocess, sys

def run_nm(nm, args):
    r = subprocess.run([nm] + args, capture_output=True, text=True)
    return r.stdout

def expand(paths, exts):
    out = []
    for p in paths:
        if os.path.isdir(p):
            for root, _, files in os.walk(p):
                for f in files:
                    if f.endswith(exts):
                        out.append(os.path.join(root, f))
        elif os.path.exists(p):
            out.append(p)
    return sorted(out)

def obj_syms(nm, files):
    undef, defined = set(), set()
    # chunk to keep command lines short
    for i in range(0, len(files), 200):
        txt = run_nm(nm, ['--no-sort', '-A'] + files[i:i + 200])
        for line in txt.splitlines():
            parts = line.rsplit(None, 2)
            if len(parts) < 2:
                continue
            if len(parts) == 2:          # "file: U sym" splits as ["file: U", "sym"]? handle generically
                continue
            t, s = parts[-2], parts[-1]
            if t == 'U':
                undef.add(s)
            elif t in ('w', 'v'):
                pass                      # weak undefined: fine if absent
            else:
                defined.add(s)
    return undef, defined

def lib_exports(nm, libs):
    exp = set()
    for l in libs:
        txt = run_nm(nm, ['-D', '--defined-only', l])
        for line in txt.splitlines():
            parts = line.split()
            if len(parts) >= 3:
                exp.add(parts[2].split('@')[0])
    return exp

def gui_oracle(libs):
    """name -> (kind, size) from host GUI libs; kind 'F' function, 'D' data"""
    o = {}
    for l in libs:
        txt = run_nm('nm', ['-D', '-S', '--defined-only', l])
        for line in txt.splitlines():
            parts = line.split()
            if len(parts) == 4:
                _, size, t, name = parts
            elif len(parts) == 3:
                _, t, name = parts; size = '0'
            else:
                continue
            name = name.split('@')[0]
            kind = 'F' if t in ('T', 't', 'W', 'i') else 'D'
            o.setdefault(name, (kind, int(size, 16) if size else 0))
    return o

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--nm', required=True)
    ap.add_argument('--out', required=True)
    ap.add_argument('--objs', nargs='+', required=True)
    ap.add_argument('--libs', nargs='*', default=[])
    ap.add_argument('--gui-libs', nargs='+', required=True)
    ap.add_argument('--list', help='also write the stubbed symbol names here')
    ap.add_argument('--target', choices=('android', 'host'), default='android')
    ap.add_argument('--shared', action='store_true')
    a = ap.parse_args()

    if a.shared:
        files = [p for p in a.objs if os.path.isfile(p)]
        undef, defined = set(), set()
        for fl in files:
            for line in run_nm(a.nm, ['-D', '--undefined-only', fl]).splitlines():
                parts = line.split()
                if parts: undef.add(parts[-1].split('@')[0])
            for line in run_nm(a.nm, ['-D', '--defined-only', fl]).splitlines():
                parts = line.split()
                if len(parts) >= 3: defined.add(parts[-1].split('@')[0])
    else:
        files = expand(a.objs, ('.o', '.a', '.obj'))
        undef, defined = obj_syms(a.nm, files)
    exports = lib_exports(a.nm, a.libs)
    missing = sorted(s for s in undef - defined - exports
                     if not s.startswith(("__", "_Z", "_Unwind_", "_ITM_")) or s.startswith("__android"))
    # C++ mangled and compiler runtime symbols come from libc++/compiler-rt; check them anyway below
    missing_cxx = sorted(s for s in undef - defined - exports if s.startswith('_Z'))
    oracle = gui_oracle(a.gui_libs)

    stubs, data, bad = [], [], []
    for s in missing:
        if s in oracle:
            (stubs if oracle[s][0] == 'F' else data).append(s)
        else:
            bad.append(s)

    with open(a.out, 'w') as f:
        f.write('/* generated by dtandroid/engine/gen_stubs.py: do not edit */\n')
        if a.target == 'android':
            f.write('#include <android/log.h>\n#include <stdlib.h>\n\n')
            log = '  __android_log_print(ANDROID_LOG_FATAL, "dtgtkstub", "GUI stub called: %s", name);\n'
        else:
            f.write('#include <stdio.h>\n#include <stdlib.h>\n\n')
            log = '  fprintf(stderr, "dtgtkstub: GUI stub called: %s\\n", name);\n  fflush(stderr);\n'
        f.write('__attribute__((noreturn, noinline, visibility("hidden")))\n'
                'static void dtgtkstub_hit(const char *name)\n{\n' + log +
                '  abort();\n}\n\n')
        for s in stubs:
            f.write('void %s(void) { dtgtkstub_hit("%s"); }\n' % (s, s))
        f.write('\n')
        for s in data:
            size = max(oracle[s][1], 8)
            f.write('__attribute__((aligned(16))) char %s[%d];\n' % (s, size))
    if a.list:
        with open(a.list, 'w') as f:
            for s in stubs:
                f.write('F %s\n' % s)
            for s in data:
                f.write('D %s\n' % s)
    print('objects scanned: %d, undefined: %d, stub functions: %d, stub data: %d'
          % (len(files), len(undef), len(stubs), len(data)))
    if missing_cxx:
        print('unresolved C++ symbols (not stubbed):', file=sys.stderr)
        for s in missing_cxx[:50]:
            print('  ' + s, file=sys.stderr)
    if bad:
        print('unresolved non-GUI symbols (not stubbed):', file=sys.stderr)
        for s in bad:
            print('  ' + s, file=sys.stderr)
    return 2 if (bad or missing_cxx) else 0

if __name__ == '__main__':
    sys.exit(main())
