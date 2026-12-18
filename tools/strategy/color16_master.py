"""Synthetic Bayer ramp and independent sRGB color PNG16 verifier (no camera calibration)."""
import argparse
from array import array
from hashlib import sha256
import json
from pathlib import Path
import struct
import sys
import zlib

from hp5_fixture import W, H, BLACK, WHITE, make

MAX_PIXELS = 6_000_000


def fixture(path, orientation):
    data = make((1, 100), False)
    assert data[:4] == b"II*\0"
    p = struct.unpack_from("<I", data, 4)[0]
    tags = {}
    for i in range(struct.unpack_from("<H", data, p)[0]):
        at = p+2+12*i
        tag, kind, length, value = struct.unpack_from("<HHII", data, at)
        tags[tag] = (at, kind, length, value)
    at, kind, count, _ = tags[274]
    assert (kind, count) == (3, 1)
    struct.pack_into("<H", data, at+8, orientation)
    _, kind, count, start = tags[273]
    assert (kind, count) == (4, 1) and start+2*W*H == len(data)
    for y in range(H):
        row = []
        for x in range(W):
            u, v = x/(W-1), y/(H-1)
            p = (0.004+0.74*u**1.72)*(0.72+0.28*v)
            c = (0.60+0.71*v, 0.99-0.23*u, 1.31-0.6*v)[(0,1,1,2)[(y%2)*2+x%2]]
            if 0.08<u<0.17 and 0.10<v<0.19:
                c *= 0.35
            if 0.81<u<0.92 and 0.67<v<0.76:
                c *= 1.77
            row.append(round(BLACK+(WHITE-BLACK)*min(0.94,p*c)))
        struct.pack_into("<"+"H"*W,data,start+2*y*W,*row)
    with path.open("xb") as output:
        output.write(data)


def fixture_fiducials(words, w, h, orientation):
    """Spot the two asymmetric markers in top-left PNG coordinates (fixture only)."""
    if orientation not in (1, 6, 8):
        raise ValueError("unsupported fixture orientation")
    if (w,h)!=((W,H) if orientation==1 else (H,W)):
        raise ValueError("wrong oriented fixture dimensions")

    def code(x, y, flip):
        u,v={1:(x,y),6:(1-y,x),8:(y,1-x)}[orientation]
        if flip:
            v=1-v
        index=(int(v*h)*w+int(u*w))*3
        return words[index:index+3]

    def contrast(x, y, flip):
        a=code(x,y,flip)
        left,right=code(x-.065,y,flip),code(x+.065,y,flip)
        # Symmetric neighbors reject the local gradient's first-order slope.
        return max(abs(2*c-l-r)/2 for c,l,r in zip(a,left,right))

    markers=[]
    for x,y in ((.125,.145),(.865,.715)):
        actual,mirror=contrast(x,y,False),contrast(x,y,True)
        if actual<1800 or actual<1.65*mirror:
            raise ValueError("fixture orientation marker missing or vertically mirrored")
        markers.append(dict(contrast=actual,mirrored_control_contrast=mirror))
    return dict(exif_orientation=orientation,markers=markers)


def inspect(packet, fixture_orientation=None):
    if not 45<=len(packet)<=6*MAX_PIXELS+1_048_576 or packet[:8]!=b"\x89PNG\r\n\x1a\n":
        raise ValueError("not a bounded PNG")
    pos,stage,expected=8,0,None
    raster=bytearray()
    zstream=zlib.decompressobj()
    while pos<len(packet):
        if pos+12>len(packet):
            raise ValueError("truncated chunk")
        count,tag=struct.unpack_from(">I4s",packet,pos)
        stop=pos+8+count
        if stop+4>len(packet):
            raise ValueError("truncated chunk data")
        body=memoryview(packet)[pos+8:stop]
        if zlib.crc32(body,zlib.crc32(tag))!=struct.unpack_from(">I",packet,stop)[0]:
            raise ValueError("invalid PNG CRC")
        pos=stop+4
        if stage==0 and tag==b"IHDR" and count==13:
            w,h,d,c,m,f,inter=struct.unpack(">IIBBBBB",body)
            if not (1<=w<=4096 and 1<=h<=4096 and w*h<=MAX_PIXELS and (d,c,m,f,inter)==(16,2,0,0,0)):
                raise ValueError("wrong PNG geometry/precision/color")
            expected=(1+6*w)*h
            stage=1
        elif stage==1 and tag==b"sRGB" and body==b"\0":
            stage=2
        elif stage==2 and tag==b"IDAT" and 0<count<=32768 and not zstream.eof:
            raster.extend(zstream.decompress(body,expected-len(raster)+1))
            if len(raster)>expected or zstream.unused_data or zstream.unconsumed_tail:
                raise ValueError("invalid PNG zlib stream")
        elif stage==2 and tag==b"IEND" and count==0 and zstream.eof and pos==len(packet):
            stage=3
        else:
            raise ValueError("unexpected/forbidden PNG chunk")
    if stage!=3 or len(raster)!=expected:
        raise ValueError("missing/incomplete PNG data")
    stride=1+6*w
    view=memoryview(raster)
    words=array("H")
    digest=sha256()
    for y in range(h):
        p=y*stride
        if raster[p]!=0:
            raise ValueError("unexpected filter, expected filter-none for this writer")
        row=view[p+1:p+stride];digest.update(row);words.frombytes(row)
    if sys.byteorder=="little":
        words.byteswap()
    rgb=[set(words[c::3]) for c in range(3)]
    result=dict(width=w,height=h,bit_depth=16,color_type="RGB",encoded_srgb=True,rendering_intent=0,
                pixel_sha256=digest.hexdigest(),samples=len(words),not_8bit_promoted=sum(x%257!=0 for x in words),
                unique_rgb=list(map(len,rgb)),min_rgb=list(map(min,rgb)),max_rgb=list(map(max,rgb)))
    if fixture_orientation is not None:
        result["fiducials"]=fixture_fiducials(words,w,h,fixture_orientation)
    return result


def main():
    p=argparse.ArgumentParser(description=__doc__)
    sp=p.add_subparsers(dest="mode",required=True)
    f=sp.add_parser("fixture")
    f.add_argument("path",type=Path)
    f.add_argument("--orientation",type=int,default=1,choices=(1,6,8))
    i=sp.add_parser("inspect")
    i.add_argument("path",type=Path)
    i.add_argument("--require-ramp",action="store_true",help="test fixture only; not a rule for real monochrome/flat scenes")
    i.add_argument("--fixture-orientation",type=int,choices=(1,6,8),help="check two absolute top-left markers of the synthetic fixture")
    a=p.parse_args()
    if a.mode=="fixture":
        fixture(a.path,a.orientation)
    else:
        if a.path.stat().st_size>6*MAX_PIXELS+1_048_576:
            raise ValueError("PNG input exceeds bound")
        out=inspect(a.path.read_bytes(),a.fixture_orientation)
        if a.require_ramp and (out["not_8bit_promoted"]<out["samples"]//2 or min(out["unique_rgb"])<512):
            raise ValueError("synthetic gradient did not demonstrate real 16-bit precision")
        print(json.dumps(out,sort_keys=True))


if __name__=="__main__":
    main()
