"""Synthetic N/open/dark U16 DNG; independent read-back and Decimal-70 D(x)."""
import argparse
from decimal import Decimal, localcontext
import hashlib
import json
from pathlib import Path
import struct

W,H=199,205
AREA=(5,7,202,196)
WHITE=48_000
CFA=(0,1,1,2)
GR={(0,1,1,2):1,(1,0,2,1):0,(1,2,0,1):3,(2,1,1,0):2}


def geometry(area,cfa):
    top,left,bottom,right=area
    x=left+2*((right-left-128)//4)
    y=top+2*((bottom-top-128)//4)
    return x+GR[cfa]%2,y+GR[cfa]//2


def synthetic(role, x, y, area, cfa, flavor):
    top,left,bottom,right=area
    gx,gy=geometry(area,cfa)
    site=2*((y-top)%2)+(x-left)%2
    if site!=GR[cfa] or not gx<=x<gx+127 or not gy<=y<gy+127:
        # Any wrong CFA phase or native geometry is obviously wrong. Some
        # non-G_R pixels intentionally hit white but are not used.
        return WHITE if (x+3*y)%53==0 else 12000+700*site+(x*y+7*x+11*y)%313
    i,j=(x-gx)//2,(y-gy)//2
    band=i//8
    b=310+(3*j+11*i)%51+((i+j*i)%5)
    useful=8000+70*j+48*i+((3*j*i+37*i)%23)
    open_dn=b+useful
    if role=="dark":
        return b if flavor!="clip-dark" or (i,j)!=(10,50) else WHITE
    if role=="open":
        if flavor=="weak-open": return b+31
        if flavor=="clip-open" and (i,j)==(22,49): return WHITE
        return open_dn
    if flavor=="unity":
        return open_dn+(-3 if i%2 else 3)
    if flavor=="homogeneous":
        return b+useful//2
    if flavor=="high":
        return open_dn+1 if band==1 else b+(useful//2)
    if flavor=="zero":
        return b if band==2 else b+useful//2
    if flavor=="weak":
        return b+7 if band==0 else b+useful//2
    if flavor=="weak-open":
        return b+16
    if flavor=="clip" and (i,j)==(59,48):
        return WHITE
    ratio=(93,81,68,54,40,26,17,8)[band]
    if (i+j)%2==0:
        ratio-=3
    else:
        ratio+=3
    return b+(useful*ratio+50)//100


def write(path, role, *, order="<", area=AREA, cfa=CFA, flavor="", override=None):
    override=override or {}
    endian=b"II" if order=="<" else b"MM"
    rows=37 if order=="<" else 28
    counts=[2*W*min(rows,H-y) for y in range(0,H,rows)]
    sizes={1:1,2:1,3:2,4:4,5:8}
    def fld(kind,*values):
        if kind==2:
            payload=values[0].encode("ascii")+b"\0"
            return 2,len(payload),payload
        code={1:"B",3:"H",4:"I",5:"II"}[kind]
        payload=b"".join(struct.pack(order+code,*v) if isinstance(v,tuple)
                         else struct.pack(order+code,v) for v in values)
        return kind,len(values),payload
    exp={
        33434:fld(5,override.get("shutter",(1,80))),33437:fld(5,(5,2)),
        34850:fld(3,1),34855:fld(3,override.get("iso",125)),
        37386:fld(5,override.get("focal",(6,1))),41986:fld(3,override.get("mode",1)),
        41991:fld(3,0),42036:fld(2,override.get("lens","Synthetic fixed module")),
    }
    root={
        254:fld(4,0),256:fld(4,W),257:fld(4,H),258:fld(3,16),
        259:fld(3,override.get("compression",1)),262:fld(3,override.get("photometric",32803)),
        270:fld(2,override.get("comment","Synthetic transmission fixture")),
        271:fld(2,override.get("make","SilverLab QA")),272:fld(2,override.get("model","M27 measured-readout test camera")),
        273:fld(4,*([0]*len(counts))),277:fld(3,1),278:fld(4,rows),279:fld(4,*counts),
        284:fld(3,1),33421:fld(3,2,2),33422:fld(1,*cfa),34665:fld(4,0),
        50706:fld(1,1,4,0,0),50710:fld(1,0,1,2),50711:fld(3,1),
        50713:fld(3,2,2),50714:fld(3,*override.get("black",(400,407,411,419))),
        50717:fld(4,override.get("white",WHITE)),50718:fld(5,(1,1),(1,1)),
        50727:fld(5,*override.get("analog",((1,1),(1,1),(1,1)))),50829:fld(4,*area),
        50935:fld(5,override.get("nr",(0,1))),
        50708:fld(2,override.get("unique","SilverLab M27 synthetic")),
    }
    if override.get("orientation",6) is not None:
        root[274]=fld(3,override.get("orientation",6))
    if override.get("opcode"):
        root[51008]=fld(1,1)
    root[34665]=fld(4,8+6+12*len(root))
    meta=8+6+12*len(root)+6+12*len(exp)
    def serialize():
        ext=bytearray()
        def directory(d):
            result=bytearray(struct.pack(order+"H",len(d)))
            for tag,(kind,n,value) in sorted(d.items()):
                assert len(value)==n*sizes[kind]
                result+=struct.pack(order+"HHI",tag,kind,n)
                if len(value)>4:
                    result+=struct.pack(order+"I",meta+len(ext))
                    ext.extend(value)
                    if len(ext)%2: ext.append(0)
                else:
                    result+=value.ljust(4,b"\0")
            result+=bytes(4)
            return result
        a,b=directory(root),directory(exp)
        return bytes(a+b+ext)
    payload=serialize()
    pos=8+len(payload)
    strips=[]
    for n in counts: strips.append(pos); pos+=n
    root[273]=fld(4,*strips)
    body=[synthetic(role,x,y,area,cfa,flavor) for y in range(H) for x in range(W)]
    if override.get("outside"):
        body[0]=62_071  # distinct stored wrappers, no change to measured G_R sites
    blob=endian+struct.pack(order+"HI",42,8)+serialize()+struct.pack(order+f"{W*H}H",*body)
    path.write_bytes(blob[:-13] if override.get("truncated") else blob)


def read_finished(path):
    """Read TIFF payload independently; no Kotlin production reader or shape formulas of it."""
    b=path.read_bytes()
    order="<" if b[:2]==b"II" else ">"
    def u(fmt,offset): return struct.unpack_from(order+fmt,b,offset)
    magic,offset=u("HI",2)
    assert magic==42
    n,=u("H",offset)
    data={}
    for i in range(n):
        at=offset+2+12*i
        tag,kind,count=u("HHI",at)
        if kind not in (1,3,4): continue
        unit={1:1,3:2,4:4}[kind]
        p=at+8 if count*unit<=4 else u("I",at+8)[0]
        data[tag]=u(str(count)+{1:"B",3:"H",4:"I"}[kind],p)
    assert data[258]==(16,) and data[259]==(1,)
    width,height=data[256][0],data[257][0]
    rows=data[278][0]
    top,left,bottom,right=data[50829]
    cfa=data[33422]
    green=next(i for i,p in enumerate(cfa) if p==1 and 0 in cfa[2*(i//2):2*(i//2)+2])
    # Direct floor rational at the centre, then the lower bound of the phase pair.
    x=left+int(Decimal(right-left-128)/4)*2+green%2
    y=top+int(Decimal(bottom-top-128)/4)*2+green//2
    samples=[]
    for j in range(64):
        roi_y=y+2*j
        off=data[273][roi_y//rows]+(roi_y%rows)*width*2+2*x
        native=u("127H",off)
        samples.extend(native[::2])
    assert len(samples)==4096 and y+126<bottom and x+126<right and bottom<=height
    return (x,y), samples


def oracle(directory,triple):
    all_data=[read_finished(directory/f"{role}.dng") for role in triple]
    xy=all_data[0][0]
    assert all(i[0]==xy for i in all_data)
    raws=[i[1] for i in all_data]
    points=[]
    with localcontext() as ctx:
        ctx.prec=70
        for k in range(8):
            idx=[i for i in range(4096) if i%64//8==k]
            a,o,b=raws
            values=[Decimal(sum(r[i] for i in idx))/512 for r in raws]
            signal,open_dn=values[0]-values[2],values[1]-values[2]
            t=signal/open_dn
            d=-t.log10()
            mean_log=sum(-(Decimal(a[i]-b[i])/Decimal(o[i]-b[i])).log10() for i in idx)/512
            points.append(dict(x=xy[0]+16*k,signal=str(signal),open=str(open_dn),T=str(t),D=str(d),mean_log=str(mean_log)))
    for name,raw in zip(triple,raws):
        (directory/f"{name}-gr.u16").write_bytes(struct.pack("<4096H",*raw))
    return {"triple":triple,"first":list(xy),"bands":points}


def make(directory):
    directory.mkdir()
    def add(name,role,**kwargs): write(directory/f"{name}.dng",role,**kwargs)
    add("negative","negative")
    add("open","open",order=">")
    add("dark","dark")
    for name in ("homogeneous","unity","high","zero","weak","clip"):
        add(name,"negative",flavor=name)
    add("weak-open","open",flavor="weak-open")
    add("weak-open-negative","negative",flavor="weak-open")
    add("clip-open","open",flavor="clip-open")
    add("clip-dark","dark",flavor="clip-dark")
    add("duplicate-negative-wrapper","negative",order=">",override={"outside":True,"comment":"Alternate TIFF wrapper"})
    add("duplicate-open-wrapper","open",order="<",override={"outside":True})
    add("duplicate-dark-wrapper","dark",order=">",override={"outside":True})
    for name,variants in (
        ("other-iso",{"iso":250}),("other-shutter",{"shutter":(100000,8000001)}),
        ("other-orientation",{"orientation":8}),("no-orientation",{"orientation":None}),
        ("other-mode",{"mode":0}),("other-lens",{"lens":"Another synthetic module"}),
        ("other-analog",{"analog":((1,1),(2,1),(1,1))}),
        ("other-id",{"unique":"Different synthetic unit"}),("other-black",{"black":(400,407,413,419)}),
        ("zero-zero-nr",{"nr":(0,0)}),("computed",{"comment":"computational HDR"}),
        ("opcode",{"opcode":True}),("truncated",{"truncated":True}),
        ("not-cfa",{"photometric":34892}),("lossless",{"compression":7})):
        add(name,"open",order=">",override=variants)
    add("other-ActiveArea","open",area=(5,9,202,196))
    # Also phase-check the opposite Bayer row/origin.
    for role in ("negative","open","dark"):
        add("bggr-"+role,role,area=(5,6,202,195),cfa=(2,1,1,0),order=">" if role=="dark" else "<")
    reports={}
    for triple in [("negative","open","dark"),("homogeneous","open","dark"),("unity","open","dark"),
                   ("bggr-negative","bggr-open","bggr-dark")]:
        reports[triple[0]]=oracle(directory,triple)
    assert any(abs(Decimal(x["D"])-Decimal(x["mean_log"]))>Decimal(".001")
               for x in reports["negative"]["bands"])
    assert all(Decimal(x["D"])==0 for x in reports["unity"]["bands"])
    files={f.name:hashlib.sha256(f.read_bytes()).hexdigest() for f in sorted(directory.glob("*.dng"))}
    (directory/"oracle.json").write_text(json.dumps({"synthetic_only":True,"reports":reports,"sha256":files},indent=2)+"\n")


if __name__=="__main__":
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("new_output",type=Path)
    make(p.parse_args().new_output)
