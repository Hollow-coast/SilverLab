#!/usr/bin/env python3
"""
Convert 33^3 or 65^3 Adobe .cube LUT files (e.g. from Jan Lohse's Spectral Film LUT, MIT)
into SilverLab's compact binary SL_LUT3D format with sanity checks and SHA-256 manifest.

SL_LUT3D binary layout (little-endian):
  0..7   : magic "SL_LUT3D" (8 bytes ASCII)
  8..11  : version uint32 (1)
  12..15 : size uint32 (e.g. 33 or 65)
  16..19 : flags uint32
             bit0 (1): red-fastest order (index = r + size*g + size*size*b)
             bit1 (2): uint16 payload (0..65535 -> 0.0..1.0); if 0, float32 payload
             bit2 (4): linear input color space
  20..   : inputColorSpace (uint16 byteLen + UTF-8 bytes)
         : outputColorSpace (uint16 byteLen + UTF-8 bytes)
         : RGB payload (size^3 * 3 samples)
"""

import argparse
import hashlib
import json
import math
import os
import struct
import sys
from datetime import datetime, timezone

MAGIC = b"SL_LUT3D"
VERSION = 1
FLAG_RED_FASTEST = 1 << 0
FLAG_UINT16 = 1 << 1
FLAG_LINEAR_IN = 1 << 2


def parse_cube_file(path: str):
    title = None
    size = None
    domain_min = [0.0, 0.0, 0.0]
    domain_max = [1.0, 1.0, 1.0]
    comments = []
    values = []

    with open(path, "r", encoding="utf-8", errors="replace") as f:
        for raw_line in f:
            line = raw_line.strip()
            if not line:
                continue
            if line.startswith("#"):
                comments.append(line[1:].strip())
                continue
            parts = line.split()
            key = parts[0].upper()
            if key == "TITLE":
                title = line[len(parts[0]):].strip().strip('"')
            elif key == "LUT_3D_SIZE":
                size = int(parts[1])
            elif key == "DOMAIN_MIN":
                domain_min = [float(x) for x in parts[1:4]]
            elif key == "DOMAIN_MAX":
                domain_max = [float(x) for x in parts[1:4]]
            elif key in ("LUT_1D_SIZE", "LUT_1D_INPUT_RANGE", "LUT_3D_INPUT_RANGE"):
                continue
            elif len(parts) >= 3:
                try:
                    r, g, b = float(parts[0]), float(parts[1]), float(parts[2])
                    values.append((r, g, b))
                except ValueError:
                    continue

    if size is None or size not in (17, 33, 45, 65):
        raise ValueError(f"Unsupported or missing LUT_3D_SIZE ({size}) in {path}")
    expected = size * size * size
    if len(values) != expected:
        raise ValueError(f"Expected {expected} RGB triplets for size {size}, got {len(values)} in {path}")

    return {
        "title": title or os.path.splitext(os.path.basename(path))[0],
        "size": size,
        "domainMin": domain_min,
        "domainMax": domain_max,
        "comments": comments,
        "values": values,
    }


def sanity_check_lut(size: int, values: list, red_fastest: bool = True) -> dict:
    min_v = [float("inf")] * 3
    max_v = [float("-inf")] * 3
    for r, g, b in values:
        for c, v in enumerate((r, g, b)):
            if math.isnan(v) or math.isinf(v):
                raise ValueError(f"NaN/Inf detected in LUT payload: {(r, g, b)}")
            if v < min_v[c]:
                min_v[c] = v
            if v > max_v[c]:
                max_v[c] = v

    # Sample neutral grey axis (i, i, i)
    grey_axis = []
    for i in range(size):
        idx = (i + size * i + size * size * i)
        grey_axis.append(values[idx])

    grey_luma = [0.2126 * r + 0.7152 * g + 0.0722 * b for r, g, b in grey_axis]
    non_monotonic = sum(1 for a, b in zip(grey_luma, grey_luma[1:]) if b + 1e-3 < a)

    return {
        "minRgb": [round(x, 6) for x in min_v],
        "maxRgb": [round(x, 6) for x in max_v],
        "greyBlack": [round(x, 4) for x in grey_axis[0]],
        "greyMid": [round(x, 4) for x in grey_axis[size // 2]],
        "greyWhite": [round(x, 4) for x in grey_axis[-1]],
        "greyNonMonotonicSteps": non_monotonic,
    }


def write_sl_lut3d(
    out_path: str,
    size: int,
    values: list,
    input_cs: str = "sRGB",
    output_cs: str = "sRGB",
    use_uint16: bool = True,
    linear_input: bool = False,
    red_fastest: bool = True,
) -> str:
    flags = 0
    if red_fastest:
        flags |= FLAG_RED_FASTEST
    if use_uint16:
        flags |= FLAG_UINT16
    if linear_input:
        flags |= FLAG_LINEAR_IN

    in_bytes = input_cs.encode("utf-8")
    out_bytes = output_cs.encode("utf-8")

    buf = bytearray()
    buf += MAGIC
    buf += struct.pack("<III", VERSION, size, flags)
    buf += struct.pack("<H", len(in_bytes)) + in_bytes
    buf += struct.pack("<H", len(out_bytes)) + out_bytes

    if use_uint16:
        for r, g, b in values:
            ir = max(0, min(65535, int(round(r * 65535.0))))
            ig = max(0, min(65535, int(round(g * 65535.0))))
            ib = max(0, min(65535, int(round(b * 65535.0))))
            buf += struct.pack("<HHH", ir, ig, ib)
    else:
        for r, g, b in values:
            buf += struct.pack("<fff", r, g, b)

    os.makedirs(os.path.dirname(os.path.abspath(out_path)), exist_ok=True)
    with open(out_path, "wb") as f:
        f.write(buf)

    return hashlib.sha256(buf).hexdigest()


def sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def main():
    ap = argparse.ArgumentParser(description="Convert .cube 3D LUT to SilverLab SL_LUT3D binary")
    ap.add_argument("input_cube", help="Path to source .cube file")
    ap.add_argument("output_sl3d", help="Path to output .sl3d file")
    ap.add_argument("--input-cs", default="sRGB", help="Input color space label (sRGB / Linear-Rec709)")
    ap.add_argument("--output-cs", default="sRGB", help="Output color space label")
    ap.add_argument("--float32", action="store_true", help="Store float32 payload instead of uint16")
    ap.add_argument("--linear-in", action="store_true", help="Mark bit2 linear input flag")
    ap.add_argument("--manifest", help="Optional JSON manifest path to write/append entry")
    ap.add_argument("--source-id", default="spectral_film_lut", help="Source identifier")
    ap.add_argument("--license", default="MIT", help="License identifier")
    args = ap.parse_args()

    parsed = parse_cube_file(args.input_cube)
    checks = sanity_check_lut(parsed["size"], parsed["values"], red_fastest=True)
    src_sha = sha256_file(args.input_cube)
    out_sha = write_sl_lut3d(
        args.output_sl3d,
        size=parsed["size"],
        values=parsed["values"],
        input_cs=args.input_cs,
        output_cs=args.output_cs,
        use_uint16=not args.float32,
        linear_input=args.linear_in,
        red_fastest=True,
    )

    entry = {
        "title": parsed["title"],
        "size": parsed["size"],
        "inputColorSpace": args.input_cs,
        "outputColorSpace": args.output_cs,
        "redFastest": True,
        "sourceId": args.source_id,
        "license": args.license,
        "sourceFile": os.path.basename(args.input_cube),
        "sourceSha256": src_sha,
        "outputFile": os.path.basename(args.output_sl3d),
        "outputSha256": out_sha,
        "sanity": checks,
        "convertedAt": datetime.now(timezone.utc).isoformat(),
    }

    if args.manifest:
        with open(args.manifest, "w", encoding="utf-8") as mf:
            json.dump(entry, mf, indent=2)

    print(f"Converted {args.input_cube} ({parsed['size']}^3) -> {args.output_sl3d} [sha256={out_sha[:12]}]")
    print(f"  greyBlack={checks['greyBlack']} greyMid={checks['greyMid']} greyWhite={checks['greyWhite']}")


if __name__ == "__main__":
    main()
