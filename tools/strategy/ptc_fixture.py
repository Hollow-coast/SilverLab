#!/usr/bin/env python3
"""Generate deterministic synthetic native Bayer Poisson+Gaussian series.
Nothing here is a coefficient of a physical phone. No third-party packages.
"""
from array import array
import argparse
import json
import math
from pathlib import Path
import random
import struct
import sys

W,H=144,128
BLACK=(256,260,248,252)
WHITE=4095
CFA=(0,1,1,2)
SITES=("R","G1","G2","B")
TRAIN=(62,112,230,400,715,1010,1440,2050)
HOLD=(165,545,1220,1760)
TruthIsSynthetic="synthetic fixture, not measurements"
N=3


def poisson(lam,rng):
    if lam<=0:return 0
    if lam<10:
        threshold=math.exp(-lam);product=1.;count=-1
        while product>threshold: count+=1;product*=rng.random()
        return count
    # Hörmann transformed rejection. doi:10.1016/0167-6687(93)90997-4
    s=math.sqrt(lam)
    loglam=math.log(lam)
    b=.931+2.53*s
    a=-.059+.02483*b
    inv=1.1239+1.1328/(b-3.4)
    fast=.9277-3.6224/(b-2.)
    while True:
        u=rng.random()-.5
        v=rng.random()
        us=.5-abs(u)
        if us<=0 or v<=0:continue
        k=math.floor((2*a/us+b)*u+lam+.43)
        if us>=.07 and v<=fast:return k
        if k<0 or (us<.013 and v>us):continue
        if math.log(v*inv/(a/(us*us)+b))<=-lam+k*loglam-math.lgamma(k+1):return k


def dng(samples,iso,exp=(1,100),nr=(0,1),profile=(.0002,.0000002,.0003,.0000003,.0004,.0000004),
        order=(0,1,2),active=None,model="Synthetic PTC QA",pattern=None,negative=None,width=W,height=H,opcode3=None):
    """Create classic TIFF metadata before a real uncompressed packed uint16 strip."""
    buf=bytearray(b"II*\0\0\0\0\0")
    def add(value):
        if len(buf)%2:buf.append(0)
        pos=len(buf);buf.extend(value);return pos
    def val(t,fmt,*x):return (t,len(x),struct.pack("<"+fmt*len(x),*x))
    def rationals(x,t=5):
        return (t,len(x),b"".join(struct.pack("<II",a,b) for a,b in x))
    def ascii(s):
        b=s.encode("ascii")+b"\0";return (2,len(b),b)
    def directory(entries):
        e=[]
        for tag,(t,n,v) in sorted(entries.items()):
            q=struct.pack("<I",add(v)) if len(v)>4 else v.ljust(4,b"\0")
            e.append(struct.pack("<HHI",tag,t,n)+q)
        return add(struct.pack("<H",len(e))+b"".join(e)+b"\0"*4)
    if pattern is None:pattern=tuple(order.index(x) for x in CFA)
    m={254:val(4,"I",0),256:val(4,"I",width),257:val(4,"I",height),258:val(3,"H",16),
       259:val(3,"H",1),262:val(3,"H",34892 if negative=="linearraw" else 32803),
       270:ascii(model),271:ascii("Synthetic QA"),272:ascii(model),273:val(4,"I",0),
       274:val(3,"H",1),277:val(3,"H",1),278:val(4,"I",height),279:val(4,"I",width*height*2),284:val(3,"H",1),
       33421:val(3,"H",2,2),33422:val(1,"B",*pattern),50706:val(1,"B",1,4,0,0),
       50707:val(1,"B",1,1,0,0),50708:ascii("Synthetic Bayer fixture"),
       50710:val(1,"B",*order),50713:val(3,"H",2,2),50714:val(3,"H",*BLACK),
       50717:val(4,"I",WHITE),50721:(10,9,b"".join(struct.pack("<ii",v,10000) for v in
            (32406,-15372,-4986,-9689,18758,415,557,-2040,10570))),
       50728:rationals([(1,1)]*3),50778:val(3,"H",21)}
    if opcode3 is not None:m[51022]=(7,len(opcode3),opcode3)
    if nr is not None:m[50935]=rationals([nr])
    if profile is not None:m[51041]=val(12,"d",*profile)
    if active is not None:m[50829]=val(4,"I",*active)
    if negative=="shutter-conflict":m[33434]=rationals([(2,100)])
    if exp:m[34665]=val(4,"I",directory({33434:rationals([exp]),34855:val(3,"H",iso)}))
    start=directory(m)
    struct.pack_into("<I",buf,4,start)
    if sys.byteorder!="little":samples=array("H",samples);samples.byteswap()
    strip=add(samples.tobytes())
    struct.pack_into("<I",buf,start+2+12*sorted(m).index(273)+8,len(buf)+7 if negative=="bad-strip" else strip)
    return buf


def generate(dest, metadata_only=False):
    rng=random.Random(1288)
    pattern=[rng.uniform(-18,18) for _ in range(W*H)]
    site=[2*((p//W)%2)+p%2 for p in range(W*H)]
    def sample(level,slopes,read):
        output=array("H")
        for i,s in enumerate(site):
            signal=slopes[s]*poisson(level/slopes[s],rng)
            dn=round(float(BLACK[s])+pattern[i]+signal+rng.gauss(0.,read[s]))
            output.append(min(65535,max(0,dn)))
        return output
    for iso,factor in ([] if metadata_only else [(100,1.),(400,1.72)]):
        folder=dest/f"iso{iso}"; folder.mkdir(parents=True)
        K=[x*factor for x in (.44,.59,.66,.46)]
        read=[x*math.sqrt(factor) for x in (3.5,4.2,4.8,3.9)]
        rows=[]
        truth={s:{"K":k,"O_including_quantization":v*v+1/12} for s,k,v in zip(SITES,K,read)}
        for kind,levels in [("dark",[0]),("train",TRAIN),("holdout",HOLD)]:
            for level in levels:
                for rep in range(N):
                    names=[]
                    for letter in "AB":
                        name=f"{kind}-{level}-{rep}-{letter}.dng"
                        (folder/name).write_bytes(dng(sample(level,K,read),iso))
                        names.append(name)
                    rows.append({"kind":kind,"level":f"{kind}-{level}","exposure_seconds":.01,"files":names})
        manifest={"schema":"silverlab.ptc/1","dataset_kind":"synthetic","module":"Synthetic_PTC",
                  "mode":"linear_uint16","iso":iso,"gain_token":f"synthetic_iso{iso}","roi":[8,8,128,112],"pairs":rows}
        (folder/"manifest.json").write_text(json.dumps(manifest,indent=2)+"\n")
        (folder/"truth.json").write_text(json.dumps({"scope":TruthIsSynthetic,"sites":truth},indent=2)+"\n")
    folder=dest/"metadata";folder.mkdir()
    mw,mh=(384,256) if metadata_only else (W,H)
    for name,settings in {
          "reported":{},"residual":{"nr":(1,3)},"unknown":{"nr":(0,0)},
          "unknown-tag-absent":{"nr":None},"absent":{"profile":None},
          "malformed-profile":{"profile":(-.1,0)},"malformed-rational":{"nr":(1,0)},
          "permuted":{"order":(2,0,1)},"non-bayer":{"pattern":(1,1,0,2)},"linearraw":{"negative":"linearraw"},
          "burst":{"model":"Synthetic Burst 6x"},"bad-strip":{"negative":"bad-strip"},
          "odd-area":{"active":(1,1,mh,mw)},"shutter-conflict":{"negative":"shutter-conflict"},
          "clipped":{},"wrong-iso":{}
    }.items():
        if name=="clipped":
            codes=array("H",[WHITE])*(mw*mh)
        elif metadata_only:
            codes=array("H",(350+6*x for x in range(mw)))*mh
        else:
            codes=sample(300,[.5]*4,[4]*4)
        (folder/(name+".dng")).write_bytes(dng(codes,200 if name=="wrong-iso" else 100,
                                               width=mw,height=mh,**settings))


def main():
    ap=argparse.ArgumentParser(description=__doc__)
    ap.add_argument("output",type=Path)
    ap.add_argument("--metadata-only",action="store_true",help="only create the synthetic DNG metadata controls")
    args=ap.parse_args()
    args.output.mkdir(parents=True,exist_ok=True)
    if any(args.output.iterdir()): ap.error("pass an empty output directory")
    generate(args.output,args.metadata_only)


if __name__=="__main__":
    main()
