"""Synthetic native Bayer quarter-field tests; no equipment measurements."""
import argparse
from array import array
from fractions import Fraction
import hashlib
import json
import math
from pathlib import Path
import struct
import sys
import uuid

from ios_sof3_fixture import assemble, encode_sof3, existing_bayer, tiff_tag
from slanted_edge import Invalid, sfr

FIELDS = ("topLeft","top","topRight","left","center","right","bottomLeft","bottom","bottomRight")
S = 128


def u16(words):
    result = array("H", words)
    if sys.byteorder != "little":
        result.byteswap()
    return result.tobytes()


def sha(data):
    return hashlib.sha256(data).hexdigest()


def bound(start, end, numerator):
    ideal = start + Fraction((end-start)*numerator, 4)
    if ideal-S < start or ideal+S > end:
        return None
    # Greatest even origin <= ideal minus half-width, independent of EXIF.
    return 2*math.floor((ideal-S)/2)


def edge_codes(white, angle, sigma, phase):
    cosine,sine = math.cos(math.radians(angle)),math.sin(math.radians(angle))
    pixel = [(cosine*(i+.5-4)+sine*(j+.5-4))/8 for j in range(8) for i in range(8)]
    divisor = math.sqrt(2)*sigma
    for j in range(S*S):
        y,x = divmod(j,S)
        d = (x-63.5)*cosine + (y-63.5)*sine - phase
        v = sum(math.erf((d+t)/divisor) for t in pixel)/len(pixel)
        yield round(white*(.24+.195*(1+v)))


def make(directory):
    directory.mkdir(parents=True, exist_ok=True)
    report={}
    for stem,depth,cfa,aw,ah,has_edge in (
            ("field12",12,(0,1,1,2),1207,1105,True),
            ("field16",16,(2,1,1,0),1207,1105,True),
            ("overlap",12,(1,2,0,1),512,512,False),
            ("narrow",12,(1,0,2,1),511,512,False),
            ("center-min",12,(0,1,1,2),256,256,False),
            ("center-short",12,(0,1,1,2),255,256,False)):
        left,top=6,4
        right,bottom=left+aw,top+ah
        w,h=right+8,bottom+6
        white=(1<<depth)-1
        black=[round(white*q) for q in (.013,.02,.024,.029)]
        gr=next(i for i in range(4) if cfa[i]==1 and 0 in cfa[(i//2)*2:(i//2)*2+2])
        geom={}
        for j,key in enumerate(FIELDS):
            x,y=bound(left,right,j%3+1),bound(top,bottom,j//3+1)
            geom[key]=None if x is None or y is None else (x,y,x+gr%2,y+gr//2)
        def base(x,y):
            i=(y%2)*2+x%2
            if has_edge and i==gr: return round(white*.22)
            if not has_edge and i==gr: return round(white*.28) + (3*x+5*y)%11
            return round(white*(.14+.27*((3*x+5*y+x*y+17*i)%211)/210))
        codes=array("H",(base(x,y) for y in range(h) for x in range(w)))
        if depth==16:
            codes[0]=0
        if has_edge:
            for key,angle,sigma,phase in (("topLeft",5.25,1.23,-.18),("center",4.45,.89,.11),
                                          ("bottomRight",94.9,.31,-.03)):
                _,_,sx,sy=geom[key]
                for j,c in enumerate(edge_codes(white,angle,sigma,phase)):
                    a,b=divmod(j,S)
                    codes[(sy+2*a)*w+sx+2*b]=c
            _,_,sx,sy=geom["right"]
            codes[(sy+48)*w+sx+84]=white
        _,_,tags,_=existing_bayer()
        tags.update({256:tiff_tag(4,w),257:tiff_tag(4,h),278:tiff_tag(4,h),
                     33422:(1,4,bytes(cfa)),50714:tiff_tag(3,*black),50717:tiff_tag(4,white),
                     50829:tiff_tag(4,top,left,bottom,right),50935:(5,1,struct.pack("<II",0,1))})
        full={}
        for field,pos in geom.items():
            if pos is None:
                full[field]={"refusal":"size"}
                continue
            x,y,sx,sy=pos
            pixels=[codes[(sy+2*j)*w+sx+2*i] for j in range(S) for i in range(S)]
            raw=u16(pixels)
            (directory/f"m26-{stem}-{field}.u16").write_bytes(raw)
            common=dict(xy=[x,y],sample=[sx,sy],cfa=gr,black=black[gr],white=white,
                        center=[x+S,y+S],relative=[[x+S-left,aw],[y+S-top,ah]],roi_sha=sha(raw))
            if any(q<=black[gr] or q>=white for q in pixels):
                common["refusal"]="levels"
            elif has_edge and field in ("topLeft","center","bottomRight"):
                rows=[[q/white for q in pixels[i:i+S]] for i in range(0,len(pixels),S)]
                common["reference"]=sfr(rows,"near_horizontal" if field=="bottomRight" else "near_vertical")
            else:
                if has_edge:
                    rows=[[q/white for q in pixels[i:i+S]] for i in range(0,len(pixels),S)]
                    for axis in ("near_horizontal","near_vertical"):
                        try: sfr(rows,axis)
                        except Invalid: pass
                        else: raise AssertionError((field,"unexpected response"))
                common["refusal"]="contrast"
            full[field]=common
        active=u16(codes[y*w+x] for y in range(top,bottom) for x in range(left,right))
        (directory/f"m26-{stem}-active.u16").write_bytes(active)
        jpeg=encode_sof3(w,h,codes,depth)
        uncompressed=u16(codes)
        plan=[(stem+"-wire",6 if depth==12 else 8,7,jpeg,False),
              (stem+"-plain",1,1,uncompressed,False)]
        if stem=="field12":
            plan += [("wire12",6,7,jpeg,False),("plain-o8",8,1,uncompressed,False),
                     ("field12-plain-o6",6,1,uncompressed,False),
                     ("no-eoi12",6,7,jpeg[:-2],False),("nr00-12",6,7,jpeg,True)]
        for name,ori,compression,body,unknown in plan:
            t=dict(tags)
            t.update({258:tiff_tag(3,depth if compression==7 else 16),259:tiff_tag(3,compression),
                      274:tiff_tag(3,ori)})
            if unknown: t[50935]=(5,1,struct.pack("<II",0,0))
            blob=assemble(t,[body])
            (directory/f"m26-{name}.dng").write_bytes(blob)
            # Core Image crops optical margins and puts raw EXIF on the photo.
            # The host verifies the observed full-frame shape separately.
            report[name]=dict(stem=stem,sha256=sha(blob),orientation=ori,storage=compression,
                              native_shape=[w,h],area=[top,left,bottom,right],active_sha=sha(active),
                              bank_writes=S*S*sum(p is not None for p in geom.values()) if compression==7 and not unknown else 0,
                              status="storage" if name=="no-eoi12" else "source" if unknown else "ready",
                              fields=full)
    (directory/"m26-oracle.json").write_text(json.dumps(report,sort_keys=True,indent=2)+"\n")


def verify(e, receipt, o, mode, field):
    assert e["status"]=="ready" and receipt["mode"]==mode and receipt["state"]=="imported"
    assert receipt["sha256"]==e["sha256"]
    assert str(uuid.UUID(receipt["captureID"])).upper()==o["captureID"]==receipt["captureID"]
    assert o["field"]==field and o["panel"]=="visible" and o["state"]=="ready"
    assert str(uuid.UUID(o["request"])).upper()==o["request"]
    assert o["strictWalks"]==int(e["storage"]==7) and o["bankWrites"]==e["bank_writes"]
    f=e["fields"][field]
    assert o["roi"]==dict(xy=f["xy"],sample=f["sample"],index=f["cfa"],width=128,height=128,
                         white=f["white"],black=f["black"])
    assert o["center"]==f["center"] and o["relative"]==f["relative"]
    r=f["reference"]
    fit=r["edge_fit"]
    assert o["axis"]==fit["orientation"] and o["phases"]==fit["phase_counts"]
    assert abs(o["angle"]-fit["angle_from_axis_deg"])<=1e-8
    assert len(o["normal"])==2 and max(abs(x-y) for x,y in zip(o["normal"],fit["normal_xy_dark_to_bright"]))<=1e-8
    assert o["max"]==r["usable_max_cycles_per_pixel"]
    assert len(o["curve"])==len(r["curve"])==251
    delta=max(abs(a-b[1]) for a,b in zip(o["curve"],r["curve"]))
    assert delta<=1e-10
    for k in ("50","10"):
        expected=r["mtf"+k]["cycles_per_pixel"]
        actual=o["sfr"+k]
        assert (actual is None)==(expected is None)
        if actual is not None: assert abs(actual-expected)<=1e-10
    print("SwiftUI",mode,field,"sensor ROI",f["xy"],"max C08 delta",delta,
          "strict walks",o["strictWalks"],"bank writes",o["bankWrites"])


if __name__=="__main__":
    p=argparse.ArgumentParser(description=__doc__)
    subs=p.add_subparsers(dest="action",required=True)
    subs.add_parser("fixtures").add_argument("directory",type=Path)
    v=subs.add_parser("verify")
    v.add_argument("oracle",type=Path)
    v.add_argument("mode")
    v.add_argument("field")
    v.add_argument("receipt",type=Path)
    v.add_argument("observed",type=Path)
    a=p.parse_args()
    if a.action=="fixtures":
        make(a.directory)
    else:
        read=lambda path:json.loads(path.read_text())
        verify(read(a.oracle)[a.mode],read(a.receipt),read(a.observed),a.mode,a.field)
