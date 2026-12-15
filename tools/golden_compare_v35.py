#!/usr/bin/env python3
"""
SilverLab v3.5 Golden Comparison (Phase 6):
Compares bundled SL_LUT3D (_sl MIT Jan Lohse vs _sk CC BY-SA spektrafilm) and
7-EV SLLT0001 latent tables on a 9-step neutral grey ramp + 12 ColorChecker-like
sRGB patches, reporting CIE L* white point, RMS RGB difference, and mean/max CIE Delta-E (Lab).
"""
import math
import os
import struct
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT_DIR = os.path.join(ROOT, "app/src/main/assets/outputluts")
LAT_DIR = os.path.join(ROOT, "app/src/main/assets/latentprofiles")


def load_sl3d(path):
    with open(path, "rb") as f:
        data = f.read()
    assert data[:8] == b"SL_LUT3D"
    ver, size, flags, cs_in, cs_out = struct.unpack_from("<IIIII", data, 8)
    count = size ** 3
    if flags & 1:
        vals = struct.unpack_from(f"<{count * 3}H", data, 28)
        floats = [v / 65535.0 for v in vals]
    else:
        floats = list(struct.unpack_from(f"<{count * 3}f", data, 28))
    return size, floats


def load_sllt_stop(path, stop_idx=4):
    with open(path, "rb") as f:
        data = f.read()
    assert data[:8] == b"SLLT0001"
    ver, lut_size, num_stops, flags, grain_grid = struct.unpack_from("<IIIII", data, 8)
    offset = 28 + num_stops * 4
    per_table = (lut_size ** 3) * 3
    vals = struct.unpack_from(f"<{per_table}H", data, offset + stop_idx * per_table * 2)
    floats = [v / 65535.0 for v in vals]
    return lut_size, floats


def sample_tet(size, floats, r, g, b):
    n1 = size - 1
    pr, pg, pb = max(0.0, min(1.0, r)) * n1, max(0.0, min(1.0, g)) * n1, max(0.0, min(1.0, b)) * n1
    r0, g0, b0 = min(int(pr), n1), min(int(pg), n1), min(int(pb), n1)
    r1, g1, b1 = min(r0 + 1, n1), min(g0 + 1, n1), min(b0 + 1, n1)
    fr, fg, fb = pr - r0, pg - g0, pb - b0

    def at(ir, ig, ib):
        i = ((ib * size + ig) * size + ir) * 3
        return floats[i], floats[i + 1], floats[i + 2]

    c000, c111 = at(r0, g0, b0), at(r1, g1, b1)
    if fr >= fg:
        if fg >= fb:
            cA, cB, w0, wA, wB, w1 = at(r1, g0, b0), at(r1, g1, b0), 1 - fr, fr - fg, fg - fb, fb
        elif fr >= fb:
            cA, cB, w0, wA, wB, w1 = at(r1, g0, b0), at(r1, g0, b1), 1 - fr, fr - fb, fb - fg, fg
        else:
            cA, cB, w0, wA, wB, w1 = at(r0, g0, b1), at(r1, g0, b1), 1 - fb, fb - fr, fr - fg, fg
    else:
        if fb > fg:
            cA, cB, w0, wA, wB, w1 = at(r0, g0, b1), at(r0, g1, b1), 1 - fb, fb - fg, fg - fr, fr
        elif fb > fr:
            cA, cB, w0, wA, wB, w1 = at(r0, g1, b0), at(r0, g1, b1), 1 - fg, fg - fb, fb - fr, fr
        else:
            cA, cB, w0, wA, wB, w1 = at(r0, g1, b0), at(r1, g1, b0), 1 - fg, fg - fr, fr - fb, fb
    return (
        w0 * c000[0] + wA * cA[0] + wB * cB[0] + w1 * c111[0],
        w0 * c000[1] + wA * cA[1] + wB * cB[1] + w1 * c111[1],
        w0 * c000[2] + wA * cA[2] + wB * cB[2] + w1 * c111[2],
    )


def srgb_to_lab(rgb):
    def lin(c):
        c = max(0.0, min(1.0, c))
        return c / 12.92 if c <= 0.04045 else ((c + 0.055) / 1.055) ** 2.4
    r, g, b = lin(rgb[0]), lin(rgb[1]), lin(rgb[2])
    x = (0.4124564 * r + 0.3575761 * g + 0.1804375 * b) / 0.95047
    y = (0.2126729 * r + 0.7151522 * g + 0.0721750 * b) / 1.00000
    z = (0.0193339 * r + 0.1191920 * g + 0.9503041 * b) / 1.08883
    def f(t):
        return t ** (1 / 3) if t > 0.008856 else 7.787 * t + 16 / 116
    fx, fy, fz = f(x), f(y), f(z)
    return 116 * fy - 16, 500 * (fx - fy), 200 * (fy - fz)


def delta_e76(rgb1, rgb2):
    l1, a1, b1 = srgb_to_lab(rgb1)
    l2, a2, b2 = srgb_to_lab(rgb2)
    return math.sqrt((l1 - l2) ** 2 + (a1 - a2) ** 2 + (b1 - b2) ** 2)


PATCHES = [
    ("Dark Skin", (0.45, 0.32, 0.27)),
    ("Light Skin", (0.76, 0.59, 0.51)),
    ("Blue Sky", (0.38, 0.48, 0.62)),
    ("Foliage", (0.34, 0.42, 0.26)),
    ("Blue Flower", (0.52, 0.50, 0.69)),
    ("Bluish Green", (0.40, 0.74, 0.67)),
    ("Orange", (0.84, 0.49, 0.17)),
    ("Purplish Blue", (0.31, 0.36, 0.65)),
    ("Moderate Red", (0.76, 0.35, 0.39)),
    ("Yellow", (0.91, 0.78, 0.12)),
    ("Magenta", (0.73, 0.34, 0.58)),
    ("Cyan", (0.03, 0.52, 0.65)),
]
GREY_RAMP = [(f"Grey {int(v*100)}%", (v, v, v)) for v in [0.0, 0.125, 0.25, 0.375, 0.5, 0.625, 0.75, 0.875, 1.0]]
ALL_PROBES = GREY_RAMP + PATCHES


def compare_pair(name_a, lut_a, name_b, lut_b):
    des, rms_sum = [], 0.0
    for _, rgb in ALL_PROBES:
        oa = sample_tet(lut_a[0], lut_a[1], *rgb)
        ob = sample_tet(lut_b[0], lut_b[1], *rgb)
        des.append(delta_e76(oa, ob))
        rms_sum += sum((oa[i] - ob[i]) ** 2 for i in range(3)) / 3.0
    rms = math.sqrt(rms_sum / len(ALL_PROBES))
    wa = srgb_to_lab(sample_tet(lut_a[0], lut_a[1], 1.0, 1.0, 1.0))[0]
    wb = srgb_to_lab(sample_tet(lut_b[0], lut_b[1], 1.0, 1.0, 1.0))[0]
    print(f"{name_a:22s} vs {name_b:22s} | mean dE={sum(des)/len(des):5.2f} | max dE={max(des):5.2f} | RMS={rms:.4f} | White L*: {wa:5.1f} vs {wb:5.1f}")


def main():
    print("=== SilverLab v3.5 Golden Comparison (9-step Grey + 12 ColorChecker sRGB patches) ===")
    pairs = [
        ("Portra400 _sl (MIT)", load_sl3d(os.path.join(OUT_DIR, "olut_P09_sl.sl3d")),
         "Portra400 _sk (CC)", load_sl3d(os.path.join(OUT_DIR, "olut_P09_sk.sl3d"))),
        ("Portra400 _sk (CC)", load_sl3d(os.path.join(OUT_DIR, "olut_P09_sk.sl3d")),
         "Latent portrait400 0EV", load_sllt_stop(os.path.join(LAT_DIR, "film_profile_latent_portrait400.bin"), 4)),
        ("Portra160 _sl (MIT)", load_sl3d(os.path.join(OUT_DIR, "olut_P06_sl.sl3d")),
         "Portra160 _sk (CC)", load_sl3d(os.path.join(OUT_DIR, "olut_P06_sk.sl3d"))),
        ("Portra160 _sk (CC)", load_sl3d(os.path.join(OUT_DIR, "olut_P06_sk.sl3d")),
         "Latent portrait160 0EV", load_sllt_stop(os.path.join(LAT_DIR, "film_profile_latent_portrait160.bin"), 4)),
        ("Vision500T _sl (MIT)", load_sl3d(os.path.join(OUT_DIR, "olut_C13_sl.sl3d")),
         "Vision500T _sk (CC)", load_sl3d(os.path.join(OUT_DIR, "olut_C13_sk.sl3d"))),
        ("Vision500T _sk (CC)", load_sl3d(os.path.join(OUT_DIR, "olut_C13_sk.sl3d")),
         "Latent cinema800t 0EV", load_sllt_stop(os.path.join(LAT_DIR, "film_profile_latent_cinema800t.bin"), 4)),
        ("Superia400 _sl (MIT)", load_sl3d(os.path.join(OUT_DIR, "olut_D12_sl.sl3d")),
         "Superia400 _sk (CC)", load_sl3d(os.path.join(OUT_DIR, "olut_D12_sk.sl3d"))),
    ]
    for a, la, b, lb in pairs:
        compare_pair(a, la, b, lb)

    print("\n--- White-point L* across all 11 Output LUTs ---")
    for fn in sorted(os.listdir(OUT_DIR)):
        if fn.endswith(".sl3d"):
            sz, fl = load_sl3d(os.path.join(OUT_DIR, fn))
            w = sample_tet(sz, fl, 1.0, 1.0, 1.0)
            lstar = srgb_to_lab(w)[0]
            print(f"  {fn:20s}: RGB(1,1,1) -> ({w[0]:.3f}, {w[1]:.3f}, {w[2]:.3f})  L*={lstar:.1f}")


if __name__ == "__main__":
    main()
