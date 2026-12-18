"""Apple-compatible, synthetic DNGs for independent C08 panel checks."""
import argparse
import hashlib
import json
from pathlib import Path
import struct

from ios_sof3_fixture import assemble, existing_bayer, tiff_tag
from slanted_edge import sfr
from slanted_edge_fixture import edge

MODES=("vertical","sharp","black","flat")
W,H=387,345
TOP,LEFT,BOTTOM,RIGHT=4,6,341,383
SIDE=128
WHITE=4095
BLACK=(17,29,37,43)
X0=LEFT+(((RIGHT-LEFT-2*SIDE)//2)&~1)
Y0=TOP+(((BOTTOM-TOP-2*SIDE)//2)&~1)


def make(mode):
    if mode not in MODES:
        raise ValueError(mode)
    horizontal=mode=="sharp"
    exif=6 if mode in ("sharp","black") else 1
    cfa=(2,1,1,0) if horizontal else (0,1,1,2)
    site=next(i for i in range(4) if cfa[i]==1 and 0 in cfa[i//2*2:i//2*2+2])
    sample_x,sample_y=X0+site%2,Y0+site//2
    if horizontal:
        p=edge(w=SIDE,h=SIDE,angle=94.8,sigx=.31,sigy=.39,phase=.22,fall=True)
    else:
        p=edge(w=SIDE,h=SIDE,angle=5.1,phase=.04,defect="flat" if mode=="flat" else None)
    codes=[round(x*WHITE/65535) for x in struct.unpack(">"+"H"*(SIDE*SIDE),p[-2*SIDE*SIDE:])]
    if mode=="black":
        codes[SIDE*13+19]=BLACK[site]
    # Distinct other sites make a mixed G/demosaiced output observably wrong,
    # and give the native Apple preview a real, nonuniform full-frame raster.
    native=[0]*(W*H)
    for y in range(H):
        for x in range(W):
            phase=(y%2)*2+x%2
            native[y*W+x]=281+(41*x+17*y+5*x*y+19*phase)%2101
    for j,q in enumerate(codes):
        y,x=divmod(j,SIDE)
        native[(sample_y+2*y)*W+sample_x+2*x]=q

    _,_,fields,_=existing_bayer()
    fields.update({
        256:tiff_tag(4,W),257:tiff_tag(4,H),258:tiff_tag(3,16),259:tiff_tag(3,1),
        274:tiff_tag(3,exif),278:tiff_tag(4,H),33422:(1,4,bytes(cfa)),
        50714:tiff_tag(3,*BLACK),50717:tiff_tag(4,WHITE),50829:tiff_tag(4,TOP,LEFT,BOTTOM,RIGHT),
        50935:(5,1,struct.pack("<II",0,1))
    })
    raw=assemble(fields,[struct.pack("<"+"H"*len(native),*native)])
    report={"originalSHA256":hashlib.sha256(raw).hexdigest(),
            "activeWordSHA256":hashlib.sha256(struct.pack(">"+"H"*len(codes),*codes)).hexdigest(),
            "nativeRender":[333,371] if exif==6 else [371,333]}
    if mode in ("black","flat"):
        visible={"panel":"visible","state":"refused","reason":"levels" if mode=="black" else "contrast"}
    else:
        image=[[q/WHITE for q in codes[i:i+SIDE]] for i in range(0,len(codes),SIDE)]
        axis="near_horizontal" if horizontal else "near_vertical"
        measured=sfr(image,axis)
        fit=measured["edge_fit"]
        visible={"panel":"visible","state":"ready","axis":axis,"angle":fit["angle_from_axis_deg"],
                 "normal":fit["normal_xy_dark_to_bright"],"phases":fit["phase_counts"],
                 "max":measured["usable_max_cycles_per_pixel"],"curve":[r[1] for r in measured["curve"]],
                 "sfr50":measured["mtf50"]["cycles_per_pixel"],"sfr10":measured["mtf10"]["cycles_per_pixel"],
                 "roi":{"xy":[X0,Y0],"sample":[sample_x,sample_y],"index":site,
                        "width":SIDE,"height":SIDE,"white":WHITE,"black":BLACK[site]}}
    report["visible"]=visible
    return raw,report


def verify(oracle,visible,owned,name):
    expected=oracle[name]
    assert expected["originalSHA256"]==owned.strip()
    t=expected["visible"]
    assert visible.keys()==t.keys()
    for key in ("panel","state","reason","axis","phases","max","roi"):
        if key in t:
            assert visible[key]==t[key],(name,key,visible[key],t[key])
    if t["state"]=="ready":
        assert abs(visible["angle"]-t["angle"])<=1e-6
        assert len(visible["normal"])==2 and max(abs(a-b) for a,b in zip(visible["normal"],t["normal"]))<=1e-6
        assert len(visible["curve"])==len(t["curve"])==251
        assert max(abs(a-b) for a,b in zip(visible["curve"],t["curve"]))<=1e-6
        for key in ("sfr50","sfr10"):
            a,b=visible[key],t[key]
            assert (a is None)==(b is None)
            if a is not None:
                assert abs(a-b)<=5e-6,(name,key,a,b)
    return expected["nativeRender"]


def main():
    p=argparse.ArgumentParser(description=__doc__)
    c=p.add_subparsers(dest="command",required=True)
    c.add_parser("fixtures").add_argument("folder",type=Path)
    proof=c.add_parser("verify")
    for key in ("oracle","visible","owned"):
        proof.add_argument(key,type=Path)
    proof.add_argument("mode",choices=MODES)
    args=p.parse_args()
    if args.command=="fixtures":
        out={}
        for mode in MODES:
            data,out[mode]=make(mode)
            with (args.folder/f"sl-m18-{mode}.dng").open("xb") as f:
                f.write(data)
        with (args.folder/"sl-m18-oracle.json").open("x") as f:
            json.dump(out,f,sort_keys=True)
    else:
        size=verify(json.loads(args.oracle.read_text()),json.loads(args.visible.read_text()),
                    args.owned.read_text(),args.mode)
        print(args.mode,"exact Files SHA and visible C08 expected outcome; native rendered target",*size)


if __name__=="__main__":
    main()
