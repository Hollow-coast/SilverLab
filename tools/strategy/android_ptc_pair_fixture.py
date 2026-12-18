"""Independent fixtures for the Android one-pair preflight, not a physical sensor."""
import argparse
from decimal import Decimal, localcontext
import hashlib
import json
from pathlib import Path
import struct

from ptc_dng import NativeDng

W,H=197,201
ACTIVE=(4,6,199,195)
WHITE=48000
SITES={ (0,1,1,2):("R","G_R","G_B","B"),
        (1,0,2,1):("G_R","R","B","G_B"),
        (1,2,0,1):("G_B","B","R","G_R"),
        (2,1,1,0):("B","G_B","G_R","R") }


def word(condition,x,y,member):
    site=2*(y%2)+x%2
    pattern=(71*x+9*y+x*y)%109
    noise=((x*19+y*11*x+11*y)%13)-6
    if condition in ("dark","dark2"):
        return 401 + 29*site + pattern//12 + member*(site-1+noise)
    if condition=="zero":
        return 17000 + site*23 + pattern + member*(1+site)
    return 8000 + 4521*site + pattern + member*((site+1)*3+noise*(site+1))


def wire(path,condition="flat",member=0,*,w=W,h=H,active=ACTIVE,bigendian=False,
         orientation=1,iso=100,exposure=(1,100),nr=(0,1),cfa=(0,1,1,2),
         white=WHITE,black=(400,403,407,411),headerNote=None,pixelOverride=None,
         rootIso=None,model=b"SL synthetic PTC fixture\0",rows=47,opcode=False,broken=None):
    e=">" if bigendian else "<"
    endian=b"MM" if bigendian else b"II"
    vals=[]
    for y in range(h):
        for x in range(w):
            q=word(condition,x,y,member)
            if pixelOverride: q=pixelOverride(x,y,q)
            vals.append(q)
    body=struct.pack(e+str(len(vals))+"H",*vals)
    strip_counts=[2*w*min(rows,h-y) for y in range(0,h,rows)]

    sizes={1:1,2:1,3:2,4:4,5:8,7:1,12:8}
    fmt={1:"B",3:"H",4:"I",5:"II",7:"B",12:"d"}
    def field(t,values):
        if t==2: return (t,len(values),values)
        if t==5: return (t,len(values),b"".join(struct.pack(e+"II",*p) for p in values))
        return (t,len(values),b"".join(struct.pack(e+fmt[t],v) for v in values))
    exif={}
    if iso is not None: exif[34855]=field(3,[iso])
    if exposure is not None: exif[33434]=field(5,[exposure])
    # Always keep one benign EXIF tag so missing shutter/ISO tests still use a real IFD.
    exif[40961]=field(3,[1])
    tags={
        254:field(4,[0]),256:field(4,[w]),257:field(4,[h]),258:field(3,[16]),
        259:field(3,[1]),262:field(3,[32803]),271:field(2,b"SilverLab QA\0"),
        272:field(2,model),273:field(4,[0]*len(strip_counts)),274:field(3,[orientation]),
        277:field(3,[1]),278:field(4,[rows]),279:field(4,strip_counts),
        284:field(3,[1]),33421:field(3,[2,2]),33422:field(1,cfa),34665:field(4,[0]),
        50706:field(1,[1,4,0,0]),50710:field(1,[0,1,2]),50711:field(3,[1]),
        50713:field(3,[2,2]),50714:field(3,black),50717:field(4,[white]),
        50718:field(5,[(1,1),(1,1)]),50829:field(4,active),
        51041:field(12,[0.001,0.001]), # legacy renderer input stays the same regardless of reports.
    }
    if nr is not None: tags[50935]=field(5,[nr])
    if headerNote: tags[270]=field(2,headerNote)
    if rootIso is not None: tags[34855]=field(3,[rootIso])
    if opcode: tags[51008]=field(7,[1])
    keys=sorted(tags)
    if broken=="duplicate-tag": keys.insert(1,keys[0])
    exif_at=8+6+len(keys)*12
    tags[34665]=field(4,[exif_at])
    extra=bytearray()
    values_at=exif_at+6+len(exif)*12
    def layout(table,order):
        out=bytearray(struct.pack(e+"H",len(order)))
        for k in order:
            t,n,p=table[k]
            assert len(p)==n*sizes[t]
            if len(p)>4:
                v=struct.pack(e+"I",values_at+len(extra))
                extra.extend(p)
            else: v=p.ljust(4,b"\0")
            out+=struct.pack(e+"HHI",k,t,n)+v
        out+=struct.pack(e+"I",0)
        return out
    layout(tags,keys)
    layout(exif,sorted(exif))
    pos=values_at+len(extra)
    offsets=[]
    for count in strip_counts:
        offsets.append(pos)
        pos+=count
    if broken=="overlap": offsets[1]=offsets[0]
    if broken=="huge":
        tags[257]=field(4,[0xffffffff])
    tags[273]=field(4,offsets)
    extra.clear()
    root=layout(tags,keys)
    exp=layout(exif,sorted(exif))
    dng=endian+struct.pack(e+"HI",42,8)+root+exp+extra+body
    if broken=="truncated": dng=dng[:-7]
    path.write_bytes(dng)


def compare(a,b):
    out=[]
    with NativeDng(a) as A, NativeDng(b) as B:
        ma=A.metadata
        top,left,bottom,right=ma.active
        x=left+(((right-left-128)//2)&-2)
        y=top+(((bottom-top-128)//2)&-2)
        cfa=tuple({"R":0,"G1":1,"G2":1,"B":2}[v] for v in ma.sites)
        labels=SITES[cfa]
        data=[[] for _ in labels]
        masked=[0]*4
        for j in range(128):
            av=A.row(y+j,x,128)
            bv=B.row(y+j,x,128)
            for i,(u,v) in enumerate(zip(av,bv)):
                site=2*(j%2)+i%2
                if min(u,v)<=0 or max(u,v)>=ma.white: masked[site]+=1
                else: data[site].append((u,v))
        with localcontext() as ctx:
            ctx.prec=70
            for site,codes in enumerate(data):
                n=len(codes)
                row={"site":labels[site],"valid":n,"masked":masked[site]}
                if n>=256 and masked[site]*100 <= n+masked[site]:
                    diff=[Decimal(u-v) for u,v in codes]
                    mean=sum(diff)/n
                    v=sum((d-mean)**2 for d in diff)/(2*(n-1))
                    row.update(mean_A=str(Decimal(sum(u for u,v in codes))/n),
                               mean_B=str(Decimal(sum(v for u,v in codes))/n),drift=str(mean),variance=str(v))
                out.append(row)
        # Canonical native active codes, independent of TIFF endian/layout or raw margins.
        hashes=[]
        for src in (A,B):
            s=hashlib.sha256()
            for yy in range(top,bottom):
                s.update(struct.pack("<"+str(right-left)+"H",*src.row(yy,left,right-left)))
            hashes.append(s.hexdigest())
        return {"roi":[x,y,128,128],"sites":out,"synthetic_active_hashes":hashes}


def make(folder):
    folder.mkdir()
    def file(id,**opts): wire(folder/(id+".dng"),**opts)
    file("flat-a")
    file("flat-b",member=1,bigendian=True)
    file("dark-a",condition="dark")
    file("dark-b",condition="dark",member=1)
    file("zero-a",condition="zero")
    file("zero-b",condition="zero",member=1)
    file("duplicate-other-wrapper",bigendian=True,rows=29,headerNote=b"independent container header for test\0",
         pixelOverride=lambda x,y,q: q if 4<=y<199 and 6<=x<195 else 63001)
    for id,opts in (
        ("other-iso",dict(iso=200)),("iso-conflict",dict(rootIso=200)),
        ("missing-iso",dict(iso=None)),("missing-exposure",dict(exposure=None)),
        ("other-exposure",dict(exposure=(1,125))),("other-cfa",dict(cfa=(2,1,1,0))),
        ("other-orientation",dict(orientation=6)),("other-white",dict(white=47000)),
        ("other-black",dict(black=(400,403,407,418))),
        ("other-model",dict(model=b"SL another synthetic fixture\0")),
        ("unknown-nr",dict(nr=None)),("zero-zero-nr",dict(nr=(0,0))),("residual",dict(nr=(1,10))),
        ("unsettled-opcode",dict(opcode=True)),("odd-origin",dict(active=(5,6,199,195))),
        ("truncated",dict(broken="truncated")),("duplicate-tag",dict(broken="duplicate-tag")),
        ("overlap",dict(broken="overlap")),("overflow",dict(broken="huge")),
    ): file(id,member=1,**opts)
    file("small-a",w=139,h=145,active=(4,6,131,131))
    file("small-b",w=139,h=145,active=(4,6,131,131),member=1)
    for label,n in (("mask-40",40),("mask-41",41),("mask-all",4096)):
        def clip(x,y,q):
            if 36<=x<164 and 36<=y<164 and x%2==0 and y%2==0:
                i=((y-36)//2)*64+(x-36)//2
                if i<n: return 0 if i%2 else 65535
            return q
        file(label,member=1,pixelOverride=clip)
    pairs=[("flat-a","flat-b"),("flat-b","flat-a"),("dark-a","dark-b"),("zero-a","zero-b")]
    pairs.extend(("flat-a",label) for label in ("mask-40","mask-41","mask-all","duplicate-other-wrapper"))
    reports={f"{a}/{b}":compare(folder/(a+".dng"),folder/(b+".dng")) for a,b in pairs}
    files={p.name:hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(folder.glob("*.dng"))}
    (folder/"oracle.json").write_text(json.dumps({"pairs":reports,"file_sha256":files},indent=2)+"\n")


if __name__=="__main__":
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("new_output",type=Path)
    make(p.parse_args().new_output)
