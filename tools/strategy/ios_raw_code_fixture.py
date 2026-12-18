"""Independent native Bayer smoke inputs and checks for the iOS RAW levels panel."""
import argparse
import json
import math
from pathlib import Path
import struct

MODES=("rggb","bggr","denied")


def fixture(mode):
    w,h=387,259
    top,left,bottom,right=2,4,257,385
    layout=(2,1,1,0) if mode=="bggr" else (0,1,1,2)
    order=">" if mode=="bggr" else "<"
    white=60001 if mode=="bggr" else 55000
    blacks=(511.5,)*4 if mode=="bggr" else (768,896,1024,1280)
    pack=lambda code,*values: struct.pack(order+code,*values)
    values=[65535]*(w*h)
    sites={}
    for i in range(4):
        indices=[y*w+x for y in range(top+i//2,bottom,2) for x in range(left+i%2,right,2)]
        count=len(indices)
        low=int(blacks[i])
        high=(49000,43100,1024,48000)[i] if mode!="bggr" else (58999,44010,16000,57995)[i]
        a=[min(high,low+20+(j*61)%(17000+i*200)) for j in range(count)]
        if mode=="bggr":
            a[-41:]=[high]*41
            if i==1:a[0:2]=[511,512];a[-1]=65535
        elif i==0:
            a[-43:]=[high]*40+[white,65000,65535]
            a[:2]=[0,low]
        elif i==1:
            a[-37:]=[white]*32+[white+1]*5
            a[0]=low
        elif i==2:
            a=[low-(j%3) for j in range(count)]
        else:
            a=[white if j%5 else 65535 for j in range(count)]
        for at,v in zip(indices,a):values[at]=v
        name=("R" if layout[i]==0 else "B" if layout[i]==2 else
              "G_R" if 0 in layout[i//2*2:i//2*2+2] else "G_B")
        p=sorted(a)[(999*count+999)//1000-1]
        b=blacks[i]
        stops=None if p<=b else 0.0 if p>=white else math.log2((white-b)/(p-b))
        sites[name]=dict(samples=count,clipped=sum(v>=white for v in a),atOrUnderBlack=sum(v<=b for v in a),
                         p999=p,black=b,codeStops=stops)
    blob=bytearray((b"II" if order=="<" else b"MM")+pack("HI",42,0))
    def append(v):
        if len(blob)%2:blob.append(0)
        offset=len(blob);blob.extend(v);return offset
    def short(*v):return (3,len(v),pack("H"*len(v),*v))
    def lng(*v):return (4,len(v),pack("I"*len(v),*v))
    def txt(s):
        v=s.encode("ascii")+b"\0"
        return (2,len(v),v)
    def rational(*v,signed=False):
        code="i" if signed else "I"
        return (10 if signed else 5,len(v),b"".join(pack(code*2,*p) for p in v))
    card=pack("H"*len(values),*values)
    tags={254:lng(0),256:lng(w),257:lng(h),258:short(16),259:short(1),262:short(32803),
          270:txt("Synthetic durable QA Bayer"),271:txt("Synthetic QA"),272:txt("M14 test CFA"),
          273:lng(0),274:short(6 if mode=="bggr" else 1),277:short(1),278:lng(h),279:lng(len(card)),
          284:short(1),33421:short(2,2),33422:(1,4,bytes(layout)),
          50706:(1,4,b"\1\4\0\0"),50707:(1,4,b"\1\1\0\0"),50708:txt("M14 synthetic camera"),
          50713:short(1,1) if mode=="bggr" else short(2,2),
          50714:rational((1023,2)) if mode=="bggr" else short(*blacks),
          50721:rational((32406,10000),(-15372,10000),(-4986,10000),(-9689,10000),
                         (18758,10000),(415,10000),(557,10000),(-2040,10000),(10570,10000),signed=True),
          50728:rational((1,1),(1,1),(1,1)),50778:short(21),50829:lng(top,left,bottom,right)}
    if mode!="denied":tags[50717]=lng(white)
    # Keep the primary IFD/metadata before the raster. In particular, the
    # in-memory ImageIO importer needs to recognize this as DNG, not bare TIFF.
    io=len(blob)
    count=len(tags)
    blob.extend(bytes(2+12*count+4))
    struct.pack_into(order+"IH",blob,4,io,count)
    entries=[]
    entry273=None
    for i,(k,(ty,n,data)) in enumerate(sorted(tags.items())):
        entries.append(pack("HHI",k,ty,n)+(data.ljust(4,b"\0") if len(data)<=4 else pack("I",append(data))))
        if k==273:entry273=io+2+12*i+8
    blob[io+2:io+2+12*count]=b"".join(entries)
    struct.pack_into(order+"I",blob,entry273,append(card))
    report=dict(panel="visible",state="ready",width=right-left,height=bottom-top,white=white,sites=sites)
    if mode=="denied":report=dict(panel="visible",state="refused",reason="declaredLevels")
    return blob,report


def verify(path,expected):
    d=json.loads(path.read_text())
    if d.get("state")=="ready":d["sites"]={row["site"]:{k:v for k,v in row.items() if k!="site"} for row in d["sites"]}
    assert set(d)==set(expected)
    for key,value in expected.items():
        if key!="sites":assert d[key]==value,(key,d[key],value)
    if "sites" in expected:
        assert set(d["sites"])==set(expected["sites"])
        for site,row in expected["sites"].items():
            got=d["sites"][site]
            assert got.keys()==row.keys()
            for k,v in row.items():
                if k=="codeStops" and v is not None:assert abs(got[k]-v)<2e-12,(site,k,got[k],v)
                else:assert got[k]==v,(site,k,got[k],v)


def main():
    p=argparse.ArgumentParser(description=__doc__)
    sp=p.add_subparsers(dest="cmd",required=True)
    build=sp.add_parser("fixtures");build.add_argument("folder",type=Path)
    check=sp.add_parser("verify");check.add_argument("oracle",type=Path);check.add_argument("actual",type=Path)
    check.add_argument("mode",choices=MODES)
    q=p.parse_args()
    if q.cmd=="fixtures":
        expected={}
        for mode in MODES:
            data,r=fixture(mode)
            with (q.folder/f"sl-m14-{mode}.dng").open("xb") as f:f.write(data)
            expected[mode]=r
        with (q.folder/"sl-m14-oracle.json").open("x") as f:json.dump(expected,f,sort_keys=True)
    else:
        verify(q.actual,json.loads(q.oracle.read_text())[q.mode])
        print(q.mode,"visible RAW levels exact against independent Bayer fixture")


if __name__=="__main__":
    main()
