"""Independent SOF3 fixture generator: defined RAW codes, no production JPEG code."""
import argparse
import hashlib
import json
import math
from pathlib import Path
import struct

from ios_raw_code_fixture import fixture as base_fixture, verify as verify_visible


def tiff_tag(kind, *values):
    return kind, len(values), struct.pack("<" + {3: "H", 4: "I"}[kind] * len(values), *values)


def existing_bayer():
    data, _ = base_fixture("rggb")
    offset, = struct.unpack_from("<I", data, 4)
    count, = struct.unpack_from("<H", data, offset)
    tags = {}
    for i in range(count):
        at = offset + 2 + 12*i
        tag, kind, n = struct.unpack_from("<HHI", data, at)
        size = {1: 1, 2: 1, 3: 2, 4: 4, 5: 8, 10: 8}[kind] * n
        addr = at + 8 if size <= 4 else struct.unpack_from("<I", data, at + 8)[0]
        tags[tag] = kind, n, bytes(data[addr:addr+size])
    w, h = (struct.unpack("<I", tags[k][2])[0] for k in (256, 257))
    start, = struct.unpack("<I", tags[273][2])
    return w, h, tags, struct.unpack_from("<" + "H" * (w*h), data, start)


def encode_sof3(width, height, codes, depth):
    """Encode predictor 4 using a forward difference and an independent bit packer."""
    def segment(marker, body):
        return b"\xff" + bytes([marker]) + struct.pack(">H", len(body)+2) + body

    # Explicit DC table: symbols 0..16 are exactly the first 17 5-bit codewords.
    dht = b"\0" + bytes([0, 0, 0, 0, 17] + [0]*11) + bytes(range(17))
    frame = struct.pack(">BHHBBBB", depth, height, width, 1, 1, 0x11, 0)
    scan = bytes((1, 1, 0, 4, 0, 0))
    entropy = bytearray()
    acc = 0
    pending = 0

    def append(value, n):
        nonlocal acc, pending
        acc = (acc << n) | value
        pending += n
        while pending >= 8:
            pending -= 8
            v = (acc >> pending) & 255
            entropy.append(v)
            if v == 255:
                entropy.append(0)
            acc &= (1 << pending)-1

    for i, q in enumerate(codes):
        y, x = divmod(i, width)
        if i == 0:
            p = 1 << (depth-1)
        elif y == 0:
            p = codes[i-1]
        elif x == 0:
            p = codes[i-width]
        else:
            p = codes[i-1] + codes[i-width] - codes[i-width-1]
        delta = (q-p+32768) % 65536-32768
        category = abs(delta).bit_length()
        append(category, 5)
        if 0 < category < 16:
            append(delta if delta > 0 else delta+(1 << category)-1, category)
    if pending:
        fill = 8-pending
        append((1 << fill)-1, fill)
    return b"\xff\xd8" + segment(0xC4,dht) + segment(0xC3,frame) + segment(0xDA,scan) + entropy + b"\xff\xd9"


def assemble(tags, strips):
    f = dict(tags)
    f[273] = tiff_tag(4, *([0]*len(strips)))
    f[279] = tiff_tag(4, *(len(strip) for strip in strips))
    begin = 8 + 2 + 12*len(f) + 4
    at = begin + sum((len(v[2])+1)//2*2 for v in f.values() if len(v[2]) > 4)
    offsets = []
    payload = bytearray()
    for strip in strips:
        offsets.append(at+len(payload))
        payload.extend(strip)
        if len(payload) % 2:
            payload.append(0)
    f[273] = tiff_tag(4, *offsets)
    header = bytearray(b"II" + struct.pack("<HIH",42,8,len(f)))
    extra = bytearray()
    for tag,(kind,n,entry) in sorted(f.items()):
        header += struct.pack("<HHI",tag,kind,n)
        if len(entry) <= 4:
            header += entry.ljust(4,b"\0")
        else:
            header += struct.pack("<I",begin+len(extra))
            extra.extend(entry)
            if len(extra) % 2:
                extra.append(0)
    return bytes(header+b"\0"*4+extra+payload)


def make(mode):
    if mode not in MODES:
        raise ValueError(mode)
    w,h,tags,original = existing_bayer()
    depth = 16 if mode.endswith("16") else 12
    # Same active samples for the SOF3 and unsigned-16 TIFF controls.
    codes = [q >> (16-depth) for q in original]
    # A signed category-16 difference in the optical margin, in both containers.
    if depth == 16:
        codes[0] = 0
    white = struct.unpack("<I",tags[50717][2])[0] >> (16-depth)
    blacks = [q >> (16-depth) for q in struct.unpack("<4H",tags[50714][2])]
    inside = struct.unpack("<4I",tags[50829][2])
    compressed = not mode.startswith("plain")
    rows = 17 if mode == "multi" else h
    tags.update({258:tiff_tag(3,depth if compressed else 16), 259:tiff_tag(3,7 if compressed else 1),
                 274:tiff_tag(3,6), 278:tiff_tag(4,rows), 50714:tiff_tag(3,*blacks), 50717:tiff_tag(4,white)})
    strips = []
    for y in range(0,h,rows):
        n = min(rows,h-y)
        line = codes[w*y:w*(y+n)]
        strips.append(encode_sof3(w,n,line,depth) if compressed else struct.pack("<"+"H"*len(line),*line))
    if mode == "incomplete":
        # Shortened synthetic scan. The prior Apple path may still show an extent.
        strips[-1] = strips[-1][:-6] + b"\xff\xd9"
    raw = assemble(tags,strips)
    a,b,c,d = inside
    active = [codes[y*w+x] for y in range(a,c) for x in range(b,d)]
    report = {"panel":"visible","state":"ready","width":d-b,"height":c-a,"white":white,"sites":{}}
    for i,name in enumerate(("R","G_R","G_B","B")):
        site = sorted(codes[y*w+x] for y in range(a+i//2,c,2) for x in range(b+i%2,d,2))
        black = blacks[i]
        p = site[(999*len(site)+999)//1000-1]
        report["sites"][name] = {
            "black":black,"samples":len(site),"clipped":sum(v>=white for v in site),
            "atOrUnderBlack":sum(v<=black for v in site),"p999":p,
            "codeStops":None if p<=black else 0.0 if p>=white else math.log2((white-black)/(p-black)),
        }
    if mode in ("incomplete","multi"):
        report = {"panel":"visible","state":"refused","reason":"storage"}
    return raw, {
        "visible":report,"originalSHA256":hashlib.sha256(raw).hexdigest(),
        "activeSHA256":hashlib.sha256(struct.pack("<"+"H"*len(active),*active)).hexdigest(),
        "nativeRender":[253,377],
    }


MODES = ("native12","plain12","native16","plain16","incomplete","multi")


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    sub = cli.add_subparsers(dest="command",required=True)
    sub.add_parser("fixtures").add_argument("folder",type=Path)
    check = sub.add_parser("verify")
    for name in ("oracle","actual","owned"):
        check.add_argument(name,type=Path)
    check.add_argument("mode",choices=MODES)
    args = cli.parse_args()
    if args.command == "fixtures":
        records = {}
        for mode in MODES:
            data, records[mode] = make(mode)
            with (args.folder/f"sl-m16-{mode}.dng").open("xb") as f:
                f.write(data)
        with (args.folder/"sl-m16-oracle.json").open("x") as f:
            json.dump(records,f,sort_keys=True)
    else:
        expected = json.loads(args.oracle.read_text())[args.mode]
        assert args.owned.read_text().strip() == expected["originalSHA256"]
        verify_visible(args.actual,expected["visible"])
        print(args.mode,"owned Files bytes + actual visible levels match the independent oracle")


if __name__ == "__main__":
    main()
