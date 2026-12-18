"""Make independent synthetic SLD1 Inputs and verify iOS viewer evidence."""
import argparse
from decimal import Decimal, localcontext
import hashlib
import json
import math
from pathlib import Path
import struct
import zlib

from linear_transmission import validate
from negative_wire import HEAD, REF, decode

MODES = ("odd", "mixed", "too-small", "corrupt")


def make_archive(w, h, value):
    raw = b"".join(struct.pack("<H", value(x, y)) for y in range(h) for x in range(w))
    header = HEAD.pack(b"SLD1", 1, 3, w, h, 875, 2000, -333, len(raw), REF)
    return header + struct.pack("<I", zlib.crc32(raw, zlib.crc32(header))) + raw


def odd(x, y):
    if 33 <= x < 97 and 97 <= y < 161:
        return 20000 + 17 * (y-97) + 5 * (x-33)
    return (400 * x + 59 * y) % 17000 if y < 129 else 49000 + (25*x + 89*y) % 16535


def expected(archive):
    w, h, _, _, packed = decode(archive)
    if min(w, h) < 64:
        return {"state": "too_small"}
    x, y = (w-64)//2, (h-64)//2
    samples = [struct.unpack_from("<H",packed,2*(yy*w+xx))[0]
               for yy in range(y,y+64) for xx in range(x,x+64)]
    with localcontext() as ctx:
        ctx.prec=55
        values=[Decimal(4)*q/65535 for q in samples]
        mean=sum(values)/len(values)
        sd=(sum((v-mean)**2 for v in values)/len(values)).sqrt()
        t=-(sum(Decimal(10)**(-v) for v in values)/len(values)).log10()
    return {"state":"ready","result":{"x":x,"y":y,"side":64,"count":len(samples),
            "meanD":float(mean),"spatialSdD":float(sd),"minD":float(min(values)),
            "maxD":float(max(values)),"transmissionEquivalentD":float(t)}}


def fixtures(folder):
    archives={
        "odd":make_archive(131,259,odd),
        "mixed":make_archive(64,64,lambda x,_:65535 if x>=32 else 0),
        "too-small":make_archive(63,129,lambda x,y:30100+3*x+2*y),
    }
    invalid=bytearray(archives["mixed"])
    invalid[-1]^=1
    archives["corrupt"]=invalid
    for mode,packet in archives.items():
        with (folder/f"sl-m20-{mode}.slneg").open("xb") as f:
            f.write(packet)


def verify(mode, file, visible):
    archive=file.read_bytes()
    target=expected(archive)
    actual=json.loads(visible.read_text())
    if actual.keys()!=target.keys() or actual.get("state")!=target["state"]:
        raise ValueError(f"wrong state for {mode}")
    if target["state"]=="ready":
        compare=actual["result"]
        if compare.keys()!=target["result"].keys():
            raise ValueError("missing or unknown metrics")
        for key, value in target["result"].items():
            got=compare[key]
            if type(got) not in (int,float) or not math.isfinite(got):
                raise ValueError(key)
            if key in ("x","y","side","count"):
                if type(got) is not int or got!=value:
                    raise ValueError(f"stored ROI mismatch: {key}")
            elif abs(got-value)>1e-12:
                raise ValueError(f"density mismatch: {key} {got} != {value}")
    print(mode,"actual density panel matches Decimal55",json.dumps(target,sort_keys=True))


def verify_files(out):
    for mode in MODES[:-1]:
        prefix=out/f"sl-m20-{mode}"
        source=prefix.with_suffix(".slneg").read_bytes()
        metrics=validate(source,(out/(prefix.name+"-gray16.png")).read_bytes())
        print(mode,json.dumps(metrics,sort_keys=True))
    prefix=out/"sl-m20-corrupt"
    try:
        decode(prefix.with_suffix(".slneg").read_bytes())
    except ValueError as err:
        if str(err)!="length or CRC": raise
    else:
        raise ValueError("corrupt fixture was valid")
    marker=(out/(prefix.name+"-rejected.txt")).read_text()
    if marker!="DENSITY_FILES_BAD_CRC_REFUSED": raise ValueError("unexpected CRC denial")
    print("CRC rejected by production Files importer before the viewer")


def main():
    cli=argparse.ArgumentParser(description=__doc__)
    modes=cli.add_subparsers(dest="run",required=True)
    modes.add_parser("fixtures").add_argument("folder",type=Path)
    verify_mode=modes.add_parser("verify")
    verify_mode.add_argument("mode",choices=MODES[:-1])
    verify_mode.add_argument("archive",type=Path)
    verify_mode.add_argument("report",type=Path)
    modes.add_parser("verify-files").add_argument("folder",type=Path)
    args=cli.parse_args()
    if args.run=="fixtures": fixtures(args.folder)
    elif args.run=="verify": verify(args.mode,args.archive,args.report)
    else: verify_files(args.folder)


if __name__=="__main__":
    main()
