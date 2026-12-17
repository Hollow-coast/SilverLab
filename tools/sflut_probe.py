#!/usr/bin/env python3
"""Probe / convert Pocket Spektra .sflut (SFL2) LUT files for SilverLab v3.4.

SFL2 layout (little-endian), confirmed against 259 files in the experimental APK:
  0..3    magic "SFL2"
  4..7    uint32 N (cube edge; 41 or 45 for the families used here)
  8..11   uint32 inMode (0 = log shaper, 1 = per-channel linear input range)
  12..23  float32[3] inLo   (mode 1; in mode 0 these are shaper parameters)
  24..35  float32[3] inHi
  36..47  float32[3] outLo
  48..59  float32[3] outHi
  60..    N*N*N*3 uint16 little-endian (normalized 0..65535, NOT IEEE half),
          x fastest, then y, then z
Output value = outLo[c] + t * (outHi[c] - outLo[c]), t = raw / 65535.

SilverLab's compact runtime format .sllut ("SLL1" v1) keeps only the fields needed by the
renderer: mode, N, inLo, inHi, outLo, outHi, shA, shB and the raw uint16 cube.

The script can also export a selected LUT as .cube for visual inspection (input normalized to
0..1 over [inLo, inHi] per channel).

filmcurves.bin ("SFC1") is only probed/described; it is NOT converted for runtime use.
"""
from __future__ import annotations

import argparse
import datetime as _dt
import hashlib
import json
import math
import struct
from pathlib import Path

ATTRIBUTION = (
    "Derived from spektrafilm by Andrea Volpato\n"
    "https://github.com/andreavolpato/spektrafilm\n"
    "Licensed CC BY-SA 4.0\n"
    "Modified by SilverLab (v3.4)."
)
LICENSE = "CC BY-SA 4.0"
SFL2_MAGIC = b"SFL2"
SLL1_MAGIC = b"SLL1"
SLL1_VERSION = 1
SLL1_HEADER = 72

# The 3 LUT pairs integrated into SilverLab v3.4 (stock-matched C1 + paper C2).
# Other 257 LUTs (A_*, B_*, remaining C1/C2, SCAN_*) are intentionally not bundled.
SELECTED_PAPERS = {
    "kodak_endura_premier": {
        "c1": "C1_kodak_portra_400__kodak_endura_premier.sflut",
        "c2": "C2_kodak_endura_premier.sflut",
    },
    "kodak_2383": {
        "c1": "C1_kodak_vision3_500t__kodak_2383.sflut",
        "c2": "C2_kodak_2383.sflut",
    },
    "kodak_portra_endura": {
        "c1": "C1_kodak_gold_200__kodak_portra_endura.sflut",
        "c2": "C2_kodak_portra_endura.sflut",
    },
    # v0.41 / roadmap 1.1: three additional paper families (all CC BY-SA 4.0, same APK).
    "fujifilm_crystal_archive_typeii": {
        "c1": "C1_kodak_portra_400__fujifilm_crystal_archive_typeii.sflut",
        "c2": "C2_fujifilm_crystal_archive_typeii.sflut",
    },
    "kodak_supra_endura": {
        "c1": "C1_kodak_portra_800__kodak_supra_endura.sflut",
        "c2": "C2_kodak_supra_endura.sflut",
    },
    "kodak_ultra_endura": {
        "c1": "C1_kodak_ektar_100__kodak_ultra_endura.sflut",
        "c2": "C2_kodak_ultra_endura.sflut",
    },
}


def _sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def parse_sfl2(blob: bytes) -> dict:
    if len(blob) < 60 or blob[:4] != SFL2_MAGIC:
        raise ValueError("Not an SFL2 LUT (magic/size mismatch)")
    n = struct.unpack_from("<I", blob, 4)[0]
    mode = struct.unpack_from("<I", blob, 8)[0]
    if n < 2 or n > 256:
        raise ValueError(f"Unsupported SFL2 cube size N={n}")
    expected = 60 + n * n * n * 3 * 2
    if len(blob) != expected:
        raise ValueError(f"SFL2 size mismatch: got {len(blob)}, expected {expected} (N={n})")
    if mode not in (0, 1):
        raise ValueError(f"Unsupported SFL2 input mode {mode}")

    if mode == 0:
        # Log shaper: header[0..2] = (shA, shB, unused); shaper limits are applied in shape().
        sh_a, sh_b = struct.unpack_from("<2f", blob, 12)
        in_lo = [0.0, 0.0, 0.0]
        in_hi = [0.0, 0.0, 0.0]
    else:
        sh_a = sh_b = 0.0
        in_lo = list(struct.unpack_from("<3f", blob, 12))
        in_hi = list(struct.unpack_from("<3f", blob, 24))
    out_lo = list(struct.unpack_from("<3f", blob, 36))
    out_hi = list(struct.unpack_from("<3f", blob, 48))
    return {
        "n": n, "mode": mode, "shA": sh_a, "shB": sh_b,
        "inLo": in_lo, "inHi": in_hi, "outLo": out_lo, "outHi": out_hi,
        "cubeOffset": 60, "size": len(blob),
    }


def sll1_encode(blob: bytes) -> bytes:
    info = parse_sfl2(blob)
    header = bytearray()
    header += SLL1_MAGIC
    header += struct.pack("<III", SLL1_VERSION, info["mode"], info["n"])
    header += struct.pack("<3f", *info["inLo"])
    header += struct.pack("<3f", *info["inHi"])
    header += struct.pack("<3f", *info["outLo"])
    header += struct.pack("<3f", *info["outHi"])
    header += struct.pack("<2f", info["shA"], info["shB"])
    assert len(header) == SLL1_HEADER
    return bytes(header) + blob[60:]


def parse_sll1(blob: bytes) -> dict:
    if len(blob) < SLL1_HEADER or blob[:4] != SLL1_MAGIC:
        raise ValueError("Not an SLL1 LUT")
    version, mode, n = struct.unpack_from("<III", blob, 4)
    if version != SLL1_VERSION:
        raise ValueError(f"Unsupported SLL1 version {version}")
    expected = SLL1_HEADER + n * n * n * 3 * 2
    if len(blob) != expected:
        raise ValueError("SLL1 size mismatch")
    out = {
        "version": version, "mode": mode, "n": n,
        "inLo": list(struct.unpack_from("<3f", blob, 16)),
        "inHi": list(struct.unpack_from("<3f", blob, 28)),
        "outLo": list(struct.unpack_from("<3f", blob, 40)),
        "outHi": list(struct.unpack_from("<3f", blob, 52)),
        "shA": struct.unpack_from("<f", blob, 64)[0],
        "shB": struct.unpack_from("<f", blob, 68)[0],
        "cubeOffset": SLL1_HEADER, "size": len(blob),
    }
    return out


def _shape(info: dict, x: float, channel: int) -> float:
    if info["mode"] == 1:
        lo, hi = info["inLo"][channel], info["inHi"][channel]
        return min(1.0, max(0.0, (x - lo) / max(hi - lo, 1e-9)))
    # mode 0: log shaper (kept for probing only; no mode-0 LUT is bundled in v3.4)
    sh_a, sh_b = info["shA"], info["shB"]
    max_shaped = 2.0 ** (sh_a - sh_b) - 2.0 ** (-sh_b)
    x = min(max(x, 0.0), max_shaped)
    if sh_a < 0:
        return 0.0
    v = (math.log2(x + 2.0 ** (-sh_b)) + sh_b) / sh_a
    return min(1.0, max(0.0, v))


def decode_cube(blob: bytes, codec: str = "sfl2") -> dict:
    info = parse_sfl2(blob) if codec == "sfl2" else parse_sll1(blob)
    n = info["n"]
    raw = struct.unpack_from(f"<{n * n * n * 3}H", blob, 60 if codec == "sfl2" else SLL1_HEADER)
    return {**info, "raw": raw}


def sample_lut(blob: bytes, x: float, y: float, z: float, codec: str = "sfl2") -> tuple[float, float, float]:
    """Trilinear sample (x fastest layout) matching SfLut.sample semantics for mode 1."""
    lut = decode_cube(blob, codec)
    info, n, raw = lut, lut["n"], lut["raw"]
    if info["mode"] != 1:
        raise NotImplementedError("Only linear-range (mode 1) LUTs are sampled by this helper")
    s = [_shape(info, x, 0), _shape(info, y, 1), _shape(info, z, 2)]
    f = [v * (n - 1) for v in s]
    i = [min(n - 2, int(v)) for v in f]
    t = [f[c] - i[c] for c in range(3)]

    def at(ix, iy, iz, c):
        idx = ((ix + n * iy) + n * n * iz) * 3 + c
        return info["outLo"][c] + raw[idx] * (info["outHi"][c] - info["outLo"][c]) / 65535.0

    out = []
    for c in range(3):
        v = 0.0
        for dz in (0, 1):
            for dy in (0, 1):
                for dx in (0, 1):
                    w = ((t[0] if dx else 1 - t[0]) * (t[1] if dy else 1 - t[1]) *
                         (t[2] if dz else 1 - t[2]))
                    v += w * at(i[0] + dx, i[1] + dy, i[2] + dz, c)
        out.append(v)
    return out[0], out[1], out[2]


def decode_cube_arrays(blob: bytes, codec: str = "sfl2") -> tuple[list, int]:
    """Return (decoded RGB values in cube order x-fastest, N)."""
    lut = decode_cube(blob, codec)
    n, raw = lut["n"], lut["raw"]
    lo, hi = lut["outLo"], lut["outHi"]
    vals = [0.0] * (n * n * n * 3)
    scale = [1.0 / 65535.0 * (hi[c] - lo[c]) for c in range(3)]
    j = 0
    for k in range(n * n * n):
        vals[j] = lo[0] + raw[j] * scale[0]
        vals[j + 1] = lo[1] + raw[j + 1] * scale[1]
        vals[j + 2] = lo[2] + raw[j + 2] * scale[2]
        j += 3
    return vals, n


def export_cube(blob: bytes, path: Path, codec: str = "sfl2", title: str = "SilverLab") -> None:
    """Export a linear-range LUT as a .cube with inputs normalized to [0, 1]."""
    lut = decode_cube(blob, codec)
    if lut["mode"] != 1:
        raise NotImplementedError("Only linear-range (mode 1) LUTs can be exported to .cube")
    vals, n = decode_cube_arrays(blob, codec)
    lines = [f'TITLE "{title}"', f"LUT_3D_SIZE {n}", "DOMAIN_MIN 0.0 0.0 0.0", "DOMAIN_MAX 1.0 1.0 1.0"]
    j = 0
    for k in range(n):
        for iy in range(n):
            for ix in range(n):
                lines.append(f"{vals[j]:.6f} {vals[j+1]:.6f} {vals[j+2]:.6f}")
                j += 3
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")


def describe_sfc1(blob: bytes) -> dict:
    if len(blob) < 12 or blob[:4] != b"SFC1":
        return {"valid": False, "reason": "magic mismatch"}
    curve_count, samples = struct.unpack_from("<II", blob, 4)
    body = len(blob) - 12
    per_table = samples * 2 * 4  # 256 x-knots + 256 response values, float32
    tables = body // per_table if per_table else 0
    first_x = list(struct.unpack_from("<256f", blob, 12)) if len(blob) >= 12 + 1024 else []
    first_y = list(struct.unpack_from("<256f", blob, 12 + 1024)) if len(blob) >= 12 + 2048 else []
    return {
        "valid": True,
        "magic": "SFC1",
        "headerCurveCount": curve_count,
        "headerSampleCount": samples,
        "bytes": len(blob),
        "bytesPerTable": per_table,
        "wholeTables": tables,
        "trailingBytes": body - tables * per_table,
        "firstX": [round(first_x[0], 4), round(first_x[-1], 4)] if first_x else [],
        "firstY": [round(min(first_y), 4), round(max(first_y), 4)] if first_y else [],
        "note": "Header curveCount=22, sampleCount=256; body parses as 66 float32 tables "
                "(22 stocks x 3 channels, 256 x-knots -3..+4 + 256 responses) plus 260 trailing "
                "bytes of unconfirmed metadata. Not integrated at runtime.",
    }


def convert_selected(apk_path: Path, out_dir: Path, conversion_date: str | None = None,
                     zip_blobs: dict[str, bytes] | None = None) -> dict:
    out_dir.mkdir(parents=True, exist_ok=True)
    date = conversion_date or _dt.date.today().isoformat()
    if zip_blobs is None:
        import zipfile
        with zipfile.ZipFile(apk_path) as z:
            names = {n.rsplit("/", 1)[-1]: n for n in z.namelist() if n.startswith("assets/luts/")}
            zip_blobs = {k: z.read(v) for k, v in names.items()}

    files = []
    papers = {}
    for paper_id, spec in SELECTED_PAPERS.items():
        entry = {"paperId": paper_id, "files": {}}
        for role in ("c1", "c2"):
            name = spec[role]
            if name not in zip_blobs:
                raise FileNotFoundError(f"Missing SFL2 asset in APK: {name}")
            src = zip_blobs[name]
            info = parse_sfl2(src)
            if info["mode"] != 1:
                raise ValueError(f"{name}: expected linear-range mode 1, got mode {info['mode']}")
            sll = sll1_encode(src)
            # round-trip self check
            assert parse_sll1(sll)["size"] == len(sll)
            out_name = f"{paper_id}_{role}.sllut"
            (out_dir / out_name).write_bytes(sll)
            rec = {
                "paperId": paper_id, "role": role, "asset": out_name, "sourceFile": name,
                "sourceSha256": _sha256(src), "sha256": _sha256(sll), "bytes": len(sll),
                "n": info["n"], "mode": info["mode"], "inLo": info["inLo"], "inHi": info["inHi"],
                "outLo": info["outLo"], "outHi": info["outHi"],
            }
            files.append(rec)
            entry["files"][role] = out_name
        papers[paper_id] = entry

    fc = zip_blobs.get("filmcurves.bin")
    manifest = {
        "formatVersion": 1,
        "format": "SLL1 v1 little-endian",
        "generated": date,
        "source": {
            "package": "ps.app (The Pocket Spektra, experimental 4 APK)",
            "assetRoot": "assets/luts/",
            "totalLutsInSource": len([k for k in zip_blobs if k.endswith(".sflut")]),
            "selectedPairs": len(SELECTED_PAPERS),
        },
        "license": LICENSE,
        "attribution": ATTRIBUTION,
        "notes": [
            "C1_<stock>__<paper> maps 0..~2.5 film density above base to paper log exposure.",
            "C2_<paper> maps paper log exposure (-3.2..+2.2) to linear print RGB reflectance.",
            "Variants __arctic / __hanatos2026 / __mallett are spectral reconstruction variants, "
            "not laboratory scanner calibrations, and are not bundled.",
            "A_*, B_* and SCAN_* LUT families are not bundled; see report for rationale.",
            "LUT data is not a calibration to a real lab scanner and carries no such claim.",
        ],
        "filmcurvesBin": describe_sfc1(fc) if fc else None,
        "files": files,
        "papers": papers,
    }
    (out_dir / "manifest.json").write_text(json.dumps(manifest, indent=2, ensure_ascii=False) + "\n",
                                               encoding="utf-8")
    return manifest


def main() -> None:
    here = Path(__file__).resolve().parent
    default_out = here.parent / "app" / "src" / "main" / "assets" / "paperluts"
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)

    p_probe = sub.add_parser("probe", help="probe an .sflut/.sllut file or the APK")
    p_probe.add_argument("path", type=Path)
    p_probe.add_argument("--name", default=None, help="entry name inside APK (assets/luts/...)")

    p_cube = sub.add_parser("cube", help="export an .sflut/.sllut file to .cube")
    p_cube.add_argument("input", type=Path)
    p_cube.add_argument("output", type=Path)

    p_conv = sub.add_parser("convert", help="convert selected LUT pairs from the APK")
    p_conv.add_argument("--apk", type=Path, default=Path("/tmp/pocketspektra-exp4.apk"))
    p_conv.add_argument("--out", type=Path, default=default_out)
    p_conv.add_argument("--date", default=None)
    p_conv.add_argument("--filmcurves", type=Path, default=None, help="describe filmcurves.bin and exit")

    args = ap.parse_args()
    if args.cmd == "probe":
        if args.path.suffix == ".apk":
            import zipfile
            with zipfile.ZipFile(args.path) as z:
                if args.name:
                    blob = z.read(args.name if args.name in z.namelist() else "assets/luts/" + args.name)
                    print(json.dumps(parse_sfl2(blob), indent=2))
                else:
                    names = [n for n in z.namelist() if n.startswith("assets/luts/")]
                    luts = [n for n in names if n.endswith(".sflut")]
                    print(f"APK {args.path}: {len(names)} entries under assets/luts/, {len(luts)} .sflut")
                    bad = []
                    for n in luts:
                        try:
                            parse_sfl2(z.read(n))
                        except Exception as e:  # noqa: BLE001
                            bad.append((n, str(e)))
                    print(f"valid SFL2: {len(luts) - len(bad)}, invalid: {len(bad)}")
                    for b in bad[:10]:
                        print("  BAD", b)
                    if "assets/luts/filmcurves.bin" in z.namelist():
                        print(json.dumps(describe_sfc1(z.read("assets/luts/filmcurves.bin")), indent=2))
        else:
            blob = args.path.read_bytes()
            if blob[:4] == SLL1_MAGIC:
                print(json.dumps(parse_sll1(blob), indent=2))
            elif blob[:4] == b"SFC1":
                print(json.dumps(describe_sfc1(blob), indent=2))
            else:
                print(json.dumps(parse_sfl2(blob), indent=2))
    elif args.cmd == "cube":
        blob = args.input.read_bytes()
        export_cube(blob, args.output, "sfl2" if blob[:4] == SFL2_MAGIC else "sll1")
        print(f"Wrote {args.output}")
    elif args.cmd == "convert":
        if args.filmcurves:
            print(json.dumps(describe_sfc1(args.filmcurves.read_bytes()), indent=2))
            return
        manifest = convert_selected(args.apk, args.out, args.date)
        print(f"Converted {manifest['source']['selectedPairs']} paper LUT pairs -> {args.out}")
        for f in manifest["files"]:
            print(f"  {f['asset']:<52} {f['bytes']:>7} B  N={f['n']}  mode={f['mode']}")
        print(json.dumps(manifest["filmcurvesBin"], indent=2))


if __name__ == "__main__":
    main()
