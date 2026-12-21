#!/usr/bin/env python3
"""Static check of /home/claude/work/android-prefix/dist for Android arm64 / API 29.

For every ELF under dist/lib (jniLibs and the module dir):
  - aarch64 shared object, LOAD segments aligned to >= 16 KiB (Android 15+ 16 KB page devices)
  - no RPATH / RUNPATH
  - every NEEDED is a jniLib in dist/lib or an Android system lib (NDK API-29 stubs)
  - every undefined, non-weak dynamic symbol is defined by its NEEDED closure
    (plugins: plus libdarktable.so, which the loader has loaded before them)
  - darktable modules export the entry points the loader looks up
Build-machine path strings are reported as info. Exit 1 on any failure.
"""
import os, re, subprocess, sys

NDK = '/home/claude/tools/android-sdk/ndk/30.0.16248370'
TC = NDK + '/toolchains/llvm/prebuilt/linux-x86_64'
READELF = TC + '/bin/llvm-readelf'
NM = TC + '/bin/llvm-nm'
API = '29'
SYS = TC + '/sysroot/usr/lib/aarch64-linux-android/' + API
SYSLIBS = ['libc.so', 'libm.so', 'libdl.so', 'liblog.so', 'libvulkan.so', 'libandroid.so', 'libz.so']
DIST = sys.argv[1] if len(sys.argv) > 1 else '/home/claude/work/android-prefix/dist'
LIB = os.path.join(DIST, 'lib')

def sh(*a):
    return subprocess.run(a, capture_output=True, text=True).stdout

def dyn(path):
    out = sh(READELF, '-d', path)
    needed = re.findall(r'\(NEEDED\)\s+Shared library: \[(.+?)\]', out)
    rpath = re.findall(r'\((?:RPATH|RUNPATH)\)\s+.*\[(.+?)\]', out)
    soname = re.findall(r'\(SONAME\)\s+Library soname: \[(.+?)\]', out)
    return needed, rpath, soname[0] if soname else None

def syms(path):
    defined, undef = set(), set()
    for line in sh(NM, '-D', path).splitlines():
        p = line.split()
        if len(p) == 2 and p[0] in ('U',):
            undef.add(p[1].split('@')[0])
        elif len(p) == 2 and p[0] in ('w', 'v'):
            pass
        elif len(p) == 3 and p[1] not in ('U', 'w', 'v'):
            defined.add(p[2].split('@')[0])
    return defined, undef

def header(path):
    out = sh(READELF, '-h', '-l', '-W', path)
    machine = 'AArch64' in out
    aligns = [int(m, 16) for m in re.findall(r'^\s*LOAD\s+\S+\s+\S+\s+\S+\s+\S+\s+\S+\s+\S+\s+(0x[0-9a-f]+)', out, re.M)]
    return machine, aligns

elfs = []
for root, _, files in os.walk(LIB):
    for f in files:
        if f.endswith('.so'):
            elfs.append(os.path.join(root, f))
BIN = os.path.join(DIST, 'bin')
if os.path.isdir(BIN):
    elfs += [os.path.join(BIN, f) for f in os.listdir(BIN)]
elfs.sort()
jni = {os.path.basename(p): p for p in elfs if os.path.dirname(p) == LIB}

info = {}
for p in elfs:
    needed, rpath, soname = dyn(p)
    d, u = syms(p)
    info[p] = dict(needed=needed, rpath=rpath, soname=soname, defined=d, undef=u)
sysdef = {}
for s in SYSLIBS:
    sysdef[s] = syms(os.path.join(SYS, s))[0]

def closure(p, seen=None):
    seen = seen if seen is not None else set()
    for n in info[p]['needed']:
        if n in seen:
            continue
        seen.add(n)
        if n in jni:
            closure(jni[n], seen)
    return seen

def provided(names):
    s = set()
    for n in names:
        if n in jni:
            s |= info[jni[n]]['defined']
        elif n in sysdef:
            s |= sysdef[n]
    return s

fails = []
MODULE_SYMS = {
    'plugins': ['dt_module_dt_version', 'dt_module_mod_version', 'name', 'process'],
    'format': ['dt_module_dt_version', 'dt_module_mod_version', 'name', 'write_image'],
    'storage': ['dt_module_dt_version', 'dt_module_mod_version', 'name', 'store'],
}
hostpath = re.compile(rb'/home/claude|/usr/lib/x86_64|/root/')
hostpath_files = []
for p in elfs:
    rel = os.path.relpath(p, DIST)
    i = info[p]
    machine, aligns = header(p)
    if not machine:
        fails.append('%s: not AArch64' % rel)
    if aligns and min(aligns) < 0x4000:
        fails.append('%s: LOAD alignment %s < 16 KiB' % (rel, hex(min(aligns))))
    if i['rpath']:
        fails.append('%s: RPATH/RUNPATH %s' % (rel, i['rpath']))
    for n in i['needed']:
        if n not in jni and n not in SYSLIBS:
            fails.append('%s: NEEDED %s is neither in dist/lib nor an Android system lib' % (rel, n))
    names = closure(p)
    base = os.path.basename(p)
    is_module = base.startswith(('libdtiop_', 'libdtformat_', 'libdtstorage_')) or os.path.dirname(p) not in (LIB, BIN)
    if is_module:
        names |= {'libdarktable.so'} | closure(jni['libdarktable.so'])
    missing = sorted(s for s in i['undef'] - provided(names)
                     if s not in ('__cxa_finalize', '__cxa_atexit', '__register_atfork'))
    if missing:
        fails.append('%s: %d unresolved symbols: %s' % (rel, len(missing), ' '.join(missing[:15])))
    if is_module:
        kind = ('plugins' if base.startswith('libdtiop_') else 'format' if base.startswith('libdtformat_')
                else 'storage' if base.startswith('libdtstorage_')
                else 'plugins' if os.path.basename(os.path.dirname(p)) == 'plugins' else os.path.basename(os.path.dirname(p)))
        if base.startswith('libdt') and i['soname'] != base:
            fails.append('%s: soname %s does not match the file name' % (rel, i['soname']))
        for s in MODULE_SYMS.get(kind, []):
            if s not in i['defined']:
                fails.append('%s: module does not export %s' % (rel, s))
    with open(p, 'rb') as fh:
        m = hostpath.search(fh.read())
        if m:
            hostpath_files.append(rel)

if hostpath_files:
    # informational: OpenMP source-location idents, __FILE__, glib/lensfun compile-time prefix dirs that do not
    # exist on the device (they fall back). Not RUNPATH, not used to find libraries.
    print('info: %d files carry build-machine path strings (not RUNPATH; harmless): %s'
          % (len(hostpath_files), ' '.join(os.path.basename(f) for f in hostpath_files[:8]) + ' ...'))
n_mod = sum(1 for p in elfs if os.path.basename(p).startswith(('libdtiop_', 'libdtformat_', 'libdtstorage_')))
print('modules in the flat layout: %d' % n_mod)
print('checked %d ELF files (%d jniLibs, %d not in dist/lib top level) against dist/lib + Android API %s system libs %s'
      % (len(elfs), len(jni), len(elfs) - len(jni), API, ' '.join(SYSLIBS)))
if fails:
    print('FAIL (%d):' % len(fails))
    for f in fails:
        print('  ' + f)
    sys.exit(1)
print('OK: no missing NEEDED, no unresolved symbols, no RPATH/RUNPATH, all AArch64, 16 KiB aligned, module entry points present')
