#!/usr/bin/env python3
"""Survey dt_opencl_* usage across darktable source. Usage: api_survey.py <darktable_root>"""
import re, sys, os, glob, collections, json
root = sys.argv[1]
hdr = open(os.path.join(root, "src/common/opencl.h")).read()
# Only the HAVE_OPENCL part (before the #else stub block)
main = hdr.split("\n#else\n")[0]
funcs = sorted(set(re.findall(r"\b(dt_opencl_[a-z0-9_]+)\s*\(", main)))
macros = sorted(set(re.findall(r"#define\s+(dt_opencl_[a-z0-9_]+|CL[A-Z]+|ROUNDUP[A-Z]*|CLIMG_ORIGIN)\b", main)))
names = sorted(set(funcs) | set(macros))
# internal names are reached through macros; keep them but mark
groups = {
  "iop": sorted(glob.glob(os.path.join(root, "src/iop/*.c")) + glob.glob(os.path.join(root, "src/iop/*.h"))),
  "develop": sorted(glob.glob(os.path.join(root, "src/develop/**/*.c"), recursive=True) + glob.glob(os.path.join(root, "src/develop/**/*.h"), recursive=True)),
  "common": sorted(f for f in glob.glob(os.path.join(root, "src/common/**/*.[ch]"), recursive=True) if not os.path.basename(f).startswith("opencl.") and "dlopencl" not in f),
}
pat = re.compile(r"\b(dt_opencl_[a-z0-9_]+|CLARG|CLARGINT|CLARGFLOAT|CLARRAY|CLFLARRAY|CLLOCAL|CLWRAP|ROUNDUPDWD|ROUNDUPDHT|ROUNDUP|CLIMG_ORIGIN)\b")
rawpat = re.compile(r"\b(cl[A-Z][A-Za-z0-9]+)\s*\(")
raw_dl = re.compile(r"->(cl[A-Z][A-Za-z0-9]+)\s*\)?\s*\(")
counts = {g: collections.Counter() for g in groups}
perfile = collections.defaultdict(collections.Counter)
raw = collections.defaultdict(collections.Counter)
clmem_images = collections.Counter()
for g, files in groups.items():
  for f in files:
    try: s = open(f, errors="replace").read()
    except: continue
    # strip comments roughly
    s2 = re.sub(r"/\*.*?\*/", "", s, flags=re.S)
    s2 = re.sub(r"//[^\n]*", "", s2)
    rel = os.path.relpath(f, root)
    for m in pat.finditer(s2):
      n = m.group(1)
      if n.endswith("_t") : continue
      counts[g][n] += 1
      perfile[rel][n] += 1
    for m in rawpat.finditer(s2):
      n = m.group(1)
      raw[rel][n] += 1
    for m in raw_dl.finditer(s2):
      raw[rel]["(dlocl)"+m.group(1)] += 1
json.dump({"funcs": funcs, "macros": macros, "counts": {g: dict(c) for g, c in counts.items()},
           "perfile": {k: dict(v) for k, v in perfile.items()}, "raw": {k: dict(v) for k, v in raw.items() if v}},
          open(sys.argv[2], "w"), indent=1)
print(len(funcs), "funcs in header;", len(macros), "macros")
