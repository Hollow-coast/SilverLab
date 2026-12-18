"""Synthetic three-exposure Android D(x) pairs: native TIFF U16 versus SOF3-12/16."""
import argparse
from decimal import Decimal, localcontext
import hashlib
import json
from pathlib import Path
import struct

from android_density_profile_fixture import read_finished
from ios_sof3_fixture import encode_sof3

W, H = 383, 345
WHITE = 4079
AREA = {"even": (6, 10, 338, 372), "odd": (7, 9, 338, 371)}
CFA = {"even": (1, 0, 2, 1), "odd": (2, 1, 1, 0)}


def coordinate(name):
    top, left, bottom, right = AREA[name]
    site = {"even": 0, "odd": 2}[name]
    return left + ((right-left-128)//4)*2 + site%2, top + ((bottom-top-128)//4)*2 + site//2


def original(name, role, fault=""):
    x0,y0=coordinate(name)
    for y in range(H):
        for x in range(W):
            u,v=x-x0,y-y0
            if not (0<=u<=126 and 0<=v<=126 and (u|v)%2==0):
                # Significant non-G_R signal and source-dependent patterns.
                yield 0 if (x,y)==(0,0) else 470+(19*x*y+41*y+170*x+29*len(role))%3600
                continue
            i,j=u//2,v//2
            dark=257+(i*17+j*31+i*j)%199
            signal=1400+(i*101+j*13+i*j*37)%1313
            ratio=(94,84,71,58,44,31,18,9)[i//8]
            variation=(i*j+11*i+13*j)%9-4
            if fault=="clipped" and (i,j)==(42,3):
                yield WHITE
            elif role=="dark":
                yield dark
            elif role=="open":
                yield dark+signal
            elif fault=="below-dark" and i//8==6:
                yield dark-1
            else:
                yield dark+(signal*(ratio+variation)+50)//100


def pack(name, role, precision, order, fault=""):
    raw=list(original(name,role,fault))
    coded=encode_sof3(W,H,raw,precision) if precision else struct.pack(f"{order}{len(raw)}H",*raw)
    if fault=="missing-eoi":
        assert precision and coded.endswith(b"\xff\xd9")
        coded=coded[:-2]
    def f(kind,*values):
        code={1:"B",3:"H",4:"I",5:"II"}[kind]
        return kind,len(values),b"".join(struct.pack(order+code,*(v if isinstance(v,tuple) else (v,))) for v in values)
    def t(value):
        item=value.encode("ascii")+b"\0"
        return 2,len(item),item
    tags={
        254:f(4,0),256:f(4,W),257:f(4,H),258:f(3,precision or 16),259:f(3,7 if precision else 1),
        262:f(3,32803),270:t("Native synthetic M29 transmission"),271:t("SilverLab QA"),272:t("M29 source"),
        273:f(4,0),274:f(3,1 if name=="even" else 6),277:f(3,1),278:f(4,H),279:f(4,len(coded)),
        284:f(3,1),33421:f(3,2,2),33422:f(1,*CFA[name]),33434:f(5,(1,80)),33437:f(5,(5,2)),
        34855:f(3,160 if fault=="iso" else 125),37386:f(5,(6,1)),50706:f(1,1,4,0,0),50708:t("SilverLab M29 synthetic Bayer"),
        50710:f(1,0,1,2),50711:f(3,1),50713:f(3,2,2),50714:f(3,101,109,118,123),50717:f(4,WHITE),
        50718:f(5,(1,1),(1,1)),50727:f(5,(1,1),(1,1),(1,1)),
        50829:f(4,*AREA[name]),50935:f(5,(0,0 if fault=="unknown-nr" else 1)),
    }
    begin=8+6+12*len(tags)
    offset=begin+sum((len(v)+1)//2*2 for _,_,v in tags.values() if len(v)>4)
    tags[273]=f(4,offset)
    prefix=bytearray((b"II" if order=="<" else b"MM")+struct.pack(order+"HIH",42,8,len(tags)))
    payload=bytearray()
    for tag,(kind,size,value) in sorted(tags.items()):
        prefix+=struct.pack(order+"HHI",tag,kind,size)
        if len(value)<=4:
            prefix+=value.ljust(4,b"\0")
        else:
            prefix+=struct.pack(order+"I",begin+len(payload))
            payload.extend(value)
            if len(payload)%2:payload.append(0)
    assert len(prefix)+4+len(payload)==offset
    return bytes(prefix+bytes(4)+payload)+coded


def make(out):
    out.mkdir(parents=True,exist_ok=True)
    summaries={}
    for name in AREA:
        raw_words={}
        for role in ("negative","open","dark"):
            stem=f"m29-{name}-{role}"
            for encoding,precision in (("plain",0),("sof12",12),("sof16",16)):
                order=">" if (precision==12) != (role=="open") else "<"
                filename=f"{stem}-{encoding}.dng"
                payload=pack(name,role,precision,order)
                (out/filename).write_bytes(payload)
                if not precision:
                    at,codes=read_finished(out/filename)
                    assert at==coordinate(name)
                    raw_words[role]=codes
                    (out/f"{stem}-gr.u16").write_bytes(struct.pack("<4096H",*codes))
        for label,role,precision in (("missing-eoi","dark",12),("unknown-nr","dark",12),
                                      ("iso","open",16),("clipped","negative",16),("below-dark","negative",12)):
            (out/f"m29-{name}-{label}.dng").write_bytes(pack(name,role,precision,">",fault=label))
        with localcontext() as c:
            c.prec=70
            bands=[]
            for k in range(8):
                ids=[i for i in range(4096) if i%64//8==k]
                n,o,b=[Decimal(sum(raw_words[role][i] for i in ids))/512
                       for role in ("negative","open","dark")]
                transmission=(n-b)/(o-b)
                bands.append(dict(index=k+1,x=coordinate(name)[0]+16*k,signal=str(n-b),opened=str(o-b),
                                  transmission=str(transmission),density=str(-transmission.log10())))
        summaries[name]={"origin":coordinate(name),"bands":bands}
    hashes={p.name:hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(out.glob("m29-*.dng"))}
    (out/"m29-oracle.json").write_text(json.dumps({"cases":summaries,"original_sha256":hashes},
                                               indent=2,sort_keys=True)+"\n")


if __name__=="__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output",type=Path)
    make(parser.parse_args().output)
