"""Independent forward SOF3 encoder and corresponding raw/PGM pairs; synthetic only."""
import argparse
import hashlib
import json
from pathlib import Path
import struct

from android_sfr_fixture import BLACK, LAYOUTS
from slanted_edge import Invalid, sfr
from slanted_edge_fixture import edge

W, H, STRIP_ROWS = 389, 351, 47
T, L, B, R = 2, 4, 347, 381
SIDE = 128
X = L + ((R - L - 2 * SIDE) // 2 & ~1)
Y = T + ((B - T - 2 * SIDE) // 2 & ~1)


def pack16(codes, order=">"):
    return struct.pack(order + "H" * len(codes), *codes)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def tiff_strips(order, tags, strips):
    def long(values):
        return 4, len(values), struct.pack(order + "I" * len(values), *values)

    fields = dict(tags)
    fields[273] = long([0] * len(strips))
    fields[279] = long([len(s) for s in strips])
    header_size = 8 + 2 + 12 * len(fields) + 4
    native_start = header_size + sum((len(v[2]) + 1) & ~1 for v in fields.values() if len(v[2]) > 4)
    native = bytearray()
    offsets = []
    for chunk in strips:
        offsets.append(native_start + len(native))
        native += chunk
        if len(native) % 2:
            native.append(0)
    fields[273] = long(offsets)
    out = bytearray((b"II" if order == "<" else b"MM") + struct.pack(order + "HIH", 42, 8, len(fields)))
    extras = bytearray()
    for key, (kind, n, payload) in sorted(fields.items()):
        out += struct.pack(order + "HHI", key, kind, n)
        if len(payload) <= 4:
            out += payload.ljust(4, b"\0")
        else:
            out += struct.pack(order + "I", header_size + len(extras))
            extras.extend(payload)
            if len(extras) % 2:
                extras.append(0)
    out += bytes(4) + extras
    assert len(out) == native_start
    return bytes(out + native)


def near_bits(rows, precision, prediction):
    # Forward difference coding, not the production decoder. The alphabet
    # uses 17 of the 32 canonical five-bit words, leaving all-ones unused.
    bits = []
    counts = {"category16": 0, "ff00": 0}
    for y, row in enumerate(rows):
        for x, q in enumerate(row):
            if not x and not y:
                prediction_value = (1 << precision) // 2
            elif not y:
                prediction_value = row[x - 1]
            elif not x:
                prediction_value = rows[y - 1][x]
            else:
                left, previous, corner = row[x - 1], rows[y - 1][x], rows[y - 1][x - 1]
                prediction_value = {
                    1: left, 4: left + previous - corner,
                    5: left + (previous - corner) // 2, 7: (left + previous) // 2,
                }[prediction]
            n = (q - prediction_value + 32768) % 65536 - 32768
            category = abs(n).bit_length()
            bits.append(format(category, "05b"))
            if category == 16:
                assert n == -32768
                counts["category16"] += 1
            elif category:
                encoded = n if n > 0 else (1 << category) - 1 + n
                bits.append(format(encoded, f"0{category}b"))
    entropy = "".join(bits)
    entropy = entropy.ljust((len(entropy) + 7) // 8 * 8, "1")
    octets = bytes(int(entropy[k:k+8], 2) for k in range(0, len(entropy), 8))
    counts["ff00"] = octets.count(b"\xff")
    octets = octets.replace(b"\xff", b"\xff\0")

    def segment(marker, payload):
        return b"\xff" + bytes((marker,)) + struct.pack(">H", len(payload) + 2) + payload

    declared = bytes((0,)) + bytes((0, 0, 0, 0, 17)) + bytes(11) + bytes(range(17))
    frame = struct.pack(">BHHBBBB", precision, len(rows), W, 1, 21, 0x11, 0)
    scan = bytes((1, 21, 0, prediction, 0, 0))
    return b"\xff\xd8" + segment(0xc3, frame) + segment(0xc4, declared) + segment(0xda, scan) + octets + b"\xff\xd9", counts


def plain_rows(rows, precision, order):
    if precision == 16:
        return pack16([q for row in rows for q in row], order)
    body = bytearray()
    for row in rows:
        packed = "".join(format(q, f"0{precision}b") for q in row)
        packed = packed.ljust((len(packed) + 7) // 8 * 8, "0")
        body.extend(int(packed[i:i+8], 2) for i in range(0, len(packed), 8))
    return bytes(body)


def make_case(out, case, cfa, order, depth, prediction, orientation, angle, kind):
    colours = LAYOUTS[cfa]
    index = next(j for j in range(4) if colours[j] == 1 and 0 in colours[j//2*2:j//2*2+2])
    sx, sy = index % 2, index // 2
    white = (1 << depth) - 1
    black = tuple(max(1, round(v * white / 65535)) for v in BLACK)
    rule = dict(w=SIDE, h=SIDE, angle=angle, phase=.14 if order == ">" else -.2)
    if kind == "sharp":
        rule.update(sigx=.31, sigy=.39)
    if kind == "clipped":
        rule["defect"] = "clip"
    if kind == "two-edges":
        rule["defect"] = "double"
    source = edge(**rule)[-2*SIDE*SIDE:]
    words = [round(q * white / 65535) for q in struct.unpack(">" + "H" * (SIDE*SIDE), source)]
    plane = [
        [int(white * (.18 + .071 * ((x & 1)+2 * (y & 1)))) + (11*x+7*y) % 13 for x in range(W)]
        for y in range(H)
    ]
    for i, q in enumerate(words):
        row, col = divmod(i, SIDE)
        plane[Y+sy+2*row][X+sx+2*col] = q
    if depth == 16:
        plane[0][0] = 0  # native margin: independently exercises category 16

    common = {}
    def put(tag, dtype, *v):
        typ = {1:"B", 3:"H", 4:"I", 5:"I", 10:"i"}[dtype]
        common[tag] = dtype, len(v)//2 if dtype in (5,10) else len(v), struct.pack(order+typ*len(v),*v)
    def text(tag, value):
        raw = value.encode("ascii")+b"\0"
        common[tag] = 2, len(raw), raw

    put(254,4,0); put(256,4,W); put(257,4,H); put(258,3,depth)
    put(262,3,32803); put(274,3,orientation); put(277,3,1); put(278,4,STRIP_ROWS)
    put(284,3,1); put(33421,3,2,2); put(33422,1,*colours)
    put(50706,1,1,4,0,0); put(50707,1,1,1,0,0)
    put(50710,1,0,1,2); put(50711,3,1)
    put(50713,3,2,2); put(50714,3,*black); put(50717,4,white)
    put(50721,10,32406,10000,-15372,10000,-4986,10000,-9689,10000,18758,10000,
        415,10000,557,10000,-2040,10000,10570,10000)
    put(50728,5,1,1,1,1,1,1); put(50778,3,21); put(50829,4,T,L,B,R)
    if kind != "nr-missing":
        put(50935,5,0,0 if kind == "nr-unknown" else 1)
    if kind == "sequence":
        put(52548,1,1)
    text(271,"Synthetic QA"); text(272,"SL-M23 independent mathematical Bayer"); text(50708,"SL-M23 synthetic sensor")
    active = pack16([q for row in plane[T:B] for q in row[L:R]])
    encoded = {}
    for label, compressed in (("plain",False),("wire",True)):
        put(259,3,(7 if compressed else 1))
        streams = []
        counts = {"category16":0,"ff00":0}
        for offset in range(0,H,STRIP_ROWS):
            rows = plane[offset:offset+STRIP_ROWS]
            if compressed:
                stream, stat = near_bits(rows,depth,prediction)
                for fld,count in stat.items():
                    counts[fld] += count
                if kind == "missing-eoi" and offset+len(rows) == H:
                    stream = stream[:-2]
            else:
                stream = plain_rows(rows,depth,order)
            streams.append(stream)
        result = tiff_strips(order,common,streams)
        filename = f"m23-{case}-{label}.dng"
        (out/filename).write_bytes(result)
        encoded[label] = dict(file=filename,fileSHA=digest(result),**counts)
    (out/f"m23-{case}-expected-active.u16be").write_bytes(active)
    pgm = f"P5\n{SIDE} {SIDE}\n{white}\n".encode()+pack16(words)
    (out/f"m23-{case}-gr.pgm").write_bytes(pgm)
    expected = {"good":"ready","sharp":"ready","clipped":"levels","two-edges":"isolated",
                "missing-eoi":"proof","nr-unknown":"source","nr-missing":"source","sequence":"source"}[kind]
    ref = None
    if expected == "ready":
        normalized = [[x/white for x in words[i:i+SIDE]] for i in range(0,len(words),SIDE)]
        axis = "near_vertical" if angle < 45 else "near_horizontal"
        ref = sfr(normalized,axis)
        try:
            sfr(normalized,"near_horizontal" if axis == "near_vertical" else "near_vertical")
        except Invalid:
            pass
        else:
            raise ValueError("Synthetic edge has two eligible axes")
    return dict(cfa=cfa,dimensions=[R-L,B-T],stored=[W,H],active=[T,L,B,R],depth=depth,orientation=orientation,
                roi=dict(origin=[X,Y],sample=[X+sx,Y+sy],index=index,white=white,black=black[index]),
                predictor=prediction,strips=len(range(0,H,STRIP_ROWS)),activeCodeSHA=digest(active),roiSHA=digest(pack16(words)),
                expected=expected,encoded=encoded,reference=ref)


def main():
    p=argparse.ArgumentParser(description=__doc__); p.add_argument("directory",type=Path); a=p.parse_args()
    a.directory.mkdir(parents=True,exist_ok=True)
    schedule=[
        ("rg12","RGGB","<",12,4,1,5.4,"good"),
        ("bg16","BGGR",">",16,5,6,94.6,"good"),
        ("gr10","GRBG",">",10,7,8,93.8,"good"),
        ("gb14-sharp","GBRG","<",14,1,6,4.5,"sharp"),
        ("rg12-eoi","RGGB","<",12,4,1,5.4,"missing-eoi"),
        ("bg16-clip","BGGR",">",16,5,6,94.6,"clipped"),
        ("rg12-double","RGGB","<",12,4,6,5.4,"two-edges"),
        ("rg12-nrunknown","RGGB","<",12,4,1,5.4,"nr-unknown"),
        ("gr10-nrmissing","GRBG",">",10,7,8,93.8,"nr-missing"),
        ("bg16-sequence","BGGR",">",16,5,6,94.6,"sequence"),
    ]
    records={args[0]:make_case(a.directory,*args) for args in schedule}
    (a.directory/"m23-oracle.json").write_text(json.dumps(records,indent=2)+"\n")


if __name__=="__main__":
    main()
