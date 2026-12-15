#!/usr/bin/env python3
"""
Import physically-based _sl (MIT, Spectral Film LUT by Jan Lohse) and _sk (CC BY-SA 4.0,
spektrafilm by Andrea Volpato) LUTs from Hugging Face Norton0924/OpenSourceLuts.

Strictly excludes _rt (RawTherapee made-by-eye looks).
Verifies source SHA-256 against manifest.json, decodes LUT1 (magic 'LUT1' + uint32 LE size +
RGB uint16 LE, red-fastest, sRGB in/out), and writes SilverLab SL_LUT3D binary + manifest.json.
"""

import argparse
import hashlib
import json
import os
import struct
import subprocess
import sys
from datetime import datetime, timezone

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from cube_to_silverlab_lut import sanity_check_lut, write_sl_lut3d

HF_BASE = "https://huggingface.co/Norton0924/OpenSourceLuts/resolve/main/"
HF_BASE_ALT = "https://huggingface.co/datasets/Norton0924/OpenSourceLuts/resolve/main/"


def parse_lut1_bytes(data: bytes):
    if len(data) < 8 or data[:4] != b"LUT1":
        raise ValueError(f"Invalid LUT1 header: {data[:4]!r}")
    size = struct.unpack_from("<I", data, 4)[0]
    expected = 8 + (size ** 3) * 3 * 2
    if len(data) != expected:
        raise ValueError(f"LUT1 size mismatch: got {len(data)}, expected {expected} (N={size})")

    count = size ** 3
    raw = struct.unpack_from(f"<{count * 3}H", data, 8)
    values = []
    for i in range(0, count * 3, 3):
        values.append((raw[i] / 65535.0, raw[i + 1] / 65535.0, raw[i + 2] / 65535.0))
    return size, values


def fetch_url(rel_path: str, cache_dir: str) -> bytes:
    local = os.path.join(cache_dir, rel_path)
    if os.path.isfile(local):
        with open(local, "rb") as f:
            return f.read()
    os.makedirs(os.path.dirname(local), exist_ok=True)
    for base in (HF_BASE, HF_BASE_ALT):
        url = base + rel_path.lstrip("/")
        res = subprocess.run(["curl", "-fsSL", url, "-o", local], capture_output=True)
        if res.returncode == 0 and os.path.isfile(local) and os.path.getsize(local) > 8:
            with open(local, "rb") as f:
                return f.read()
    raise RuntimeError(f"Failed to download {rel_path} from Hugging Face")


def main():
    ap = argparse.ArgumentParser(description="Import _sl (MIT) and _sk (CC BY-SA) from OpenSourceLuts")
    ap.add_argument("--manifest", required=True, help="Path to OpenSourceLuts manifest.json")
    ap.add_argument("--cache-dir", required=True, help="Local cache dir for downloaded .lut16 files")
    ap.add_argument("--out-dir", required=True, help="Output directory (e.g. app/src/main/assets/outputluts)")
    ap.add_argument("--codes", nargs="*", help="Optional subset of LUT codes to import (must end in _sl or _sk)")
    args = ap.parse_args()

    with open(args.manifest, "r", encoding="utf-8") as f:
        manifest_data = json.load(f)

    entries = manifest_data.get("looks") or manifest_data.get("luts") or []
    files_by_path = {
        fi["path"]: fi for fi in manifest_data.get("files", []) if "path" in fi
    }
    os.makedirs(args.out_dir, exist_ok=True)

    selected_codes = set(args.codes) if args.codes else None
    out_entries = []

    for item in entries:
        code = str(item.get("lut") or item.get("code") or "").strip()
        # STRICT POLICY: Only _sl (MIT) and _sk (CC BY-SA 4.0); NEVER _rt!
        if not (code.endswith("_sl") or code.endswith("_sk")):
            continue
        if selected_codes is not None and code not in selected_codes:
            continue

        rel_path = item.get("path") or item.get("file")
        if not rel_path:
            continue

        raw_bytes = fetch_url(rel_path, args.cache_dir)
        actual_sha = hashlib.sha256(raw_bytes).hexdigest()
        file_meta = files_by_path.get(rel_path, {})
        expected_sha = item.get("sha256") or file_meta.get("sha256")
        if expected_sha and actual_sha.lower() != expected_sha.lower():
            raise ValueError(f"SHA-256 mismatch for {code}: {actual_sha} != {expected_sha}")

        size, values = parse_lut1_bytes(raw_bytes)
        checks = sanity_check_lut(size, values, red_fastest=True)

        out_name = f"{code}.sl3d"
        out_path = os.path.join(args.out_dir, out_name)
        out_sha = write_sl_lut3d(
            out_path,
            size=size,
            values=values,
            input_cs="sRGB",
            output_cs="sRGB",
            use_uint16=True,
            linear_input=False,
            red_fastest=True,
        )

        is_mit = code.endswith("_sl")
        license_str = "MIT" if is_mit else "CC BY-SA 4.0"
        attribution = (
            "Generated with Spectral Film LUT by Jan Lohse (https://github.com/JanLohse/spectral_film_lut), MIT License"
            if is_mit
            else "Derived from spektrafilm by Andrea Volpato (https://github.com/andreavolpato/spektrafilm), CC BY-SA 4.0, Modified by NicePhoto & SilverLab (v3.5)"
        )

        out_entries.append({
            "id": code,
            "file": out_name,
            "size": size,
            "inputColorSpace": "sRGB",
            "outputColorSpace": "sRGB",
            "redFastest": True,
            "sourceId": "spectral_film_lut" if is_mit else "spektrafilm_osl",
            "sourceName": "Jan Lohse (Spectral Film LUT)" if is_mit else "Andrea Volpato (spektrafilm)",
            "license": license_str,
            "attribution": attribution,
            "referenceFilm": item.get("reference") or item.get("sourceTitle") or code,
            "sourceTitle": item.get("sourceTitle") or item.get("reference") or code,
            "category": item.get("category", ""),
            "process": item.get("kind") or item.get("process") or "",
            "iso": item.get("iso"),
            "printPaper": item.get("print") or item.get("print_paper") or "",
            "sourceSha256": actual_sha,
            "outputSha256": out_sha,
            "sanity": checks,
        })
        print(f"Imported {code} [{license_str}] ({size}^3) -> {out_name}")

    manifest_out = {
        "format": "SL_LUT3D",
        "version": 1,
        "generatedAt": datetime.now(timezone.utc).isoformat(),
        "note": "Only _sl (MIT) and _sk (CC BY-SA 4.0) physically-based LUTs imported; _rt excluded.",
        "luts": out_entries,
    }
    with open(os.path.join(args.out_dir, "manifest.json"), "w", encoding="utf-8") as mf:
        json.dump(manifest_out, mf, indent=2)
    print(f"Wrote {len(out_entries)} LUTs to {args.out_dir}/manifest.json")


if __name__ == "__main__":
    main()
