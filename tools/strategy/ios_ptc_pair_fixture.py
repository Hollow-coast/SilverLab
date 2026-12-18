"""Apple-compatible synthetic native Bayer pairs and an independent Decimal65 oracle."""
import argparse
from decimal import Decimal, localcontext
import hashlib
import json
from pathlib import Path
import struct

from ios_sof3_fixture import existing_bayer
from ptc_dng import NativeDng

W,H=387,345
TOP,LEFT,BOTTOM,RIGHT=4,6,341,383
SIDE=128
X=LEFT+(((RIGHT-LEFT-SIDE)//2)&~1)
Y=TOP+(((BOTTOM-TOP-SIDE)//2)&~1)
WHITE=60000
BLACK=(501,553,579,617)
MODES=("flat","swap","mismatch","duplicate","clip")
FIELDS=("meanA","meanB","drift","variance")


def encode(member=0, *, be=False, cfa=(0,1,1,2), iso=100, orientation=1, clips=0,
           margin=False, nr=(0,1), corrupt=False, marked=False, other_rows=False):
    order=">" if be else "<"
    def pack(fmt,*values): return struct.pack(order+fmt,*values)
    def short(*v): return (3,len(v),pack("H"*len(v),*v))
    def long(*v): return (4,len(v),pack("I"*len(v),*v))
    def rat(*v): return (5,len(v),b"".join(pack("II",*p) for p in v))
    def txt(s):
        b=s.encode("ascii")+b"\0"
        return (2,len(b),b)

    # The exact Apple-compatible calibration envelope from the prior native M14/M18 smoke;
    # freshly generated integer sensor codes, with no proprietary photo input.
    _,_,original,_=existing_bayer()
    root={}
    for k,(kind,count,blob) in original.items():
        if be and kind in (3,4,5,10):
            fmt={3:"H"*count,4:"I"*count,5:"I"*(2*count),10:"i"*(2*count)}[kind]
            blob=pack(fmt,*struct.unpack("<"+fmt,blob))
        root[k]=(kind,count,blob)
    rows=57 if other_rows else H
    lengths=[2*W*min(rows,H-y) for y in range(0,H,rows)]
    root.update({
        256:long(W),257:long(H),258:short(16),259:short(1),
        270:txt("Synthetic QA persisted CFA" if not margin else "Synthetic QA opaque wrapper differs"),
        271:txt("Synthetic QA"),272:txt("PTC native QA"),50708:txt("PTC synthetic reference camera"),
        273:long(*([0]*len(lengths))),274:short(orientation),278:long(rows),279:long(*lengths),
        34665:long(0),33422:(1,4,bytes(cfa)),50714:short(*BLACK),50717:long(WHITE),
        50829:long(TOP,LEFT,BOTTOM,RIGHT),50718:rat((1,1),(1,1)),
    })
    if nr is not None:root[50935]=rat(nr)
    if marked:root[52548]=(7,1,b"\x00")
    exif={33434:rat((1,100)),34855:short(iso),40961:short(1)}
    exifAt=8+6+len(root)*12
    root[34665]=long(exifAt)
    valuesAt=exifAt+6+len(exif)*12
    values=bytearray()
    def table(tags):
        out=bytearray(pack("H",len(tags)))
        for k,(kind,n,blob) in sorted(tags.items()):
            if len(blob)<=4:entry=blob.ljust(4,b"\0")
            else:
                entry=pack("I",valuesAt+len(values))
                values.extend(blob)
                if len(values)%2:values.append(0)
            out+=pack("HHI",k,kind,n)+entry
        out+=pack("I",0)
        return out
    table(root);table(exif)
    pos=valuesAt+len(values)
    offsets=[]
    for size in lengths:
        offsets.append(pos)
        pos+=size
    root[273]=long(*offsets)
    values.clear()
    rootBytes=table(root);exifBytes=table(exif)
    samples=[]
    for y in range(H):
        for x in range(W):
            phase=(y%2)*2+x%2
            delta=(-2+phase*3)+((x*19+x*y*7+11*y)%13-6)*(phase+1)
            q=7100+120*x+15*y+811*phase+(x*y)%79+member*delta
            if margin and not(TOP<=y<BOTTOM and LEFT<=x<RIGHT):q=65071
            if X<=x<X+128 and Y<=y<Y+128 and phase==0:
                i=((y-Y)//2)*64+(x-X)//2
                if i<clips:q=0 if i%2 else 65535
            samples.append(q)
    data=(b"MM" if be else b"II")+pack("HI",42,8)+rootBytes+exifBytes+values+pack("H"*len(samples),*samples)
    return data[:-7] if corrupt else data


def oracle(a,b):
    with NativeDng(a) as A,NativeDng(b) as B:
        meta=A.metadata
        top,left,bottom,right=meta.active
        x=left+(((right-left-SIDE)//2)&~1)
        y=top+(((bottom-top-SIDE)//2)&~1)
        names=tuple(next(name for name in ("G_R","G_B") if name=="G_R" and "R" in meta.sites[(i//2)*2:(i//2)*2+2]
                         or name=="G_B" and "R" not in meta.sites[(i//2)*2:(i//2)*2+2])
                    if value.startswith("G") else value for i,value in enumerate(meta.sites))
        data=[[] for _ in names]
        bad=[0]*4
        for yy in range(SIDE):
            for xx,(u,v) in enumerate(zip(A.row(yy+y,x,SIDE),B.row(yy+y,x,SIDE))):
                i=(yy%2)*2+xx%2
                if min(u,v)<=0 or max(u,v)>=meta.white:bad[i]+=1
                else:data[i].append((u,v))
        sites=[]
        with localcontext() as ctx:
            ctx.prec=65
            for idx,points in enumerate(data):
                n=len(points)
                site={"label":names[idx],"valid":n,"masked":bad[idx]}
                if n>=256 and bad[idx]*100<=n+bad[idx]:
                    values=[Decimal(a-b) for a,b in points]
                    drift=sum(values)/n
                    v=sum((d-drift)**2 for d in values)/(2*(n-1))
                    site.update(meanA=str(Decimal(sum(a for a,b in points))/n),
                                meanB=str(Decimal(sum(b for a,b in points))/n),drift=str(drift),variance=str(v))
                sites.append(site)
        digests=[]
        for f in (A,B):
            sha=hashlib.sha256()
            for yy in range(top,bottom):
                sha.update(struct.pack("<"+"H"*(right-left),*f.row(yy,left,right-left)))
            digests.append(sha.hexdigest())
        return {"state":"ready","report":{"region":{"x":x,"y":y,"width":SIDE,"height":SIDE},"sites":sites}},digests


def fixtures(folder,portable):
    a=encode()
    b=encode(1,be=True)
    cases={
        "flat":(a,b,None),"swap":(b,a,None),"mismatch":(a,encode(1,iso=200),"iso"),
        "duplicate":(a,encode(be=True,margin=True,other_rows=True),"duplicate"),
        "clip":(a,encode(1,clips=41),None),
    }
    if portable:
        bg=encode(be=True,cfa=(2,1,1,0),orientation=6)
        cases.update(
            clip40=(a,encode(1,clips=40),None),
            bg=(bg,encode(1,cfa=(2,1,1,0),orientation=6),None),
            residual=(a,encode(1,nr=(1,9)),"processing"),
            unknown=(a,encode(1,nr=None),"processing"),
            badNR=(a,encode(1,nr=(0,0)),"processing"),
            marked=(a,encode(1,marked=True),"processing"),
            short=(a,encode(1,corrupt=True),"storage"),
            orientation=(a,encode(1,orientation=6),"orientation"),
        )
    expected={}
    for name,(first,second,reason) in cases.items():
        ap=folder/f"sl-m22-A-{name}.dng"
        bp=folder/f"sl-m22-B-{name}.dng"
        for f,raw in ((ap,first),(bp,second)):
            with f.open("xb") as h:h.write(raw)
        if reason is None:
            visible,active=oracle(ap,bp)
        else:
            visible={"state":"refused","reason":reason}
            active=[]
            if reason=="duplicate":
                _,active=oracle(ap,bp)
                assert active[0]==active[1] and first!=second
        expected[name]={"visible":visible,"activeSha":active,
                        "a":hashlib.sha256(first).hexdigest(),"b":hashlib.sha256(second).hexdigest()}
    (folder/"sl-m22-oracle.json").write_text(json.dumps(expected,indent=2,sort_keys=True)+"\n")


def verify(e,v):
    assert e.keys()==v.keys() and e["state"]==v["state"]
    if "reason" in e:
        assert e["reason"]==v["reason"],(e,v)
        return 0.
    a=e["report"];b=v["report"]
    assert a["region"]==b["region"] and len(a["sites"])==len(b["sites"])==4
    maximum=0.
    for rr,gg in zip(a["sites"],b["sites"]):
        assert set(rr)==set(gg)
        for k,val in rr.items():
            if k not in FIELDS:assert gg[k]==val,(k,rr,gg)
            else:
                d=abs(float(val)-gg[k])
                assert d<=1e-11,(k,rr,gg)
                maximum=max(maximum,d)
    return maximum


def main():
    p=argparse.ArgumentParser(description=__doc__)
    cmds=p.add_subparsers(dest="cmd",required=True)
    make=cmds.add_parser("fixtures")
    make.add_argument("folder",type=Path)
    make.add_argument("--portable",action="store_true")
    check=cmds.add_parser("verify")
    check.add_argument("oracle",type=Path)
    check.add_argument("mode")
    check.add_argument("json",type=Path)
    check.add_argument("owned",type=Path)
    a=p.parse_args()
    if a.cmd=="fixtures": fixtures(a.folder,a.portable)
    else:
        row=json.loads(a.oracle.read_text())[a.mode]
        assert a.owned.read_text().strip()==row["a"]
        tol=verify(row["visible"],json.loads(a.json.read_text()))
        print(a.mode,"actual native ROI and paired DN agree with Decimal65; max",tol)


if __name__=="__main__":
    main()
