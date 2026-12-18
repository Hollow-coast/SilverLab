"""Synthetic Apple-readable Bayer, independent little/big TIFF and Decimal-70 D(x)."""
import argparse
from decimal import Decimal, localcontext
import hashlib
import json
from pathlib import Path
import struct
from uuid import UUID

from android_density_profile_fixture import read_finished
from ios_density_profile_fixture import verify_exports
from ios_sof3_fixture import encode_sof3

W,H=329,287
FORMATS={"even":((6,10,282,324),(0,1,1,2),1),
         "odd":((7,11,281,323),(2,1,1,0),8),
         "grbg":((7,10,282,324),(1,0,2,1),1),
         "gbrg":((6,11,281,324),(1,2,0,1),1)}
MODES={"sof12":("even",("12","u16","12")),
       "sof16":("odd",("16","16","u16")),
       "sof3-missing-eoi":("even",("bad","u16","12"))}
ROLES=("negative","open","dark")
G_R={p:i for p,i in zip(((0,1,1,2),(2,1,1,0),(1,0,2,1),(1,2,0,1)),(1,2,0,3))}


def center(key):
    (t,l,b,r),cfa,_=FORMATS[key]
    site=G_R[cfa]
    return l+2*((r-l-128)//4)+site%2,t+2*((b-t-128)//4)+site//2


def data(key,role,review=""):
    gx,gy=center(key)
    dimensions,cfa,scale=FORMATS[key]
    for y in range(H):
        for x in range(W):
            i,j=x-gx,y-gy
            if (0<=i<=126) and (0<=j<=126) and (i|j)%2==0:
                k,p=i//2,j//2
                b=105+(k*p+7*k+9*p)%83
                o=1430+(k*117+p*21+3*k*p)%1253
                if review=="clipped" and (k,p)==(32,3): q=3949
                elif role=="dark": q=b
                elif role=="open": q=b+o
                elif review=="weak-negative" and k//8==4: q=b+7
                else:
                    ratio=(93,80,67,52,43,29,14,6)[k//8]+((k+5*p)%7-3)
                    q=b+max(2,(o*ratio+50)//100)
                yield q*scale
            else:
                phase=((y-dimensions[0])%2)*2+(x-dimensions[1])%2
                q=350+phase*289+(3*x*y+179*x+41*y)%1553
                yield (0 if not (x or y) else q)*scale


def make_tiff(key,role,encoding,order,review=""):
    dimensions,cfa,scale=FORMATS[key]
    words=list(data(key,role,review))
    precision=16 if encoding=="u16" else 12 if encoding=="bad" else int(encoding)
    sof3=encoding!="u16"
    body=encode_sof3(W,H,words,precision) if sof3 else struct.pack(f"{order}{len(words)}H",*words)
    if encoding=="bad":
        assert body.endswith(b"\xff\xd9")
        body=body[:-2]
    def f(kind,*values):
        code={1:"B",3:"H",4:"I",5:"II",10:"ii",12:"d"}[kind]
        return kind,len(values),b"".join(struct.pack(order+code,*(v if isinstance(v,tuple) else (v,))) for v in values)
    def text(s):
        payload=s.encode("ascii")+b"\0"
        return 2,len(payload),payload
    tags={
        254:f(4,0),256:f(4,W),257:f(4,H),258:f(3,precision),259:f(3,7 if sof3 else 1),262:f(3,32803),
        270:text("SilverLab independent M30 synthetic transmission"),271:text("SilverLab"),272:text("M30 validation Bayer"),
        273:f(4,0),274:f(3,7),277:f(3,1),278:f(4,H),279:f(4,len(body)),284:f(3,1),
        33421:f(3,2,2),33422:f(1,*cfa),33434:f(5,(1,80)),33437:f(5,(5,2)),34855:f(3,125 if review!="iso" else 160),
        37386:f(5,(6,1)),50706:f(1,1,4,0,0),50707:f(1,1,1,0,0),50708:text("SilverLab synthetic CFA M30"),
        50710:f(1,0,1,2),50711:f(3,1),50713:f(3,2,2),50714:f(3,*(v*scale for v in (180,182,175,191))),
        50717:f(4,3949*scale),50718:f(5,(1,1),(1,1)),
        50721:f(10,*((a,10000) for a in (32406,-15372,-4986,-9689,18758,415,557,-2040,10570))),
        50727:f(5,(1,1),(1,1),(1,1)),50728:f(5,(1,1),(1,1),(1,1)),50778:f(3,21),
        50829:f(4,*dimensions),50935:f(5,(0,0 if review=="unknown-nr" else 1)),51041:f(12,.001,.002),
    }
    if review=="tile":tags[324]=f(4,0)
    if review=="wrong-bits":tags[258]=f(3,14)
    if review in ("limit-odd","over-odd"):
        # Header-only policy control; never decode this scene as a positive.
        height=2400 if review=="limit-odd" else 2401
        tags.update({256:f(4,5000),257:f(4,height),278:f(4,height)})
    pos=8+6+12*len(tags)
    data_at=pos+sum(((len(payload)+1)//2)*2 for _,_,payload in tags.values() if len(payload)>4)
    tags[273]=f(4,data_at)
    header=bytearray((b"II" if order=="<" else b"MM")+struct.pack(order+"HIH",42,8,len(tags)))
    extra=bytearray()
    for key,(kind,count,item) in sorted(tags.items()):
        header+=struct.pack(order+"HHI",key,kind,count)
        if len(item)<=4:
            header+=item.ljust(4,b"\0")
        else:
            header+=struct.pack(order+"I",pos+len(extra))
            extra.extend(item)
            if len(extra)%2:extra.append(0)
    assert len(header)+4+len(extra)==data_at
    return bytes(header+bytes(4)+extra)+body


def make(out:Path):
    out.mkdir(parents=True,exist_ok=True)
    def write(p,fmt,role,encoding,order="<",review=""):
        (out/f"{p}.dng").write_bytes(make_tiff(fmt,role,encoding,order,review))
    oracle={}
    for fmt in FORMATS:
        original={}
        for role in ROLES:
            for encoding in ("u16","16") if fmt=="odd" else ("u16","12","16"):
                file=f"m30-{fmt}-{role}-{encoding}"
                write(file,fmt,role,encoding,">" if role=="open" else "<")
            xy,words=read_finished(out/f"m30-{fmt}-{role}-u16.dng")
            assert xy==center(fmt)
            original[role]=words
            (out/f"m30-{fmt}-{role}.u16").write_bytes(struct.pack("<4096H",*words))
        with localcontext() as ctx:
            ctx.prec=70
            rows=[]
            for band in range(8):
                ids=[i for i in range(4096) if i%64//8==band]
                n,o,b=[Decimal(sum(original[role][i] for i in ids))/512 for role in ROLES]
                T=(n-b)/(o-b)
                rows.append(dict(index=band+1,x=xy[0]+16*band,signal=str(n-b),opened=str(o-b),T=str(T),D=str(-T.log10())))
        oracle[fmt]={"origin":xy,"bands":rows}
    for mode,(fmt,encodings) in MODES.items():
        for role,encoding in zip(ROLES,encodings):
            write(f"m30-{mode}-{role}",fmt,role,encoding,">" if role=="open" else "<")
    for review,role,encoding in (("clipped","negative","16"),("unknown-nr","dark","12"),
                                 ("iso","dark","12"),("tile","dark","12"),("wrong-bits","dark","12"),
                                 ("weak-negative","negative","12")):
        write(f"m30-deny-{review}","even",role,encoding,review=review)
    for label in ("limit-odd","over-odd"):
        write(f"m30-{label}","odd","negative","16",review=label)
    hashes={f.name:hashlib.sha256(f.read_bytes()).hexdigest() for f in sorted(out.glob("m30-*.dng"))}
    (out/"m30-oracle.json").write_text(json.dumps(dict(cases=oracle,hashes=hashes),sort_keys=True,indent=2)+"\n")


def verify(oracle,mode,owned,reported):
    fmt,_=MODES[mode]
    assert owned=={"captureID":reported["captureID"],"mode":mode,"state":"imported",
                   "sha256":oracle["hashes"][f"m30-{mode}-negative.dng"]}
    for field in ("captureID","request"):
        assert str(UUID(reported[field])).upper()==reported[field]
    if mode=="sof3-missing-eoi":
        assert reported["state"]=="refused" and reported["reason"]=="storage" and "report" not in reported
        assert reported["sourceProof"]=="terminal-refusal" and "strictWalks" not in reported
        print("Full entropy without terminal EOI refused in the actual RAW profile")
        return
    assert reported["state"]=="ready" and "reason" not in reported
    if mode=="sof12":
        assert (reported["sourceProof"],reported["strictWalks"])==("shared",1)
    else:
        assert reported["sourceProof"]=="odd-on-demand" and "strictWalks" not in reported
    p=reported["report"];truth=oracle["cases"][fmt]
    assert [p["region"]["firstX"],p["region"]["firstY"]]==truth["origin"]
    assert len(p["bands"])==len(truth["bands"])==8
    max_error=0.0
    for expected,actual in zip(truth["bands"],p["bands"]):
        assert (actual["index"],actual["firstX"])==(expected["index"],expected["x"])
        for target,wire in (("signal","signalDn"),("opened","openDn"),("T","transmission"),("D","density")):
            error=abs(float(expected[target])-actual[wire]);max_error=max(error,max_error);assert error<=1e-12
    print(mode,truth["origin"],"eight bands exact TIFF/Decimal within",max_error)


def export_proof(jpeg,rgb16,width,height):
    # The same independent SOF8/RGB16 writer check used for M28, with the
    # real Apple render dimensions of this independently generated source.
    verify_exports(jpeg,rgb16,dims=(width,height))


if __name__=="__main__":
    cli=argparse.ArgumentParser(description=__doc__)
    sub=cli.add_subparsers(dest="command",required=True)
    sub.add_parser("fixtures").add_argument("folder",type=Path)
    action=sub.add_parser("verify")
    action.add_argument("oracle",type=Path);action.add_argument("mode",choices=MODES)
    action.add_argument("owned",type=Path);action.add_argument("reported",type=Path)
    action=sub.add_parser("exports")
    action.add_argument("jpeg",type=Path);action.add_argument("rgb16",type=Path)
    action.add_argument("width",type=int);action.add_argument("height",type=int)
    a=cli.parse_args()
    if a.command=="fixtures":make(a.folder)
    elif a.command=="exports":export_proof(a.jpeg,a.rgb16,a.width,a.height)
    else:
        load=lambda p:json.loads(p.read_text())
        verify(load(a.oracle),a.mode,load(a.owned),load(a.reported))
