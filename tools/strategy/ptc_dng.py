"""Bounded classic TIFF/DNG: uncompressed 16-bit native CFA DN only.
No rendering, interpolation, decompression, or substitution of the preview.
"""
from __future__ import annotations

from dataclasses import dataclass
import hashlib
import math
import mmap
from pathlib import Path
import re
import struct

FILE_LIMIT = 128 * 1024**2
PIXEL_LIMIT = 50_000_000
TYPES = {1:(1,"B"),2:(1,"s"),3:(2,"H"),4:(4,"I"),5:(8,"II"),7:(1,"B"),
         9:(4,"i"),10:(8,"ii"),11:(4,"f"),12:(8,"d"),13:(4,"I")}
COMPUTED = re.compile(r"pro\s*raw|hdr|pixel[ -]?shift|multi[ -]?frame|burst|stack|super\s*resolution", re.I)


# Exact optional identity WarpRectilinear written by Android DngCreator.
# Never apply a transform to the native mosaic or accept arbitrary opcode lists.
IDENTITY_WARP = struct.pack(">6I8d", 1, 1, 0x01030000, 1, 68, 1,
                            1., 0., 0., 0., 0., 0., .5, .5)


class RawError(ValueError):
    pass


@dataclass(frozen=True)
class Mosaic:
    width: int
    height: int
    active: tuple
    sites: tuple
    black: tuple
    white: int
    iso: int | None
    exposure_s: float | None
    make: str | None
    model: str | None
    unique_model: str | None
    noise_reduction: float | None
    reported_noise: tuple | None


class NativeDng:
    def __init__(self,path):
        self.file = self.data = None
        p = Path(path)
        if not 16 <= p.stat().st_size <= FILE_LIMIT:
            raise RawError("file outside native DNG byte budget")
        try:
            self.file = p.open("rb")
            self.data = mmap.mmap(self.file.fileno(),0,access=mmap.ACCESS_READ)
            self.metadata = self._read()
        except BaseException:
            self.close()
            raise

    def __enter__(self):
        return self

    def __exit__(self,*_):
        self.close()

    def close(self):
        if self.data is not None:
            self.data.close()
            self.data = None
        if self.file is not None:
            self.file.close()
            self.file = None

    def _check(self,p,n):
        if p<0 or n<0 or p>len(self.data)-n:
            raise RawError("TIFF offset out of bounds")

    def _get(self,f,p):
        f=self.endian+f
        self._check(p,struct.calcsize(f))
        return struct.unpack_from(f,self.data,p)

    def _ifd(self,o):
        if o<8:
            raise RawError("invalid TIFF IFD offset")
        n,=self._get("H",o)
        if not 1<=n<=512:
            raise RawError("IFD exceeds entry budget")
        self._check(o,2+n*12+4)
        result={}
        for i in range(n):
            p=o+2+12*i
            tag,t,count=self._get("HHI",p)
            if tag in result:
                raise RawError(f"ambiguous duplicate TIFF tag {tag}")
            result[tag]=(t,count,p+8)
        return result,self._get("I",o+2+12*n)[0]

    def _v(self,d,tag):
        if tag not in d: return None
        t,count,at=d[tag]
        if t not in TYPES or not 1<=count<=65_536:
            raise RawError(f"unsupported type/count for tag {tag}")
        width,f=TYPES[t]
        size=width*count
        p=at if size<=4 else self._get("I",at)[0]
        self._check(p,size)
        if t==2:
            return self.data[p:p+size].split(b"\0",1)[0].decode("ascii","replace")
        if t in (5,10):
            v=self._get(f*count,p)
            return tuple(x/y if y else None for x,y in zip(v[::2],v[1::2]))
        return self._get(str(count)+f,p)

    def _unsigned_rational(self,d,tag,unknown_zero_zero=False):
        field=d.get(tag)
        if field is None: return None
        t,count,at=field
        if t!=5 or count!=1: raise RawError(f"malformed unsigned rational tag {tag}")
        n,den=self._get("II",self._get("I",at)[0])
        if den: return n/den
        if unknown_zero_zero and n==0: return None
        raise RawError(f"invalid rational denominator tag {tag}")

    def _i(self,d,tag,default=None):
        v=self._v(d,tag)
        if v is None: return default
        if not isinstance(v,tuple) or len(v)!=1 or type(v[0]) is not int:
            raise RawError(f"expected scalar integer for {tag}")
        return v[0]

    def _read(self):
        prefix=self.data[:2]
        if prefix not in (b"II",b"MM"): raise RawError("missing TIFF byte order")
        self.endian="<" if prefix==b"II" else ">"
        if self._get("H",2)[0]!=42: raise RawError("classic TIFF only (not BigTIFF)")
        first=self._get("I",4)[0]
        root,_=self._ifd(first)
        pending,seen,dirs=[first],set(),[]
        while pending:
            o=pending.pop()
            if o in seen or len(seen)>=16: raise RawError("too many or cyclic image IFDs")
            d,nxt=self._ifd(o)
            seen.add(o); dirs.append(d)
            links=self._v(d,330) or ()
            if not isinstance(links,tuple) or len(links)>16 or any(type(x) is not int for x in links):
                raise RawError("invalid SubIFDs")
            pending.extend(links)
            if nxt: pending.append(nxt)
        images=[d for d in dirs if self._i(d,262) in (32803,34892)]
        if len(images)!=1 or self._i(images[0],262)!=32803:
            raise RawError("need exactly one CFA raw IFD, not LinearRaw/RGB/stack")
        raw=images[0]
        version=self._v(root,50706) or self._v(raw,50706)
        if not version or len(version)!=4 or version[0]!=1: raise RawError("no supported DNG version")
        for d in dirs:
            if any(isinstance(v,str) and COMPUTED.search(v[:1024])
                   for v in (self._v(d,t) for t in (270,271,272,305,50708))):
                raise RawError("metadata marks processed/multi-frame RAW")
        if (self._i(raw,259,1)!=1 or self._i(raw,277,1)!=1 or
            self._v(raw,258)!=(16,) or self._i(raw,339,1)!=1):
            raise RawError("pilot requires uncompressed uint16 CFA (no lossy/lossless JPEG or packed samples)")
        if self._i(raw,284,1)!=1 or self._i(raw,317,1)!=1: raise RawError("unsupported strip layout")
        if any(t in raw or t in root for t in (322,323,324,325,50712,50715,50716,51008,51009)):
            raise RawError("tiles, linearization, black deltas or opcode transforms excluded")
        for directory in (root, raw):
            if 51022 in directory and (directory[51022][:2] != (7, len(IDENTITY_WARP)) or
                                       self._v(directory, 51022) != tuple(IDENTITY_WARP)):
                raise RawError("non-identity or unknown OpcodeList3 excluded")
        w,h=self._i(raw,256,0),self._i(raw,257,0)
        if min(w,h)<16 or w*h>PIXEL_LIMIT: raise RawError("invalid CFA dimensions")
        rows=self._i(raw,278,h)
        offsets,sizes=self._v(raw,273),self._v(raw,279)
        if rows<1 or not isinstance(offsets,tuple) or not isinstance(sizes,tuple):
            raise RawError("missing strip layout")
        n=(h+rows-1)//rows
        if len(offsets)!=n or len(sizes)!=n: raise RawError("bad strip count")
        spans=[]
        for i,(o,size) in enumerate(zip(offsets,sizes)):
            if type(o) is not int or type(size) is not int or o<8 or size!=w*min(rows,h-i*rows)*2:
                raise RawError("strip does not match uncompressed CFA dimensions")
            self._check(o,size); spans.append((o,o+size))
        ordered=sorted(spans)
        if any(b[0]<a[1] for a,b in zip(ordered,ordered[1:])): raise RawError("overlapping strips")
        self.rows,self.offsets,self.sizes=rows,offsets,sizes
        active=self._v(raw,50829) or self._v(root,50829) or (0,0,h,w)
        if not isinstance(active,tuple) or len(active)!=4 or any(type(v) is not int for v in active):
            raise RawError("invalid ActiveArea")
        top,left,bottom,right=active
        if not (0<=top<bottom<=h and 0<=left<right<=w): raise RawError("ActiveArea out of bounds")
        if top%2 or left%2:
            raise RawError("odd Bayer ActiveArea origin not supported by the C05 site-phase pilot")
        order=self._v(raw,50710) or self._v(root,50710) or (0,1,2)
        patt=self._v(raw,33422) or self._v(root,33422)
        if (not isinstance(order,tuple) or sorted(order)!=[0,1,2] or
            self._v(raw,33421)!=(2,2) or not isinstance(patt,tuple) or len(patt)!=4 or
            any(type(i) is not int or i not in range(3) for i in patt)):
            raise RawError("unsupported CFA pattern/plane order")
        colors=[order[i] for i in patt]
        if sorted(colors)!=[0,1,1,2] or not (colors[0]==colors[3]==1 or colors[1]==colors[2]==1): raise RawError("not a 2×2 Bayer R/G/G/B array")
        sites=[]
        for c in colors: sites.append("R" if c==0 else "B" if c==2 else "G1" if "G1" not in sites else "G2")
        black=self._v(raw,50714) or self._v(root,50714)
        repeat=self._v(raw,50713) or self._v(root,50713) or (1,1)
        if repeat not in ((1,1),(2,2)) or not isinstance(black,tuple) or len(black)!=repeat[0]*repeat[1]:
            raise RawError("missing/unusable BlackLevel or repeat layout")
        if len(black)==1: black*=4
        white=self._i(raw,50717,self._i(root,50717))
        if not isinstance(white,int) or not 1<=white<=65535 or any(
               x is None or not math.isfinite(x) or not 0<=x<white for x in black):
            raise RawError("missing/unusable WhiteLevel or black/white range")
        # Do not let one IFD's zero conceal known processing in another.
        nr_values=[v for d in dirs if
                   (v:=self._unsigned_rational(d,50935,unknown_zero_zero=True)) is not None]
        if any(not 0<=v<=1 for v in nr_values):
            raise RawError("malformed NoiseReductionApplied")
        if any(v>0 for v in nr_values):
            raise RawError("declared prior noise reduction: residual is not native PTC")
        nr=0.0 if nr_values else None
        reported=self._v(raw,51041) or self._v(root,51041)
        if not isinstance(reported,tuple) or len(reported) not in (2,6) or any(
             x is None or not math.isfinite(x) or x<0 for x in reported):
            reported=None
        ex_offsets={o for d in (raw,root) if (o:=self._i(d,34665)) is not None}
        metadata_dirs=[raw,root]+[self._ifd(o)[0] for o in sorted(ex_offsets)]
        iso_values=[x for d in metadata_dirs if (x:=self._i(d,34855)) is not None]
        if iso_values and (any(v<=0 for v in iso_values) or len(set(iso_values))!=1):
            raise RawError("conflicting ISO metadata")
        iso=iso_values[0] if iso_values else None
        times=[x for d in metadata_dirs if (x:=self._unsigned_rational(d,33434)) is not None]
        if times and (any(v<=0 for v in times) or any(not math.isclose(v,times[0],rel_tol=1e-5) for v in times)):
            raise RawError("conflicting EXIF/raw shutter metadata")
        t=times[0] if times else None
        return Mosaic(w,h,active,tuple(sites),black,white,iso,t,
                      self._v(root,271) or self._v(raw,271),self._v(root,272) or self._v(raw,272),
                      self._v(root,50708) or self._v(raw,50708),nr,reported)

    def row(self,y,x,count):
        m=self.metadata
        if not (0<=y<m.height and 0<=x and 0<count<=m.width-x): raise RawError("ROI row outside raster")
        strip,j=divmod(y,self.rows)
        return self._get(f"{count}H",self.offsets[strip]+2*(j*m.width+x))

    def digests(self):
        h=hashlib.sha256()
        for at,n in zip(self.offsets,self.sizes):
            with memoryview(self.data)[at:at+n] as payload: h.update(payload)
        return hashlib.sha256(self.data).hexdigest(),h.hexdigest()
