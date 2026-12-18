"""Synthetic SLD1 ROI fixtures and high-precision reference, never a film calibration."""
import argparse
from decimal import Decimal, localcontext
import hashlib
import json
from pathlib import Path
import struct
import zlib

from negative_wire import HEAD, MAX_PIXELS, REF, decode

SIDE = 64


def packet(width, height, code, minutes=750, ev=0):
    if not (1 <= width <= 4096 and 1 <= height <= 4096 and width * height <= MAX_PIXELS):
        raise ValueError("unsupported dimensions")
    data = bytearray(2 * width * height)
    for y in range(height):
        for x in range(width):
            struct.pack_into("<H", data, 2 * (y * width + x), code(x, y))
    header = HEAD.pack(b"SLD1", 1, 3, width, height, minutes, 2000, ev, len(data), REF)
    return header + struct.pack("<I", zlib.crc32(data, zlib.crc32(header))) + data


def assess(contents):
    w, h, _, _, data = decode(contents)
    if w < SIDE or h < SIDE:
        return {"status": "too_small", "width": w, "height": h}
    x0, y0 = (w - SIDE) // 2, (h - SIDE) // 2
    sampled = b"".join(data[2*(y*w+x0):2*(y*w+x0+SIDE)] for y in range(y0, y0+SIDE))
    codes = [q for (q,) in struct.iter_unpack("<H", sampled)]
    with localcontext() as ctx:
        ctx.prec = 55
        n = Decimal(len(codes))
        scale = Decimal(4) / 65535
        values = [q * scale for q in codes]
        mean = sum(values) / n
        sigma = (sum((v - mean)**2 for v in values) / n).sqrt()
        # This uses Decimal exponentiation and a two-pass centered variance,
        # independent of the app's compensated Double and integer moments.
        dt = -(sum(Decimal(10)**(-v) for v in values) / n).log10()
        return {
            "status": "ready",
            "bounds": [x0, y0, SIDE, SIDE],
            "count": len(codes),
            "sampled_codes_sha256": hashlib.sha256(sampled).hexdigest(),
            **{k: str(v) for k, v in {
                "mean_D": mean, "spatial_sigma_D": sigma, "min_D": min(values),
                "max_D": max(values), "transmission_equivalent_D": dt,
            }.items()},
        }


def fixture_variants():
    def odd(x, y):
        if 33 <= x < 97 and 97 <= y < 161:
            return 20000 + 17*(y-97) + 5*(x-33)
        if y < 129:
            return 250 + (x*61 + y*283) % 12000
        return 50000 + (x*83 + y*73) % 15536

    mixed = packet(64, 64, lambda x, _: 0 if x < 32 else 65535)
    bad = bytearray(mixed)
    bad[-1] ^= 1
    return {
        "odd": packet(131, 259, odd),
        "same-codes-other-receipt": packet(131, 259, odd, 925, -775),
        "odd-y-flipped": packet(131, 259, lambda x, y: odd(x, 258-y)),
        "mixed": mixed,
        "near-flat-high": packet(64, 64, lambda x, y: 65534 if x == y == 0 else 65535),
        "constant": packet(65, 65, lambda *_: 32768),
        "too-small": packet(63, 164, lambda *_: 43891),
        "corrupt": bytes(bad),
    }


def read_archive(path):
    with path.open("rb") as f:
        contents = f.read(65 + 2 * MAX_PIXELS)
    return assess(contents)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_subparsers(dest="mode", required=True)
    modes.add_parser("inspect").add_argument("file", type=Path)
    modes.add_parser("fixtures").add_argument("new_dir", type=Path)
    args = parser.parse_args()
    if args.mode == "inspect":
        print(json.dumps(read_archive(args.file), indent=2))
        return
    args.new_dir.mkdir()
    records = {}
    for name, content in fixture_variants().items():
        p = args.new_dir / (name + ".slneg")
        p.write_bytes(content)
        try:
            report = assess(content)
        except ValueError as err:
            if name != "corrupt":
                raise
            report = {"status": "refused", "reason": str(err)}
        records[name] = {"file_sha256": hashlib.sha256(content).hexdigest(), **report}
    (args.new_dir / "oracle.json").write_text(json.dumps(records, indent=2) + "\n")


if __name__ == "__main__":
    main()
