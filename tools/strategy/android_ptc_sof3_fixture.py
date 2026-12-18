"""Synthetic Android PTC pair positives/refusals, independent TIFF / Fraction / Decimal-70."""
import argparse
from decimal import Decimal, localcontext
from fractions import Fraction
from hashlib import sha256
import json
from pathlib import Path
import struct

from ios_sof3_fixture import encode_sof3

WIDTH,HEIGHT=421,313
SHAPES={
    "rggb12":((8,12,304,408),(0,1,1,2),("R","G_R","G_B","B"),12,1),
    "bggr16":((6,10,306,414),(2,1,1,0),("B","G_B","G_R","R"),16,9),
}
ROLES=("A","B","mask","outside","missing-eoi","iso","nr","mode","odd")


def origin(fmt):
    (t,l,b,r),_,_,_,_=SHAPES[fmt]
    return (l+2*((r-l-128)//4),t+2*((b-t-128)//4))


def matrix(fmt,kind):
    (t,l,b,r),_,_,_,gain=SHAPES[fmt]
    ox,oy=origin(fmt)
    for y in range(HEIGHT):
        for x in range(WIDTH):
            phase=((y-t)%2)*2+(x-l)%2
            original=(509+phase*501+(x*47+y*131+x*y*7)%1531)*gain
            if not (x or y):original=0
            if kind in ("B","mask","iso","nr","mode","odd","missing-eoi") and (x or y):
                original+=gain*((x*83+23*y+x*y*11+phase)%17-7)
            if kind=="outside" and (x,y)==(l,t):original+=1
            if kind=="mask" and (0<=x-ox<128) and (0<=y-oy<128):
                index=((y-oy)//2)*64+(x-ox)//2
                if (phase==0 and index<40) or (phase==3 and index<41):
                    original=0 if index%2==0 else 3997*gain
            yield original


def build(fmt,kind,encoding,order):
    (t,l,b,r),cfa,_,precision,gain=SHAPES[fmt]
    samples=list(matrix(fmt,kind))
    compressed=encoding=="sof3"
    body=encode_sof3(WIDTH,HEIGHT,samples,precision) if compressed else struct.pack(order+f"{len(samples)}H",*samples)
    if kind=="missing-eoi":
        assert compressed and body.endswith(b"\xff\xd9")
        body=body[:-2]
    def tag(ty,*values):
        code={1:"B",3:"H",4:"I",5:"II"}[ty]
        return ty,len(values),b"".join(struct.pack(order+code,*(v if isinstance(v,tuple) else (v,))) for v in values)
    def word(s):
        z=s.encode("ascii")+b"\0"
        return 2,len(z),z
    fields={
        254:tag(4,0),256:tag(4,WIDTH),257:tag(4,HEIGHT),258:tag(3,precision if compressed else 16),
        259:tag(3,7 if compressed else 1),262:tag(3,32803),270:word("Strict pair synthetic M31"),
        271:word("SilverLab independent"),272:word("M31 synthetic sensor"),273:tag(4,0),
        274:tag(3,8 if fmt=="bggr16" else 6),277:tag(3,1),278:tag(4,HEIGHT),279:tag(4,len(body)),
        284:tag(3,1),33421:tag(3,2,2),33422:tag(1,*cfa),33434:tag(5,(1,90)),33437:tag(5,(9,5)),
        34855:tag(3,250 if kind=="iso" else 125),37386:tag(5,(5,1)),41986:tag(3,0 if kind=="mode" else 1),
        50706:tag(1,1,4,0,0),50708:word("M31 original classic Bayer"),50710:tag(1,0,1,2),50711:tag(3,1),
        50713:tag(3,2,2),50714:tag(3,*(v*gain for v in (181,164,117,137))),50717:tag(4,3997*gain),
        50727:tag(5,(1,1),(1,1),(1,1)),50829:tag(4,t,l+1 if kind=="odd" else l,b,r),
        50935:tag(5,(0,0 if kind=="nr" else 1)),
    }
    heap_start=8+6+12*len(fields)
    offset=heap_start+sum((len(body)+1)//2*2 for _,_,body in fields.values() if len(body)>4)
    fields[273]=tag(4,offset)
    head=bytearray((b"II" if order=="<" else b"MM")+struct.pack(order+"HIH",42,8,len(fields)))
    heap=bytearray()
    for key,(ty,n,value) in sorted(fields.items()):
        head+=struct.pack(order+"HHI",key,ty,n)
        if len(value)<=4:
            head+=value.ljust(4,b"\0")
        else:
            head+=struct.pack(order+"I",heap_start+len(heap))
            heap.extend(value)
            if len(heap)%2:heap.append(0)
    assert len(head)+4+len(heap)==offset
    return bytes(head+bytes(4)+heap)+body


def read_native(filename):
    """Re-read the finished independent U16 wire into original rows."""
    b=filename.read_bytes()
    order="<" if b[:2]==b"II" else ">"
    magic,root,n=struct.unpack_from(order+"HIH",b,2)
    assert magic==42 and root==8
    tags={}
    for i in range(n):
        at=10+12*i
        tag,ty,v=struct.unpack_from(order+"HHI",b,at)
        if ty not in (1,3,4):continue
        size={1:1,3:2,4:4}[ty]
        position=at+8 if size*v<=4 else struct.unpack_from(order+"I",b,at+8)[0]
        tags[tag]=struct.unpack_from(order+str(v)+{1:"B",3:"H",4:"I"}[ty],b,position)
    w,h=tags[256][0],tags[257][0]
    assert tags[259]==(1,) and tags[258]==(16,) and tags[278]==(h,)
    assert tags[279]==(2*w*h,)
    raster=struct.unpack_from(order+str(w*h)+"H",b,tags[273][0])
    return w,h,tags[50829],tags[50717][0],raster


def truth(a_path,b_path,labels):
    w,h,area,white,a=read_native(a_path)
    w2,h2,area2,white2,b=read_native(b_path)
    assert (w,h,area,white)==(w2,h2,area2,white2)
    top,left,bottom,right=area
    x=left+2*((right-left-128)//4)
    y=top+2*((bottom-top-128)//4)
    def digest(matrix):
        active=[matrix[k*w+c] for k in range(top,bottom) for c in range(left,right)]
        return sha256(struct.pack("<"+"H"*len(active),*active)).hexdigest()
    s={}
    for index,label in enumerate(labels):
        ids=[(y+row*2+index//2)*w+x+2*col+index%2 for row in range(64) for col in range(64)]
        valid=[(a[p],b[p]) for p in ids if 0<min(a[p],b[p]) and max(a[p],b[p])<white]
        n=len(valid);masked=4096-n
        entry={"valid":n,"masked":masked}
        if n>=256 and masked*100<=4096:
            mean_a=Fraction(sum(u for u,_ in valid),n)
            mean_b=Fraction(sum(v for _,v in valid),n)
            d=mean_a-mean_b
            var=sum((Fraction(u-v)-d)**2 for u,v in valid)/(2*(n-1))
            with localcontext() as ctx:
                ctx.prec=70
                entry.update({name:str(Decimal(v.numerator)/Decimal(v.denominator))
                              for name,v in (("a",mean_a),("b",mean_b),("drift",d),("variance",var))})
        s[label]=entry
    return {"origin":[x,y],"sites":s,"duplicate":digest(a)==digest(b)}


def generate(out):
    out.mkdir(parents=True,exist_ok=True)
    for fmt in SHAPES:
        for role in ROLES:
            for wire in ("u16","sof3") if role in ("A","B","mask","outside") else ("sof3",):
                order=">" if (role=="A")!=(wire=="u16") else "<"
                (out/f"m31-{fmt}-{role}-{wire}.dng").write_bytes(build(fmt,role,wire,order))
    ledger={}
    for fmt,(_,_,labels,_,_) in SHAPES.items():
        ref=out/f"m31-{fmt}-A-u16.dng"
        ledger[fmt]={k:truth(ref,out/f"m31-{fmt}-{k}-u16.dng",labels) for k in ("A","B","mask","outside")}
    hashes={f.name:sha256(f.read_bytes()).hexdigest() for f in sorted(out.glob("m31-*.dng"))}
    (out/"m31-oracle.json").write_text(json.dumps({"cases":ledger,"hashes":hashes},indent=2,sort_keys=True)+"\n")


if __name__=="__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output",type=Path)
    generate(parser.parse_args().output)
