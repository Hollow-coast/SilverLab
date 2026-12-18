"""Synthetic only: pack analytic C08 samples into G_R of a native Bayer DNG."""
import argparse
import hashlib
import json
import math
from pathlib import Path
import struct

from ios_sof3_fixture import encode_sof3
from slanted_edge import sfr, Invalid
from slanted_edge_fixture import edge, mtf_cross

W, H = 358, 370
ACTIVE = (2, 4, 366, 354)  # top, left, bottom, right, all in raw mosaic axes
SIDE = 128
WHITE = 65535
BLACK = (768, 896, 1024, 1280)
LAYOUTS = {"RGGB": (0,1,1,2), "GRBG": (1,0,2,1), "GBRG": (1,2,0,1), "BGGR": (2,1,1,0)}


def expected_origin(area=ACTIVE):
    t,l,b,r = area
    return l+(((r-l-2*SIDE)//2)&~1), t+(((b-t-2*SIDE)//2)&~1)


def bayer(codes, layout="RGGB", orientation=1, order="<", invalid=None):
    tags = {}
    def t(tag,kind,*v):
        fmt={1:"B",3:"H",4:"I",5:"I",10:"i"}[kind]
        count=len(v)//2 if kind in (5,10) else len(v)
        tags[tag]=(kind,count,struct.pack(order+fmt*len(v),*v))
    def text(tag,name):
        s=name.encode("ascii")+b"\0"
        tags[tag]=(2,len(s),s)
    area=(2,4,230,230) if invalid=="small" else ACTIVE
    if invalid=="odd-origin":
        area=(3,4,366,354)
    x,y=expected_origin()  # even when testing an unsupported declared area
    colours=LAYOUTS[layout]
    i=next(j for j in range(4) if colours[j]==1 and 0 in colours[j//2*2:j//2*2+2])
    sx,sy=i%2,i//2
    # Put different values into all other CFA positions so mixing sites,
    # wrapping rows, choosing G1 instead of G_R all fail the digest.
    plane=[4000+(k%W%2)*1431+(k//W%2)*2831+(k%19) for k in range(W*H)]
    for index,v in enumerate(codes):
        row,col=divmod(index,SIDE)
        plane[(y+sy+2*row)*W+x+sx+2*col]=v
    payload=encode_sof3(W,H,plane,16) if invalid=="compressed" else struct.pack(order+"H"*len(plane),*plane)
    t(254,4,0);t(256,4,W);t(257,4,H);t(258,3,16);t(259,3,7 if invalid=="compressed" else 1)
    t(262,3,32803);t(273,4,0);t(274,3,orientation);t(277,3,1);t(278,4,H);t(279,4,len(payload))
    t(284,3,1);t(33421,3,2,2);t(33422,1,*colours);t(50706,1,1,4,0,0);t(50707,1,1,1,0,0)
    t(50710,1,0,1,2);t(50711,3,1);t(50713,3,2,2);t(50714,3,*BLACK)
    if invalid!="missing-white":t(50717,4,WHITE)
    t(50721,10,32406,10000,-15372,10000,-4986,10000,-9689,10000,18758,10000,
      415,10000,557,10000,-2040,10000,10570,10000)
    t(50728,5,1,1,1,1,1,1);t(50778,3,21);t(50829,4,*area)
    if invalid!="nr-absent":
        t(50935,5,1 if invalid=="nr-applied" else 0,0 if invalid=="nr-unknown" else 1)
    if invalid=="nr-malformed":t(50935,3,0)
    if invalid=="lrl":t(50734,5,9,10)
    if invalid=="interleave":t(50975,4,2)
    if invalid=="scale":t(50718,5,3,2,1,1)
    if invalid=="opcode":t(51008,1,0,0,0,0)
    if invalid=="sequence":t(52548,1,1)
    if invalid=="enhance":text(51182,"Synthetic enhanced marker")
    text(271,"Synthetic QA")
    text(272,"M17 ProRAW control" if invalid=="pro" else "M17 synthetic Bayer")
    text(50708,"M17 synthetic native sensor")
    start=8+2+12*len(tags)+4
    data0=start+sum((len(v[2])+1)//2*2 for v in tags.values() if len(v[2])>4)
    t(273,4,data0)
    root=bytearray((b"II" if order=="<" else b"MM")+struct.pack(order+"HIH",42,8,len(tags)))
    extra=bytearray()
    for tag,(ty,num,value) in sorted(tags.items()):
        root.extend(struct.pack(order+"HHI",tag,ty,num))
        if len(value)<=4:root.extend(value.ljust(4,b"\0"))
        else:
            root.extend(struct.pack(order+"I",start+len(extra)))
            extra.extend(value)
            if len(extra)%2:extra.append(0)
    root.extend(bytes(4));root.extend(extra)
    assert len(root)==data0
    root.extend(payload)
    return bytes(root),dict(origin=[x,y],sample=[x+sx,y+sy],index=i,cfa=layout,exif=orientation,
                           width=SIDE,height=SIDE,white=WHITE,black=BLACK[i])


def make(out):
    out.mkdir(parents=True,exist_ok=True)
    cases = {}
    patterns=list(LAYOUTS)
    schedule = []
    for j,pattern in enumerate(patterns):
        for k,ori in enumerate((1,6,8)):
            horizontal=(j+k)%2==1
            angle=94.8 if horizontal else 5.1
            schedule.append((f"{pattern.lower()}-o{ori}",pattern,ori,"<" if (j+k)%2 else ">",
                             dict(angle=angle,phase=(-.2,.04,.22)[k],fall=j%2==1),
                             None,None))
    schedule.extend([
        ("sharp","RGGB",6,"<",dict(angle=4.5,sigx=.31,sigy=.39),None,None),
        ("reduced-band","RGGB",6,"<",dict(angle=5.1),None,None),
        ("flat","RGGB",1,"<",dict(defect="flat"),None,"contrast"),
        ("straight","RGGB",1,"<",dict(angle=0),None,"angle"),
        ("too-tilted","RGGB",1,"<",dict(angle=14),None,"rejected"),
        ("secondary-edge","RGGB",1,"<",dict(defect="double"),None,"rejected"),
        ("clip","RGGB",6,"<",dict(defect="clip"),None,"levels"),
        ("black","RGGB",1,"<",{},None,"levels"),
    ])
    for kind in ("lrl","nr-absent","nr-applied","nr-unknown","nr-malformed","interleave","scale",
                 "opcode","sequence","enhance","compressed","pro","odd-origin","missing-white","small"):
        schedule.append((kind,"RGGB",1,"<",{},kind,"size" if kind=="small" else "source"))
    for name,layout,orient,order,kwargs,invalid,denied in schedule:
        original=edge(w=SIDE,h=SIDE,**kwargs)[-2*SIDE*SIDE:]
        codes=list(struct.unpack(">"+"H"*(SIDE*SIDE),original))
        if name=="black": codes[-1]=BLACK[1]
        if name=="reduced-band":
            # Bounded coherent light-side ripple: a numerical gate control,
            # not an optical PSF or a measured halo.
            q=math.radians(kwargs["angle"])
            nx,ny=math.cos(q),math.sin(q)
            for j in range(len(codes)):
                dy,dx=divmod(j,SIDE)
                d=nx*(dx-63.5)+ny*(dy-63.5)-.1
                codes[j]=round(codes[j]+WHITE*.014*math.exp(-.5*((d-5.8)/.81)**2))
        data,r=bayer(codes,layout,orient,order,invalid)
        (out/f"{name}.dng").write_bytes(data)
        if denied:
            cases[name]={"classification":denied}
            continue
        wire=struct.pack(">"+"H"*len(codes),*codes)
        p5=f"P5\n{SIDE} {SIDE}\n{WHITE}\n".encode()+wire
        (out/f"{name}.pgm").write_bytes(p5)
        rows=[[v/WHITE for v in codes[i:i+SIDE]] for i in range(0,len(codes),SIDE)]
        horizontal=kwargs.get("angle",5)>45
        axis="near_horizontal" if horizontal else "near_vertical"
        report=sfr(rows,axis)
        try:
            sfr(rows,"near_vertical" if horizontal else "near_horizontal")
        except Invalid:
            pass
        else:
            raise AssertionError("canonical independent synthetic edge is direction-ambiguous")
        angle=kwargs.get("angle",5)
        sx=kwargs.get("sigx",.84)
        sy=kwargs.get("sigy",1.31)
        cases[name]={"classification":"ready","roi":r,"wordSHA":hashlib.sha256(wire).hexdigest(),
                     "reference":report,"truth50":None if name=="reduced-band" else mtf_cross(.5,angle,sx,sy),
                     "truth10":None if name=="reduced-band" else mtf_cross(.1,angle,sx,sy)}
    (out/"oracle.json").write_text(json.dumps(cases,indent=2))


if __name__=="__main__":
    p=argparse.ArgumentParser(description=__doc__);p.add_argument("folder",type=Path)
    make(p.parse_args().folder)
