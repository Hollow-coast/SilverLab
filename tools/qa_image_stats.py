#!/usr/bin/env python3
"""Image statistics for SilverLab QA. No hard dependency on Pillow/NumPy.

Usage:
  python3 tools/qa_image_stats.py IMAGE [--crop X0,Y0,X1,Y1] [--step 2]

Prints meanRGB and luma p5/p50/p95. Pillow is used when available; otherwise
the script converts PNG to BMP with macOS `sips` and parses the bitmap itself.
"""
import argparse
import os
import struct
import subprocess
import sys
import tempfile


def load_with_pillow(path):
    from PIL import Image
    im = Image.open(path).convert('RGB')
    return list(im.getdata()), im.size


def load_with_sips(path):
    tmp = tempfile.NamedTemporaryFile(suffix='.bmp', delete=False)
    tmp.close()
    try:
        subprocess.run(['sips', '-s', 'format', 'bmp', path, '--out', tmp.name],
                       check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        data = open(tmp.name, 'rb').read()
    finally:
        os.unlink(tmp.name)

    off = struct.unpack_from('<I', data, 10)[0]
    w = struct.unpack_from('<i', data, 18)[0]
    h = struct.unpack_from('<i', data, 22)[0]
    bpp = struct.unpack_from('<H', data, 28)[0]
    if bpp not in (24, 32):
        raise RuntimeError(f'unsupported BMP bpp={bpp}')
    top_down = h < 0
    h = abs(h)
    bpp //= 8
    stride = ((w * bpp * 8 + 31) // 32) * 4
    pixels = []
    for y in range(h):
        row_y = y if top_down else h - 1 - y
        base = off + row_y * stride
        idx = base
        for _ in range(w):
            b, g, r = data[idx], data[idx + 1], data[idx + 2]
            pixels.append((r, g, b))
            idx += bpp
    return pixels, (w, h)


def percentile(sorted_values, q):
    if not sorted_values:
        return 0.0
    pos = (len(sorted_values) - 1) * q
    lo = int(pos)
    hi = min(lo + 1, len(sorted_values) - 1)
    frac = pos - lo
    return sorted_values[lo] * (1 - frac) + sorted_values[hi] * frac


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('image')
    ap.add_argument('--crop', default=None, help='X0,Y0,X1,Y1 in source pixels')
    ap.add_argument('--step', type=int, default=2, help='sample every Nth pixel')
    args = ap.parse_args()

    try:
        pixels, size = load_with_pillow(args.image)
    except Exception:
        pixels, size = load_with_sips(args.image)

    x0 = y0 = 0
    x1, y1 = size
    if args.crop:
        x0, y0, x1, y1 = (int(v) for v in args.crop.split(','))
    x1 = min(x1, size[0]); y1 = min(y1, size[1])

    means = [0.0, 0.0, 0.0]
    luma = []
    count = 0
    step = max(1, args.step)
    for y in range(y0, y1, step):
        row = y * size[0]
        for x in range(x0, x1, step):
            r, g, b = pixels[row + x]
            means[0] += r; means[1] += g; means[2] += b
            luma.append((0.2126 * r + 0.7152 * g + 0.0722 * b) / 255.0)
            count += 1
    if not count:
        raise SystemExit('empty crop')
    luma.sort()
    print('crop', (x0, y0, x1, y1), 'samples', count)
    print('meanRGB', tuple(round(v / count, 1) for v in means))
    print('luma p5/p50/p95',
          tuple(round(percentile(luma, q), 3) for q in (0.05, 0.5, 0.95)))


if __name__ == '__main__':
    main()
