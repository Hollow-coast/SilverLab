"""Synthetic field geometry; not a lens chart or a device measurement."""
import argparse
import hashlib
import json
import math
from pathlib import Path
import struct

# Reuse the reviewed test-only forward encoder/serialization, not the app's reader.
import android_lossless_sfr_fixture as dng
from slanted_edge import sfr, Invalid

W,H=1255,1101
T,L,B,R=4,6,1091,1247
S,WHITE=128,65535
BLACK=(80,91,102,119)
# BGGR puts G_R at relative sample (0,1), distinguishing the four CFA sites.
CFA=(2,1,1,0)
SITE_X,SITE_Y=0,1
ROWS=61


def actual_origin(a0,n,q):
    if a0%2 or n<256 or q not in (2,4,6):
        return None
    d=n*q
    if not 8*S<=d<=8*(n-S):
        return None
    return a0+((d//8-S)&~1)


def digest(b):
    return hashlib.sha256(b).hexdigest()


def patterned_codes(angle,sigma,phase,variant):
    co,si=math.cos(math.radians(angle)),math.sin(math.radians(angle))
    offset=[co*(i/6-5/12)+si*(j/6-5/12) for j in range(6) for i in range(6)]
    scale=math.sqrt(2)*sigma
    def es(d):
        return sum(.5+.5*math.erf((d+x)/scale) for x in offset)/len(offset)
    for y in range(S):
        for x in range(S):
            d=(x-63.5)*co+(y-63.5)*si-phase
            if variant=="double":
                v=.22+.21*es(d+17)+.20*es(d-18)
            else:
                v=.23+.38*es(d)
            if variant=="clip" and x==40 and y==34:
                yield WHITE
            else:
                yield round(v*WHITE)


def tags_for(orientation, compression, right=R):
    t={}
    def v(tag,kind,*values):
        fmt={1:"B",3:"H",4:"I",5:"I",10:"i"}[kind]
        t[tag]=(kind,len(values)//2 if kind in (5,10) else len(values),
                struct.pack("<"+fmt*len(values),*values))
    def text(tag,raw):
        raw=raw.encode("ascii")+b"\0"
        t[tag]=2,len(raw),raw
    v(254,4,0);v(256,4,W);v(257,4,H);v(258,3,16);v(259,3,compression);v(262,3,32803)
    v(274,3,orientation);v(277,3,1);v(278,4,ROWS);v(284,3,1)
    v(33421,3,2,2);v(33422,1,*CFA);v(50706,1,1,4,0,0);v(50707,1,1,1,0,0)
    v(50710,1,0,1,2);v(50711,3,1)
    v(50713,3,2,2);v(50714,3,*BLACK);v(50717,4,WHITE)
    v(50721,10,32406,10000,-15372,10000,-4986,10000,-9689,10000,18758,10000,
      415,10000,557,10000,-2040,10000,10570,10000)
    v(50728,5,1,1,1,1,1,1);v(50778,3,21);v(50829,4,T,L,B,right);v(50935,5,0,1)
    text(271,"Synthetic QA");text(272,"M25 controlled field geometry");text(50708,"M25 mathematical CFA")
    return t


def main(out):
    plan={
        (4,4):(5.2,.85,.18,"center"),
        (2,2):(4.6,1.43,-.26,"off-axis"),
        (6,6):(95.3,.34,.16,"sharp"),
        (4,2):(5.5,.87,.14,"double"),
        (6,4):(6.7,.93,-.12,"clip"),
    }
    plane=[[19997+(x%2)*3410+(y%2)*4919+((x*3+y*5)%23) if x%2 or not y%2 else 18000
            for x in range(W)] for y in range(H)]
    fields={}
    for ey in (2,4,6):
        for ex in (2,4,6):
            x,y=actual_origin(L,R-L,ex),actual_origin(T,B-T,ey)
            assert x is not None and y is not None
            xs,ys=x+SITE_X,y+SITE_Y
            mode=plan.get((ex,ey))
            label=f"{ex}-{ey}"
            if mode:
                angle,sigma,phase,variant=mode
                numerics=list(patterned_codes(angle,sigma,phase,variant))
                for j,q in enumerate(numerics):
                    row,col=divmod(j,S)
                    plane[ys+2*row][xs+2*col]=q
            else:
                angle,variant=5,"flat"
                numerics=[18000]*(S*S)
            field=dict(anchor=[ex,ey],actualOrigin=[x,y],firstG_R=[xs,ys],
                       normalizedCenter=[(x+S-L)/(R-L),(y+S-T)/(B-T)],truth=variant,
                       roiSHA=digest(dng.pack16(numerics)))
            fields[label]=field
    for label,field in fields.items():
        xs,ys=field["firstG_R"]
        raw=[plane[ys+2*j][xs+2*i] for j in range(S) for i in range(S)]
        b=dng.pack16(raw)
        assert digest(b)==field["roiSHA"]
        (out/f"m25-{label}.pgm").write_bytes(f"P5\n{S} {S}\n{WHITE}\n".encode()+b)
        if any(q>=WHITE or q<=BLACK[2] for q in raw):
            field["refusal"]="levels"
            continue
        vals=[[q/WHITE for q in raw[i:i+S]] for i in range(0,len(raw),S)]
        attempts={}
        for axis in ("near_vertical","near_horizontal"):
            try: attempts[axis]=sfr(vals,axis)
            except Invalid as exc: attempts[axis]=str(exc)
        valid={a:r for a,r in attempts.items() if isinstance(r,dict)}
        if field["truth"] in ("center","off-axis","sharp"):
            assert len(valid)==1,(label,attempts.keys())
            field["reference"]=next(iter(valid.values()))
        else:
            assert not valid,(label,attempts)
            field["refusals"]=attempts

    dng.W=W  # Width of the synthetic strips for the test-only forward encoder.
    strips=[plane[y:y+ROWS] for y in range(0,H,ROWS)]
    packed=[dng.pack16([q for row in strip for q in row],"<") for strip in strips]
    lossless=[dng.near_bits(strip,16,4)[0] for strip in strips]
    files={}
    for label,ori,compression,body in (
            ("plain-o1",1,1,packed),("plain-o6",6,1,packed),("plain-o8",8,1,packed),
            ("wire-o6",6,7,lossless)):
        payload=dng.tiff_strips("<",tags_for(ori,compression),body)
        filename=f"m25-field-{label}.dng"
        (out/filename).write_bytes(payload)
        files[label]=dict(filename=filename,sha=digest(payload),orientation=ori,compression=compression)
    limited=dng.tiff_strips("<",tags_for(6,1,right=L+511),packed)
    limited_name="m25-field-limited-511-o6.dng"
    (out/limited_name).write_bytes(limited)
    active=dng.pack16([q for row in plane[T:B] for q in row[L:R]],"<")
    (out/"m25-active.u16le").write_bytes(active)
    assert actual_origin(6,511,2) is None and actual_origin(6,511,6) is None
    assert (actual_origin(6,512,2),actual_origin(6,512,6))==(6,262)
    assert actual_origin(6,512,6)+256==6+512
    assert (actual_origin(6,513,2),actual_origin(6,513,6))==(6,262)
    assert actual_origin(3,512,2) is None and actual_origin(6,512,7) is None
    assert actual_origin(6,32768,6)==24454
    print("Geometry checks: quarter both exact minimum 512/511 reject, centre 256/255, odd span, even offset, strict last pixel, valid high span")
    assert actual_origin(4,255,4) is None and actual_origin(4,256,4)==4
    assert fields["4-4"]["actualOrigin"]==[L+(((R-L-256)//2)&~1),T+(((B-T-256)//2)&~1)]
    result=dict(synthetic_only=True,width=W,height=H,area=[T,L,B,R],pixel_origin="stored top-left; x right y down",
        white=WHITE,black=list(BLACK),firstSite="G_R",cfa="BGGR",rowsPerStrip=ROWS,activeSHA=digest(active),
        limited=dict(filename=limited_name,sha=digest(limited),area=[T,L,B,L+511],refuses="left/right quarters"),
        activeWords=len(active)//2,files=files,fields=fields)
    (out/"m25-oracle.json").write_text(json.dumps(result,indent=2)+"\n")
    for i,f in fields.items():
        r=f.get("reference")
        print(i,f["actualOrigin"],f["firstG_R"],f["truth"],
              (r["mtf50"]["cycles_per_pixel"],r["mtf10"]["cycles_per_pixel"]) if r else f.get("refusal",f.get("refusals")))


if __name__=="__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output",type=Path,help="new directory for synthetic DNG and C08 references")
    args=parser.parse_args()
    args.output.mkdir(parents=True,exist_ok=False)
    main(args.output)
