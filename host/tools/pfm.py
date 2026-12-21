#!/usr/bin/env python3
"""PFM helpers for the parity tests.
  pfm.py png in.pfm out.png [maxdim]   quick look (linear Rec2020 -> sRGB-ish, no gamut mapping)
  pfm.py diff a.pfm b.pfm [--json]     max / mean / p99.9 abs diff, PSNR on [0,1], count > 1/255
"""
import sys, json, zlib, struct
import numpy as np

def read_pfm(p):
    with open(p, 'rb') as f:
        hdr = f.readline().strip()
        ch = 3 if hdr == b'PF' else 1
        w, h = map(int, f.readline().split())
        scale = float(f.readline())
        data = np.frombuffer(f.read(), dtype='<f4' if scale < 0 else '>f4')
    return data.reshape(h, w, ch)[::-1].astype(np.float32)

def write_png(p, rgb8):
    h, w, _ = rgb8.shape
    raw = b''.join(b'\x00' + rgb8[y].tobytes() for y in range(h))
    def chunk(t, d): return struct.pack('>I', len(d)) + t + d + struct.pack('>I', zlib.crc32(t + d) & 0xffffffff)
    with open(p, 'wb') as f:
        f.write(b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', struct.pack('>IIBBBBB', w, h, 8, 2, 0, 0, 0))
                + chunk(b'IDAT', zlib.compress(raw, 6)) + chunk(b'IEND', b''))

def to_png(src, dst, maxdim=1200):
    a = read_pfm(src)
    step = max(1, int(np.ceil(max(a.shape[:2]) / maxdim)))
    a = a[::step, ::step]
    m = np.array([[1.6605, -0.5876, -0.0728], [-0.1246, 1.1329, -0.0083], [-0.0182, -0.1006, 1.1187]], np.float32)
    s = np.clip(a @ m.T, 0, 1)
    s = np.where(s <= 0.0031308, 12.92 * s, 1.055 * np.power(s, 1 / 2.4) - 0.055)
    write_png(dst, (np.clip(s, 0, 1) * 255 + 0.5).astype(np.uint8))

def diff(pa, pb):
    a, b = read_pfm(pa), read_pfm(pb)
    if a.shape != b.shape:
        return {"error": f"shape {a.shape} vs {b.shape}"}
    d = np.abs(a - b)
    finite = np.isfinite(d)
    d = np.where(finite, d, 0)
    mse = float(np.mean(np.clip(a, 0, 1) - np.clip(b, 0, 1)) ** 2) if False else float(np.mean((np.clip(a, 0, 1) - np.clip(b, 0, 1)) ** 2))
    return {"shape": list(a.shape), "max_abs": float(d.max()), "mean_abs": float(d.mean()),
            "p999_abs": float(np.quantile(d, 0.999)), "nonfinite": int((~finite).sum()),
            "frac_gt_1_255": float((d > 1 / 255).mean()),
            "psnr_db": float(10 * np.log10(1.0 / mse)) if mse > 0 else float('inf'),
            "mean_a": float(a.mean()), "mean_b": float(b.mean())}

if __name__ == '__main__':
    if sys.argv[1] == 'png':
        to_png(sys.argv[2], sys.argv[3], int(sys.argv[4]) if len(sys.argv) > 4 else 1200)
    elif sys.argv[1] == 'diff':
        r = diff(sys.argv[2], sys.argv[3])
        print(json.dumps(r) if '--json' in sys.argv else '\n'.join(f'{k}: {v}' for k, v in r.items()))
