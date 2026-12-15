#!/usr/bin/env python3
"""
Import spektrafilm-derived latent spectral tables from relaxer12/latent-spectral-tables
(CC BY-SA 4.0) into SilverLab compact binary + JSON assets.

Source layout:
  <id>-spectral.bin       : 7 x 33^3 x 3 uint16 LE (EV -4..+2), sRGB code in/out,
                            RED SLOWEST, BLUE FASTEST!
  <id>-spectral.json      : exposure grey axis, silver density, DIR couplers, scatter, grainUm/grainN
  <id>-spectral-grain.bin : 9^3 x 7 x 9 float32 LE (3x3 dye-noise -> output color matrices)

Output layout (SLLT v1, little-endian):
  0..7   : magic "SLLT0001" (8 bytes ASCII)
  8..11  : version uint32 (1)
  12..15 : lutSize uint32 (33)
  16..19 : stopCount uint32 (7)
  20..23 : flags uint32 (bit0 = 1 -> transposed to RED FASTEST for GLES sampler3D!)
  24..27 : grainGridSize uint32 (9, or 0 if absent)
  28..55 : 7 float32 exposure stops [-4, -3, -2, -1, 0, +1, +2]
  56..   : 7 * 33^3 * 3 uint16 LE (transposed to RED FASTEST: r + 33*g + 33*33*b)
         : grainGridSize^3 * stopCount * 9 float32 LE (if grainGridSize > 0)
"""

import argparse
import hashlib
import json
import os
import struct
from datetime import datetime, timezone

MAGIC = b"SLLT0001"
VERSION = 1
FLAG_RED_FASTEST = 1 << 0
FLAG_UINT16 = 1 << 1
EXPOSURE_STOPS = [-4.0, -3.0, -2.0, -1.0, 0.0, 1.0, 2.0]


def transpose_red_slowest_to_red_fastest(raw_u16: list, n: int) -> list:
    """
    Source index (red slowest, blue fastest): ((r * n + g) * n + b) * 3
    Target index (red fastest, blue slowest): ((b * n + g) * n + r) * 3
    """
    out = [0] * (n * n * n * 3)
    for r in range(n):
        for g in range(n):
            for b in range(n):
                src = ((r * n + g) * n + b) * 3
                dst = ((b * n + g) * n + r) * 3
                out[dst] = raw_u16[src]
                out[dst + 1] = raw_u16[src + 1]
                out[dst + 2] = raw_u16[src + 2]
    return out


def sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def convert_stock(src_dir: str, stock_id: str, out_dir: str) -> dict:
    bin_path = os.path.join(src_dir, f"{stock_id}-spectral.bin")
    json_path = os.path.join(src_dir, f"{stock_id}-spectral.json")
    grain_path = os.path.join(src_dir, f"{stock_id}-spectral-grain.bin")

    if not os.path.isfile(bin_path) or not os.path.isfile(json_path):
        raise FileNotFoundError(f"Missing spectral bin/json for {stock_id} in {src_dir}")

    with open(bin_path, "rb") as f:
        bin_bytes = f.read()
    with open(json_path, "r", encoding="utf-8") as f:
        meta = json.load(f)

    n = 33
    stops = 7
    per_stop_samples = n * n * n * 3
    expected_bin_bytes = stops * per_stop_samples * 2
    if len(bin_bytes) != expected_bin_bytes:
        raise ValueError(f"{bin_path}: expected {expected_bin_bytes} bytes, got {len(bin_bytes)}")

    all_u16 = struct.unpack(f"<{stops * per_stop_samples}H", bin_bytes)
    transposed_stops = []
    for s in range(stops):
        slice_s = all_u16[s * per_stop_samples : (s + 1) * per_stop_samples]
        transposed_stops.extend(transpose_red_slowest_to_red_fastest(slice_s, n))

    grain_bytes = b""
    grain_grid = 0
    grain_sha = None
    if os.path.isfile(grain_path):
        with open(grain_path, "rb") as f:
            grain_bytes = f.read()
        expected_grain_bytes = (9 ** 3) * stops * 9 * 4
        if len(grain_bytes) != expected_grain_bytes:
            raise ValueError(f"{grain_path}: expected {expected_grain_bytes} bytes, got {len(grain_bytes)}")
        grain_grid = 9
        grain_sha = hashlib.sha256(grain_bytes).hexdigest()

    flags = FLAG_RED_FASTEST | FLAG_UINT16
    out_buf = bytearray()
    out_buf += MAGIC
    out_buf += struct.pack("<IIIIII", VERSION, n, stops, flags, grain_grid, 0)
    out_buf += struct.pack("<7f", *EXPOSURE_STOPS)
    out_buf += struct.pack(f"<{len(transposed_stops)}H", *transposed_stops)
    if grain_grid > 0:
        out_buf += grain_bytes

    os.makedirs(out_dir, exist_ok=True)
    out_bin_name = f"film_profile_latent_{stock_id}.bin"
    out_json_name = f"film_profile_latent_{stock_id}.json"
    out_bin_path = os.path.join(out_dir, out_bin_name)
    out_json_path = os.path.join(out_dir, out_json_name)

    with open(out_bin_path, "wb") as f:
        f.write(out_buf)

    out_sha = hashlib.sha256(out_buf).hexdigest()

    profile_json = {
        "id": stock_id,
        "binaryFile": out_bin_name,
        "lutSize": n,
        "exposureStops": EXPOSURE_STOPS,
        "redFastest": True,
        "inputColorSpace": "sRGB",
        "outputColorSpace": "sRGB",
        "grainGridSize": grain_grid,
        "grainUm": meta.get("grainUm") or meta.get("grain", {}).get("um"),
        "grainN": meta.get("grainN") or meta.get("grain", {}).get("n"),
        "couplers": meta.get("couplers"),
        "scatter": meta.get("scatter"),
        "silver": meta.get("silver"),
        "source": "Derived from spektrafilm by Andrea Volpato via relaxer12/latent-spectral-tables",
        "license": "CC BY-SA 4.0",
        "attribution": (
            "Derived from spektrafilm by Andrea Volpato (https://github.com/andreavolpato/spektrafilm) "
            "via latent-spectral-tables (https://github.com/relaxer12/latent-spectral-tables), "
            "Licensed CC BY-SA 4.0, Modified by SilverLab (v3.5): transposed red-slowest -> red-fastest."
        ),
        "sourceBinSha256": sha256_file(bin_path),
        "sourceGrainSha256": grain_sha,
        "outputBinSha256": out_sha,
        "convertedAt": datetime.now(timezone.utc).isoformat(),
    }
    with open(out_json_path, "w", encoding="utf-8") as f:
        json.dump(profile_json, f, indent=2)

    print(f"Converted latent profile {stock_id} -> {out_bin_name} ({len(out_buf)} bytes, grain={grain_grid}^3x7)")
    return profile_json


def main():
    ap = argparse.ArgumentParser(description="Import latent-spectral-tables into SilverLab SLLT v1")
    ap.add_argument("--src-dir", required=True, help="Directory containing <id>-spectral.bin/json")
    ap.add_argument("--out-dir", required=True, help="Output directory (e.g. app/src/main/assets/latentprofiles)")
    ap.add_argument("--stocks", nargs="+", required=True, help="Stock IDs to import")
    args = ap.parse_args()

    entries = []
    for sid in args.stocks:
        entries.append(convert_stock(args.src_dir, sid, args.out_dir))

    manifest = {
        "format": "SLLT0001",
        "version": 1,
        "generatedAt": datetime.now(timezone.utc).isoformat(),
        "license": "CC BY-SA 4.0",
        "profiles": entries,
    }
    with open(os.path.join(args.out_dir, "manifest.json"), "w", encoding="utf-8") as mf:
        json.dump(manifest, mf, indent=2)
    print(f"Wrote {len(entries)} latent profiles to {args.out_dir}/manifest.json")


if __name__ == "__main__":
    main()
