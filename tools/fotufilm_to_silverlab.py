#!/usr/bin/env python3
"""Offline converter: Fotufilm Engine film profiles -> SilverLab v3.4 compact binary (.slfp).

Source data: https://github.com/dhaliwalx/fotufilm-engine (revision b0fd4cf...), film profiles
under Sources/FotufilmCore/Stocks/*.json, licensed CC BY-SA 4.0 (see assets/credits/).

Only the fields used by SilverLab are extracted:
  - per-layer sampled characteristic curves (logExposure, density) -> Hermite C1 at runtime,
  - sensitivity 3x3, spectral dye peaks, 81-band minimum density,
  - grainSizeMM, grainStrength, grainDensityProfile, halationStrength,
  - paperCurve parameters (parametric in Fotufilm; stored verbatim, no paperCurve samples).

Binary layout (little-endian, "SLFP" v1):
  magic[4] = b"SLFP"
  u32 version (1)
  u32 flags (bit0 monochrome, bit1 reversal)
  u32 curveCount
  u32 sampleCount
  for each curve:
      f32[sampleCount] logExposure   (log10 exposure relative to mid-grey, 0 = 18% grey)
      f32[sampleCount] density       (diffuse density, absolute including base+fog)
  f32 grainSizeMm
  f32 grainStrength
  f32 paperMidDensity
  f32[9] sensitivity (row-major 3x3, zero if absent)
  f32[3] dyeDensity (peak value of spectral.imageDyeDensity per layer)
  f32[3] halation (halationStrength, 3 layers)
  f32[81] minimumDensity (spectral bands 380..780 nm / 5 nm; zero if absent)
  u32 grainProfileRows, u32 grainProfileCols, f32[rows*cols] grainProfile
  u32 paperParamCount (6), f32[6] paperCurve params:
      dMin, gamma, toe, toeWidth, shoulder, shoulderWidth
"""
from __future__ import annotations

import argparse
import datetime as _dt
import hashlib
import json
import math
import struct
from pathlib import Path

SOURCE_REPO = "https://github.com/dhaliwalx/fotufilm-engine"
SOURCE_REVISION = "b0fd4cfda58a5eb53917c954c5d519d798e938ce"
ATTRIBUTION = (
    "Film profile data adapted from Fotufilm (https://fotufilm.com),\n"
    "\u00a9 MUAStudio Inc., CC BY-SA 4.0. Changes: converted to compact binary,\n"
    "reduced to fields used by SilverLab."
)
LICENSE = "CC BY-SA 4.0"

# SilverLab stock id -> Fotufilm profile source file.
# Portra 160 has no matching profile in Fotufilm (pro160ns is Fujifilm PRO 160NS) and is imported separately from Kodak E-4051.
SELECTED = {
    "portra400": "portra400.json",
    "gold200": "gold200.json",
    "trix400": "trix400.json",
    "hp5plus400": "hp5plus400.json",
    "vision500t": "vision500t.json",
    "cinestill800t": "cinestill800t.json",
    "ektachromee100": "ektachromee100.json",
    "superia400": "superia400.json",
    "acros100": "acros100.json",
    # v0.41 / roadmap 1.1: 12 additional Fotufilm profiles (all CC BY-SA 4.0, same source revision).
    "ektar100": "ektar100.json",
    "pro400h": "pro400h.json",
    "velvia50": "velvia50.json",
    "provia100f": "provia100f.json",
    "delta3200": "delta3200.json",
    "ultramax400": "ultramax400.json",
    "kodachrome64": "kodachrome64.json",
    # cinestill400d has no sampled curves in the source (parametric H&D only) -> analytic fallback.
    "vision250d": "vision250d.json",
    "fp4plus125": "fp4plus125.json",
    "tmax100": "tmax100.json",
    "superia200": "superia200.json",
}

MAGIC = b"SLFP"
VERSION = 1
FLAG_MONOCHROME = 1 << 0
FLAG_REVERSAL = 1 << 1


def _sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _finite(x, default=0.0):
    try:
        x = float(x)
    except (TypeError, ValueError):
        return default
    return x if math.isfinite(x) else default


def encode_profile(stock: dict) -> tuple[bytes, dict]:
    curves = []
    for c in stock["curves"]:
        sampled = c.get("sampled")
        if not sampled:
            raise ValueError(f"{stock.get('id')}: curve without sampled data")
        xs = [float(v) for v in sampled["logExposure"]]
        ys = [float(v) for v in sampled["density"]]
        if len(xs) != len(ys) or not (2 <= len(xs) <= 1024):
            raise ValueError(f"{stock.get('id')}: invalid sampled curve length")
        if any(not math.isfinite(v) for v in xs + ys):
            raise ValueError(f"{stock.get('id')}: non-finite sampled curve value")
        if any(b <= a for a, b in zip(xs, xs[1:])):
            raise ValueError(f"{stock.get('id')}: logExposure must be strictly increasing")
        curves.append((xs, ys))
    if len(curves) not in (1, 3):
        raise ValueError(f"{stock.get('id')}: expected 1 or 3 curves, got {len(curves)}")
    # A few Fotufilm stocks store the G curve with 490 samples and R/B with 483 over the
    # identical logExposure domain (ektar100, ultramax400, superia200). SLFP v1 stores a
    # single sampleCount, so resample the shorter curves onto the longest grid (linear in
    # logExposure; the curves are smooth and monotone there).
    if len({len(xs) for xs, _ in curves}) > 1:
        longest = max(range(len(curves)), key=lambda i: len(curves[i][0]))
        grid = curves[longest][0]
        aligned = []
        for xs, ys in curves:
            if len(xs) == len(grid) and xs == grid:
                aligned.append((xs, ys))
                continue
            import bisect
            resampled = []
            for x in grid:
                j = bisect.bisect_left(xs, x)
                if j <= 0:
                    v = ys[0]
                elif j >= len(xs):
                    v = ys[-1]
                else:
                    t = (x - xs[j - 1]) / (xs[j] - xs[j - 1])
                    v = ys[j - 1] + t * (ys[j] - ys[j - 1])
                resampled.append(v)
            aligned.append((grid, resampled))
        curves = aligned
    sample_count = len(curves[0][0])
    if any(len(xs) != sample_count for xs, _ in curves):
        raise ValueError(f"{stock.get('id')}: curves have different sample counts")

    flags = 0
    if stock.get("isMonochrome"):
        flags |= FLAG_MONOCHROME
    if stock.get("isReversal"):
        flags |= FLAG_REVERSAL

    sensitivity = stock.get("sensitivity")
    sens_flat = [0.0] * 9
    if isinstance(sensitivity, list) and len(sensitivity) == 3:
        flat = []
        for row in sensitivity:
            if isinstance(row, list) and len(row) == 3:
                flat.extend(_finite(v) for v in row)
        if len(flat) == 9:
            sens_flat = flat

    spectral = stock.get("spectral") or {}
    dye_peaks = [0.0, 0.0, 0.0]
    dye_rows = spectral.get("imageDyeDensity")
    if isinstance(dye_rows, list) and len(dye_rows) == 3:
        dye_peaks = [
            max((_finite(v) for v in row), default=0.0) if isinstance(row, list) else 0.0
            for row in dye_rows
        ]
    min_density = spectral.get("minimumDensity")
    min_flat = [0.0] * 81
    if isinstance(min_density, list) and len(min_density) == 81:
        min_flat = [_finite(v) for v in min_density]

    halation = stock.get("halationStrength")
    hal_flat = [0.0, 0.0, 0.0]
    if isinstance(halation, list) and len(halation) == 3:
        hal_flat = [_finite(v) for v in halation]

    grain_rows = stock.get("grainDensityProfile") or []
    gp_rows = len(grain_rows) if isinstance(grain_rows, list) else 0
    gp_cols = len(grain_rows[0]) if gp_rows and isinstance(grain_rows[0], list) else 0
    gp_flat = []
    if gp_rows and gp_cols:
        for row in grain_rows:
            if not isinstance(row, list) or len(row) != gp_cols:
                gp_rows, gp_cols, gp_flat = 0, 0, []
                break
            gp_flat.extend(_finite(v) for v in row)

    paper = stock.get("paperCurve") or {}
    paper_params = [
        _finite(paper.get("dMin"), 0.07),
        _finite(paper.get("gamma"), 2.6),
        _finite(paper.get("toe"), -0.52),
        _finite(paper.get("toeWidth"), 0.16),
        _finite(paper.get("shoulder"), 0.42),
        _finite(paper.get("shoulderWidth"), 0.14),
    ]

    out = bytearray()
    out += MAGIC
    out += struct.pack("<IIII", VERSION, flags, len(curves), sample_count)
    for xs, ys in curves:
        out += struct.pack(f"<{sample_count}f", *xs)
        out += struct.pack(f"<{sample_count}f", *ys)
    out += struct.pack("<fff", _finite(stock.get("grainSizeMM")), _finite(stock.get("grainStrength")),
                       _finite(stock.get("paperMidDensity"), 0.744))
    out += struct.pack("<9f", *sens_flat)
    out += struct.pack("<3f", *dye_peaks)
    out += struct.pack("<3f", *hal_flat)
    out += struct.pack("<81f", *min_flat)
    out += struct.pack("<II", gp_rows, gp_cols)
    if gp_flat:
        out += struct.pack(f"<{len(gp_flat)}f", *gp_flat)
    out += struct.pack("<I", len(paper_params))
    out += struct.pack(f"<{len(paper_params)}f", *paper_params)

    meta = {
        "curveCount": len(curves),
        "sampleCounts": [sample_count] * len(curves),
        "monochrome": bool(stock.get("isMonochrome")),
        "reversal": bool(stock.get("isReversal")),
        "grainSizeMm": round(_finite(stock.get("grainSizeMM")), 6),
        "grainStrength": round(_finite(stock.get("grainStrength")), 6),
    }
    return bytes(out), meta


def convert(stocks_dir: Path, out_dir: Path, conversion_date: str | None = None) -> dict:
    out_dir.mkdir(parents=True, exist_ok=True)
    date = conversion_date or _dt.date.today().isoformat()
    files = []
    for profile_id, filename in SELECTED.items():
        src = stocks_dir / filename
        if not src.is_file():
            raise FileNotFoundError(f"Missing Fotufilm source profile: {src}")
        raw_src = src.read_bytes()
        stock = json.loads(raw_src.decode("utf-8"))
        blob, meta = encode_profile(stock)
        if blob[:4] != MAGIC or len(blob) < 20:
            raise RuntimeError("encoder produced invalid blob")
        out_path = out_dir / f"{profile_id}.slfp"
        out_path.write_bytes(blob)
        files.append({
            "id": profile_id,
            "asset": out_path.name,
            "sourceFile": f"Sources/FotufilmCore/Stocks/{filename}",
            "sourceSha256": _sha256(raw_src),
            "sha256": _sha256(blob),
            "bytes": len(blob),
            **meta,
            "conversionDate": date,
        })
    files.sort(key=lambda f: f["id"])
    manifest = {
        "formatVersion": VERSION,
        "format": "SLFP v1 little-endian",
        "generated": date,
        "source": {"repository": SOURCE_REPO, "revision": SOURCE_REVISION},
        "license": LICENSE,
        "attribution": ATTRIBUTION,
        "notes": [
            "Sampled curves are log10 exposure relative to mid-grey (x=0 at 18% grey) vs diffuse density.",
            "Slopes are not stored; the runtime derives C1 Hermite tangents identically to Fotufilm.",
            "paperCurve is parametric in Fotufilm and is stored as six parameters, not as samples.",
        ],
        "files": files,
    }
    # Retain the independent Status M record on Fotufilm regeneration.
    if (out_dir / "portra160.slfp").exists():
        old = json.loads((out_dir / "manifest.json").read_text())
        record = next(f for f in old["files"] if f["id"] == "portra160")
        if record["sha256"] != hashlib.sha256((out_dir / "portra160.slfp").read_bytes()).hexdigest():
            raise ValueError("Regenerate the Portra 160 profile with tools/p2/portra160.py")
        files.append(record)
        manifest["notes"].extend(n for n in old["notes"] if n.startswith("Portra 160"))
    (out_dir / "manifest.json").write_text(json.dumps(manifest, indent=2, ensure_ascii=False) + "\n",
                                               encoding="utf-8")
    return manifest


def main() -> None:
    here = Path(__file__).resolve().parent
    default_out = here.parent / "app" / "src" / "main" / "assets" / "filmprofiles"
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--stocks", type=Path, default=Path("/tmp/fotufilm-engine/Sources/FotufilmCore/Stocks"))
    ap.add_argument("--out", type=Path, default=default_out)
    ap.add_argument("--date", default=None)
    args = ap.parse_args()
    manifest = convert(args.stocks, args.out, args.date)
    print(f"Converted {len(manifest['files'])} profiles -> {args.out}")
    for entry in manifest["files"]:
        print(f"  {entry['id']:<15} {entry['bytes']:>6} B  curves={entry['curveCount']} "
              f"samples={entry['sampleCounts'][0]}  mono={entry['monochrome']} rev={entry['reversal']}")


if __name__ == "__main__":
    main()
