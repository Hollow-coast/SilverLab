"""Build an asymmetric native Bayer QA card and verify absolute SLD1 coordinates."""
from argparse import ArgumentParser
import json
from pathlib import Path
import statistics
import struct

from hp5_fixture import BLACK, H, W, WHITE, make
from negative_wire import MAX_PIXELS, decode

ORIENTATION={
    1:lambda x,y:(x,y),2:lambda x,y:(1-x,y),3:lambda x,y:(1-x,1-y),4:lambda x,y:(x,1-y),
    5:lambda x,y:(y,x),6:lambda x,y:(1-y,x),7:lambda x,y:(1-y,1-x),8:lambda x,y:(y,1-x),
}


def fixture(path,orientation):
    data=make((1,25),False)
    if data[:4]!=b"II*\0":raise ValueError("unexpected Bayer fixture header")
    start=struct.unpack_from("<I",data,4)[0]
    tags={}
    for i in range(struct.unpack_from("<H",data,start)[0]):
        at=start+2+12*i
        tag,kind,count,value=struct.unpack_from("<HHII",data,at)
        tags[tag]=(at,kind,count,value)
    orient,kind,count,_=tags[274]
    if (kind,count)!=(3,1):raise ValueError("unexpected TIFF orientation entry")
    struct.pack_into("<H",data,orient+8,orientation)
    _,kind,count,pixels=tags[273]
    if (kind,count)!=(4,1) or pixels+W*H*2!=len(data):raise ValueError("expected a single uncompressed raster")
    row=struct.Struct("<"+"H"*W)
    for y in range(H):
        v=(y+.5)/H
        out=[]
        for x in range(W):
            u=(x+.5)/W
            # Neutral broadband scene in a synthetic Bayer mosaic; the two
            # off-axis plateaus differ from the local continuous background.
            p=0.16+0.15*u+0.05*v
            if abs(u-.16)<.045 and abs(v-.18)<.045:p=.76
            if abs(u-.81)<.045 and abs(v-.81)<.045:p=.017
            out.append(round(BLACK+(WHITE-BLACK)*p))
        row.pack_into(data,pixels+2*W*y,*out)
    with path.open("xb") as o:o.write(data)


def inspect(path,orientation):
    if path.stat().st_size>64+2*MAX_PIXELS:raise ValueError("archive exceeds bound")
    w,h,t,ev,codes=decode(path.read_bytes())
    if (w,h)!=((W,H) if orientation<5 else (H,W)):raise ValueError("wrong oriented shape")
    if (t,ev)!=(875,-333):raise ValueError("wrong exposure/development smoke parameters")

    def patch(u,v,mirrored_y):
        x,y=ORIENTATION[orientation](u,v)
        if mirrored_y:y=1-y
        ix,iy=int(x*w),int(y*h)
        q=statistics.median(struct.unpack_from("<H",codes,2*((iy+dy)*w+ix+dx))[0]
                            for dy in (-2,-1,0,1,2) for dx in (-2,-1,0,1,2))
        return 4*q/65535

    def pair(mirror):
        return (patch(.16,.18,mirror)-patch(.27,.18,mirror),
                patch(.81,.81,mirror)-patch(.92,.81,mirror))

    d,mirrored=pair(False),pair(True)
    if not (d[0]>.25 and d[1]<-.25) or (mirrored[0]>.25 and mirrored[1]<-.25):
        raise ValueError("absolute SLD1 D-76 density marks missing or reversed")
    return dict(width=w,height=h,orientation=orientation,stored_D_delta=d,wrong_y_D_delta=mirrored,
                centimin=t,milli_ev=ev)


def main():
    p=ArgumentParser(description=__doc__)
    p.add_argument("mode",choices=("fixture","inspect"))
    p.add_argument("path",type=Path)
    p.add_argument("orientation",type=int,choices=ORIENTATION)
    a=p.parse_args()
    if a.mode=="fixture":fixture(a.path,a.orientation)
    else:print(json.dumps(inspect(a.path,a.orientation),sort_keys=True))


if __name__=="__main__":
    main()
