#!/usr/bin/env python3
"""MVP stack surface: dt_opencl_* functions needed by a list of modules, following calls
into helper functions in src/common and src/develop (per function, transitive).
Usage: stack_surface.py <darktable_root> mod1,mod2,...  (module = src/iop/<mod>.c)"""
import re, sys, os, glob, collections
root = sys.argv[1]; mods = sys.argv[2].split(",")
hdr = open(os.path.join(root, "src/common/opencl.h")).read().split("\n#else\n")[0]
macro = {"dt_opencl_set_kernel_args": "dt_opencl_set_kernel_args_internal",
         "dt_opencl_enqueue_kernel_2d_args": "dt_opencl_enqueue_kernel_2d_args_internal",
         "dt_opencl_enqueue_kernel_2d_local_args": "dt_opencl_enqueue_kernel_2d_local_args_internal",
         "dt_opencl_enqueue_kernel_1d_args": "dt_opencl_enqueue_kernel_1d_args_internal",
         "ROUNDUPDWD": "dt_opencl_dev_roundup_width", "ROUNDUPDHT": "dt_opencl_dev_roundup_height"}
api = set(re.findall(r"\b(dt_opencl_[a-z0-9_]+)\s*\(", hdr)) - set(macro)
def strip(s):
  s = re.sub(r"/\*.*?\*/", "", s, flags=re.S); return re.sub(r"//[^\n]*", "", s)
def api_in(s):
  out = set()
  for n in re.findall(r"\b(dt_opencl_[a-z0-9_]+|ROUNDUPDWD|ROUNDUPDHT)\b", s):
    n = macro.get(n, n)
    if n in api: out.add(n)
  return out
# index helper functions (top level definitions) in common + develop
funcs = {}   # name -> (file, body)
files = [f for f in glob.glob(os.path.join(root, "src/common/**/*.[ch]"), recursive=True)
         + glob.glob(os.path.join(root, "src/develop/**/*.[ch]"), recursive=True)
         if os.path.basename(f) not in ("opencl.c", "opencl.h", "dlopencl.c", "dlopencl.h")]
defre = re.compile(r"^(?:static\s+)?(?:inline\s+)?[A-Za-z_][\w\s\*]*?\b([a-z_][a-z0-9_]*)\s*\(([^;{]*?)\)\s*\{", re.M | re.S)
for f in files:
  s = strip(open(f, errors="replace").read())
  for m in defre.finditer(s):
    name = m.group(1)
    if name in ("if", "for", "while", "switch", "return", "sizeof"): continue
    i = m.end(); depth = 1
    while i < len(s) and depth:
      if s[i] == "{": depth += 1
      elif s[i] == "}": depth -= 1
      i += 1
    funcs.setdefault(name, (os.path.relpath(f, root), s[m.start():i]))
callre = re.compile(r"\b([a-z_][a-z0-9_]*)\s*\(")
memo = {}
def closure(name, seen):
  if name in memo: return memo[name]
  if name in seen or name not in funcs: return (set(), set())
  seen.add(name)
  body = funcs[name][1]
  a = api_in(body); used = {name}
  for c in set(callre.findall(body)):
    if c in funcs and c != name and not c.startswith("dt_opencl_"):
      ca, cu = closure(c, seen); a |= ca; used |= cu
  memo[name] = (a, used)
  return memo[name]
def modfiles(m):
  base = os.path.join(root, "src/iop", m + ".c")
  fs = [base]; s = open(base).read()
  for inc in re.findall(r'#include\s+"((?:iop/)?(?:demosaicing|hlreconstruct)/[\w.]+)"', s):
    p = os.path.join(root, "src", inc) if inc.startswith("iop/") else os.path.join(root, "src/iop", inc)
    fs.append(p)
  return fs
res = collections.OrderedDict()
for m in mods:
  s = strip("".join(open(f, errors="replace").read() for f in modfiles(m)))
  direct = api_in(s); via = set(); helpers = set()
  for c in set(callre.findall(s)):
    if c in funcs and not c.startswith("dt_opencl_"):
      a, u = closure(c, set())
      if a: via |= a; helpers |= {funcs[x][0] + ":" + x for x in u if api_in(funcs[x][1])}
  res[m] = (direct, via - direct, helpers)
for m, (d, v, h) in res.items():
  print(f"MOD {m} direct={len(d)} via_helpers={len(v)} total={len(d|v)}")
  print("  direct:", " ".join(sorted(x.replace('dt_opencl_','') for x in d)))
  print("  via:   ", " ".join(sorted(x.replace('dt_opencl_','') for x in v)))
  print("  helpers:", " ".join(sorted(h)))
# pipeline code paths
pipe = set()
for f in ("src/develop/pixelpipe_hb.c", "src/develop/tiling.c", "src/develop/blend.c"):
  s = strip(open(os.path.join(root, f)).read()); a = api_in(s); print("PIPE", f, len(a), " ".join(sorted(x.replace('dt_opencl_','') for x in a))); pipe |= a
U = set()
for m, (d, v, h) in res.items(): U |= d | v
print("STACK_MODULES_UNION", len(U))
print("STACK_PLUS_PIPE_UNION", len(U | pipe), " ".join(sorted(x.replace('dt_opencl_','') for x in (U | pipe))))
print("PIPE_ONLY", " ".join(sorted(x.replace('dt_opencl_','') for x in (pipe - U))))
sp = res.get("spektrafilm"); 
if sp: print("SPEKTRAFILM", len(sp[0] | sp[1]), " ".join(sorted(x.replace('dt_opencl_','') for x in sp[0] | sp[1])))
print("API_TOTAL", len(api))
print("NOT_IN_MVP", " ".join(sorted(x.replace('dt_opencl_','') for x in api - U - pipe)))
