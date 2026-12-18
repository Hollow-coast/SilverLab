"""Independent SLD1 v1 fixture/reader. It uses absolute model densities, not image inversion."""
from pathlib import Path
import argparse
import math
import json
import struct
import zlib

REF=bytes.fromhex("8d097d1d864c086d412f40e5f22a6d7c14bdd92821f936c16b796c83b9587716")
HEAD=struct.Struct("<4sHHIIHhiI32s")
assert HEAD.size == 60
MAX_PIXELS=12_000_000

def quantize(x):
    if not math.isfinite(x) or not 0 <= x <= 4:
        raise ValueError("density outside [0,4]")
    return math.floor(x*65535/4+.5)

def encode(w,h,t,ev,values):
    if not (1<=w<=4096 and 1<=h<=4096 and w*h<=MAX_PIXELS and 600<=t<=1000 and -2500<=ev<=2500):
        raise ValueError("invalid metadata")
    if len(values)!=w*h:
        raise ValueError("not one density per pixel")
    raw=b"".join(struct.pack("<H",quantize(x)) for x in values)
    p=HEAD.pack(b"SLD1",1,3,w,h,t,2000,ev,len(raw),REF)
    return p+struct.pack("<I",zlib.crc32(raw,zlib.crc32(p)))+raw

def decode(packet):
    if not 64<=len(packet)<=64+2*MAX_PIXELS:
        raise ValueError("invalid size")
    magic,version,flags,w,h,t,bath,ev,size,sha=HEAD.unpack_from(packet)
    if (magic,version,flags,bath,sha)!=(b"SLD1",1,3,2000,REF):
        raise ValueError("unknown mode/reference")
    if not (1<=w<=4096 and 1<=h<=4096 and w*h<=MAX_PIXELS and 600<=t<=1000 and -2500<=ev<=2500):
        raise ValueError("invalid metadata")
    data=memoryview(packet)[64:]
    if size!=2*w*h or len(data)!=size or zlib.crc32(data,zlib.crc32(packet[:60]))!=struct.unpack_from("<I",packet,60)[0]:
        raise ValueError("length or CRC")
    return w,h,t,ev,data

def fixture():
    # Asymmetric horizontal/vertical gradient crossing 128/256-row boundaries,
    # and high density values beyond an SDR normalized framebuffer.
    w,h=7,517
    row=lambda y: [0.231,0.5+(y%257)/256,0.92+0.002*y,1.3,1.95+0.003*y,3.25,4.0-(y%23)*.06]
    return encode(w,h,875,-333,[d for y in range(h) for d in row(y)])

def statistics(packet):
    w,h,t,ev,raw=decode(packet)
    value=lambda a:a*4/65535
    lo=4.;hi=0.
    def transmission():
        nonlocal lo,hi
        for code, in struct.iter_unpack("<H",raw):
            d=value(code);lo=min(lo,d);hi=max(hi,d)
            yield 10**(-d)
    mean=math.fsum(transmission())/(w*h)
    sample=lambda x,y:value(struct.unpack_from("<H",raw,2*(y*w+x))[0])
    return dict(width=w,height=h,centimin=t,milli_ev=ev,min_D=lo,max_D=hi,
                min_T=10**(-hi),max_T=10**(-lo),mean_T=mean,
                sample_D=[[i,j,sample(i,j)] for j in sorted({0,h//2,h-1}) for i in sorted({0,w//2,w-1})])

if __name__=="__main__":
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("mode",choices=["fixture","inspect"])
    p.add_argument("file",type=Path)
    a=p.parse_args()
    if a.mode=="fixture":
        a.file.write_bytes(fixture())
    else:
        if a.file.stat().st_size>64+2*MAX_PIXELS:
            raise SystemExit("archive exceeds size cap")
        print(json.dumps(statistics(a.file.read_bytes()),indent=2))
