"""Verify the lossless linear Gray16 PNG of a checked SLD1; independent Decimal reference."""
import argparse
from decimal import Decimal, ROUND_HALF_UP, localcontext
from functools import lru_cache
from hashlib import sha256
import json
from pathlib import Path
import struct
import zlib

from negative_wire import HEAD, MAX_PIXELS, REF, decode


def all_codes_archive():
    codes = struct.pack("<65536H", *range(65536))
    header = HEAD.pack(b"SLD1", 1, 3, 256, 256, 750, 2000, 0, len(codes), REF)
    return header + struct.pack("<I", zlib.crc32(codes, zlib.crc32(header))) + codes


@lru_cache(maxsize=1)
def reference_table():
    with localcontext() as ctx:
        ctx.prec = 62
        return tuple(int((65535 * Decimal(10) ** (-4 * Decimal(q) / 65535)).to_integral_value(rounding=ROUND_HALF_UP))
                     for q in range(65536))


def validate(archive, png):
    w, h, _, _, payload = decode(archive)
    if not 46 <= len(png) <= 2 * MAX_PIXELS + 1_048_576 or png[:8] != b"\x89PNG\r\n\x1a\n":
        raise ValueError("not a bounded PNG")
    rows = bytearray()
    stride = 1 + 2 * w
    expected_length = stride * h
    stream = zlib.decompressobj()
    at, phase, idats = 8, 0, 0
    while at < len(png):
        if at + 12 > len(png):
            raise ValueError("truncated PNG")
        size, tag = struct.unpack_from(">I4s", png, at)
        end = at + 8 + size
        if end + 4 > len(png):
            raise ValueError("truncated chunk")
        data = memoryview(png)[at+8:end]
        if zlib.crc32(data, zlib.crc32(tag)) != struct.unpack_from(">I", png, end)[0]:
            raise ValueError("PNG chunk CRC")
        at = end + 4
        if phase == 0 and tag == b"IHDR" and data == struct.pack(">IIBBBBB", w, h, 16, 0, 0, 0, 0):
            phase = 1
        elif phase == 1 and tag == b"gAMA" and data == struct.pack(">I", 100000):
            phase = 2
        elif phase == 2 and tag == b"IDAT" and 0 < size <= 32 * 1024 and not stream.eof:
            idats += 1
            rows.extend(stream.decompress(data, expected_length + 1 - len(rows)))
            if len(rows) > expected_length or stream.unused_data or stream.unconsumed_tail:
                raise ValueError("unexpected zlib data")
        elif phase == 2 and tag == b"IEND" and size == 0 and stream.eof and at == len(png):
            phase = 3
        else:
            raise ValueError("unexpected PNG structure/metadata")
    if phase != 3 or idats < 1 or len(rows) != expected_length:
        raise ValueError("missing or incomplete PNG image")
    golden = reference_table()
    assert golden[0] == 65535 and golden[25188] == 1901 and golden[-1] == 7
    assert all(x >= y for x, y in zip(golden, golden[1:]))
    digest = sha256()
    lo, hi, genuine, n = 65535, 0, 0, 0
    raw = memoryview(rows)
    for row in range(h):
        at = row * stride
        if raw[at] != 0:
            raise ValueError("expected PNG filter None")
        px = raw[at+1:at+stride]
        digest.update(px)
        for (r,), (q,) in zip(struct.iter_unpack(">H", px),
                              struct.iter_unpack("<H", payload[2*row*w:2*(row+1)*w])):
            if r != golden[q]:
                raise ValueError(f"linear transmission mismatch at ({n % w}, {row}): {r} != {golden[q]}")
            lo, hi = min(lo, r), max(hi, r)
            genuine += r % 257 != 0
            n += 1
    return dict(width=w, height=h, bit_depth=16, color_type="grayscale", gamma=1, idat_chunks=idats, pixels=n,
                min_code=lo, max_code=hi, not_promoted_8bit=genuine, pixel_sha256=digest.hexdigest())


def main():
    p = argparse.ArgumentParser(description=__doc__)
    sp = p.add_subparsers(dest="command", required=True)
    f = sp.add_parser("fixture")
    f.add_argument("output", type=Path)
    v = sp.add_parser("verify")
    v.add_argument("archive", type=Path)
    v.add_argument("png", type=Path)
    args = p.parse_args()
    if args.command == "fixture":
        with args.output.open("xb") as stream:
            stream.write(all_codes_archive())
    else:
        if args.archive.stat().st_size > 64 + 2 * MAX_PIXELS or args.png.stat().st_size > 2 * MAX_PIXELS + 1_048_576:
            raise ValueError("input exceeds bounds")
        print(json.dumps(validate(args.archive.read_bytes(), args.png.read_bytes()), sort_keys=True))


if __name__ == "__main__":
    main()
