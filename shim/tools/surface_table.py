#!/usr/bin/env python3
"""Generate the API surface tables. Usage: surface_table.py <darktable_root> <survey.json>"""
import json, sys, os, re, glob, collections
root, sj = sys.argv[1], sys.argv[2]
d = json.load(open(sj))
funcs = d["funcs"]; macros = d["macros"]
macro_funcs = {"dt_opencl_set_kernel_args": "dt_opencl_set_kernel_args_internal",
               "dt_opencl_enqueue_kernel_2d_args": "dt_opencl_enqueue_kernel_2d_args_internal",
               "dt_opencl_enqueue_kernel_2d_local_args": "dt_opencl_enqueue_kernel_2d_local_args_internal",
               "dt_opencl_enqueue_kernel_1d_args": "dt_opencl_enqueue_kernel_1d_args_internal"}
real = [f for f in funcs if f not in macro_funcs]
pat = re.compile(r"\b(dt_opencl_[a-z0-9_]+|CLARG|CLARGINT|CLARGFLOAT|CLARRAY|CLFLARRAY|CLLOCAL|ROUNDUPDWD|ROUNDUPDHT|ROUNDUP|CLIMG_ORIGIN)\b")
def scan(files):
  c = collections.Counter()
  for f in files:
    s = open(f, errors="replace").read()
    s = re.sub(r"/\*.*?\*/", "", s, flags=re.S); s = re.sub(r"//[^\n]*", "", s)
    for m in pat.finditer(s):
      n = m.group(1)
      if not n.endswith("_t"): c[n] += 1
  return c
I = lambda *p: [os.path.join(root, x) for x in p]
G = lambda p: sorted(glob.glob(os.path.join(root, p)))
mods = collections.OrderedDict([
 ("spektrafilm", I("src/iop/spektrafilm.c")),
 ("demosaic", I("src/iop/demosaic.c") + G("src/iop/demosaicing/*.c")),
 ("rawprepare", I("src/iop/rawprepare.c")),
 ("highlights", I("src/iop/highlights.c") + G("src/iop/hlreconstruct/*.c")),
 ("temperature", I("src/iop/temperature.c")),
 ("exposure", I("src/iop/exposure.c")),
 ("colorin", I("src/iop/colorin.c")),
 ("colorout", I("src/iop/colorout.c")),
 ("sigmoid", I("src/iop/sigmoid.c")),
 ("filmicrgb", I("src/iop/filmicrgb.c")),
])
helpers = collections.OrderedDict([
 ("pixelpipe+tiling", I("src/develop/pixelpipe_hb.c", "src/develop/tiling.c")),
 ("blend", I("src/develop/blend.c") + G("src/develop/blends/*.c")),
 ("gaussian.c", I("src/common/gaussian.c")),
 ("dng_opcode.c", I("src/common/dng_opcode.c")),
 ("interpolation.c", I("src/common/interpolation.c")),
 ("bilinear.c", I("src/common/bilinear.c")),
 ("iop_profile.c", I("src/common/iop_profile.c")),
])
allf = G("src/iop/**/*.c") 
allf = sorted(set(glob.glob(os.path.join(root, "src/iop/**/*.c"), recursive=True)))
devf = sorted(set(glob.glob(os.path.join(root, "src/develop/**/*.c"), recursive=True)))
comf = sorted(f for f in glob.glob(os.path.join(root, "src/common/**/*.c"), recursive=True) if os.path.basename(f) not in ("opencl.c", "dlopencl.c"))
tot = {"iop": scan(allf), "develop": scan(devf), "common": scan(comf)}
cols = list(mods) + list(helpers)
mc = {k: scan(v) for k, v in list(mods.items()) + list(helpers.items())}
def used(c, n):
  return c.get(n, 0)
names = real + list(macro_funcs) + ["CLARG","CLARGINT","CLARGFLOAT","CLARRAY","CLFLARRAY","CLLOCAL","CLIMG_ORIGIN","ROUNDUP","ROUNDUPDWD","ROUNDUPDHT"]
rows = []
for n in names:
  t = [tot[g].get(n, 0) for g in ("iop","develop","common")]
  rows.append((n, t, [used(mc[c], n) for c in cols]))
rows.sort(key=lambda r: -sum(r[1]))
out = []
out.append("| entry point | iop | develop | common | " + " | ".join(cols) + " |")
out.append("|" + "---|" * (4 + len(cols)))
for n, t, u in rows:
  out.append(f"| {n} | {t[0]} | {t[1]} | {t[2]} | " + " | ".join(str(x) if x else "." for x in u) + " |")
print("\n".join(out))
# summaries
def callable_set(c):
  s = set()
  for n in real:
    if c.get(n): s.add(n)
  for m, i in macro_funcs.items():
    if c.get(m): s.add(i)
  return s
allc = collections.Counter()
for g in tot.values(): allc.update(g)
S_all = callable_set(allc)
S_unused = [n for n in real if n not in S_all]
print("\nSUMMARY")
print("header real functions:", len(real))
print("called outside opencl.c:", len(S_all))
print("unused outside opencl.c:", S_unused)
pri = set()
for k in mods: 
  s = callable_set(mc[k]); pri |= s
  print(k, len(s), sorted(s))
for k in helpers:
  s = callable_set(mc[k]); print(k, len(s), sorted(s))
hs = set()
for k in helpers: hs |= callable_set(mc[k])
print("priority modules union:", len(pri))
print("priority + helpers + pipe union:", len(pri | hs), sorted(pri | hs))
