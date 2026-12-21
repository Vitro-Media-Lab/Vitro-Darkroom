#!/usr/bin/env python3
"""Small synthetic Bayer DNG (RGGB, 12 bit in 16, uncompressed) for the diagnostics
GPU vs CPU test: sky gradient, clipped sun (highlight reconstruction), colour patches,
grey ramp, mild noise (denoise). Camera RGB = linear sRGB primaries, D65."""
import math, random, struct, sys

W, H = 1024, 682
BLACK, WHITE = 256, 4095
out = sys.argv[1] if len(sys.argv) > 1 else "test-small.dng"
random.seed(1124)
patches = [(.17,.08,.05),(.55,.30,.22),(.12,.18,.32),(.10,.15,.06),(.25,.22,.45),(.13,.48,.42),
           (.70,.30,.03),(.07,.10,.40),(.55,.10,.12),(.10,.04,.15),(.35,.50,.05),(.80,.45,.02)]

def scene(u, v):
    hz = .55 + .06 * math.sin(u * 7)
    if v < hz:
        t = v / hz; r, g, b = .25 + .35 * t, .40 + .25 * t, .85 - .25 * t
        s = 12 * math.exp(-((u - .78) ** 2 + (v - .18) ** 2 * 2.25) * 400)
        r, g, b = r + s, g + s * .95, b + s * .8
    else:
        t = (v - hz) / (1 - hz); r, g, b = .07 + .05 * t, .12 - .04 * t, .04
    if .88 < v < .95:
        gv = .18 * 2 ** (-8 + int(u * 16) * 10 / 15); r = g = b = gv
    if .66 < v < .84 and .05 < u < .95:
        col = min(5, int((u - .05) / .9 * 6)); row = 0 if v < .75 else 1
        lu = ((u - .05) / .9 * 6) % 1; lv = ((v - .66) / .09) % 1
        if .08 < lu < .92 and .1 < lv < .9: r, g, b = patches[row * 6 + col]
    return r, g, b

data = bytearray()
scale = (WHITE - BLACK) * 0.9           # 0.18 grey at ~16% of range, sun clips
for y in range(H):
    for x in range(W):
        rgb = scene(x / W, y / H)
        c = (0 if y % 2 == 0 else 1) + (0 if x % 2 == 0 else 1)   # RGGB -> 0,1,1,2
        val = BLACK + rgb[c] * scale
        val += random.gauss(0, math.sqrt(max(val - BLACK, 0) * 0.5 + 4))
        data += struct.pack("<H", int(min(WHITE, max(0, round(val)))))

def rat(x): return (int(round(x * 10000)), 10000)
XYZ2SRGB = [3.2406, -1.5372, -0.4986, -0.9689, 1.8758, 0.0415, 0.0557, -0.2040, 1.0570]
make, model, ucm = b"dtandroid\0", b"synthetic RGGB\0", b"dtandroid synthetic RGGB\0"
# (tag, type, values) ; types: 1 BYTE 2 ASCII 3 SHORT 4 LONG 5 RATIONAL 10 SRATIONAL
tags = [
    (254, 4, [0]), (256, 4, [W]), (257, 4, [H]), (258, 3, [16]), (259, 3, [1]), (262, 3, [32803]),
    (271, 2, make), (272, 2, model), (273, 4, [0]), (274, 3, [1]), (277, 3, [1]), (278, 4, [H]),
    (279, 4, [len(data)]), (284, 3, [1]), (33421, 3, [2, 2]), (33422, 1, [0, 1, 1, 2]),
    (50706, 1, [1, 4, 0, 0]), (50708, 2, ucm), (50714, 4, [BLACK]), (50717, 4, [WHITE]),
    (50721, 10, [rat(v) for v in XYZ2SRGB]), (50728, 5, [rat(1), rat(1), rat(1)]), (50778, 3, [21]),
]
size = {1: 1, 2: 1, 3: 2, 4: 4, 5: 8, 10: 8}
ifd_off = 8
extra_off = ifd_off + 2 + 12 * len(tags) + 4
entries, extra = b"", b""
strip_entry_index = None
for i, (tag, typ, vals) in enumerate(tags):
    if typ == 2: raw = bytes(vals)
    elif typ in (5, 10): raw = b"".join(struct.pack("<ii" if typ == 10 else "<II", *r) for r in vals)
    else: raw = b"".join(struct.pack({1: "<B", 3: "<H", 4: "<I"}[typ], v) for v in vals)
    count = len(raw) // size[typ]
    if len(raw) <= 4:
        field = raw.ljust(4, b"\0")
    else:
        field = struct.pack("<I", extra_off + len(extra)); extra += raw
        if len(extra) % 2: extra += b"\0"
    if tag == 273: strip_entry_index = i
    entries += struct.pack("<HHI", tag, typ, count) + field
data_off = extra_off + len(extra)
entries = bytearray(entries)
entries[strip_entry_index * 12 + 8: strip_entry_index * 12 + 12] = struct.pack("<I", data_off)
with open(out, "wb") as f:
    f.write(b"II*\0" + struct.pack("<I", ifd_off) + struct.pack("<H", len(tags)) + bytes(entries)
            + struct.pack("<I", 0) + extra + data)
print(out, data_off + len(data), "bytes")
