"""Apple-readable synthetic originals and independent Decimal D(x); no equipment data."""
import argparse
import hashlib
import json
import struct
from pathlib import Path
import uuid

import android_density_profile_fixture as reference
from color16_master import inspect as inspect_rgb16


def apple_metadata(path):
    """Add inert synthetic DNG characterization without altering any raw codes."""
    blob=path.read_bytes()
    e="<" if blob[:2]==b"II" else ">"
    def u(fmt,offset): return struct.unpack_from(e+fmt,blob,offset)
    def p(fmt,*v): return struct.pack(e+fmt,*v)
    def directory(start):
        fields={}
        for i in range(u("H",start)[0]):
            at=start+2+12*i
            tag,kind,n=u("HHI",at)
            size=n*{1:1,2:1,3:2,4:4,5:8,10:8,12:8}[kind]
            pos=at+8 if size<=4 else u("I",at+8)[0]
            fields[tag]=(kind,n,blob[pos:pos+size])
        return fields
    root=directory(u("I",4)[0])
    exif=directory(struct.unpack(e+"I",root[34665][2])[0])
    offsets=struct.unpack(e+str(root[273][1])+"I",root[273][2])
    lengths=struct.unpack(e+str(root[279][1])+"I",root[279][2])
    strips=[blob[o:o+n] for o,n in zip(offsets,lengths)]
    root.update({
        50707:(1,4,b"\x01\x01\x00\x00"),
        50721:(10,9,p("18i",32406,10000,-15372,10000,-4986,10000,-9689,10000,18758,10000,
                       415,10000,557,10000,-2040,10000,10570,10000)),
        50728:(5,3,p("6I",1,1,1,1,1,1)),
        50778:(3,1,p("H",21)),
        51041:(12,2,p("2d",.001,.002)),
    })
    exif[40961]=(3,1,p("H",1))
    exif_at=8+6+12*len(root)
    root[34665]=(4,1,p("I",exif_at))
    heap_at=exif_at+6+12*len(exif)
    def tables():
        heap=bytearray()
        def emit(fields):
            out=bytearray(p("H",len(fields)))
            for tag,(kind,n,value) in sorted(fields.items()):
                out+=p("HHI",tag,kind,n)
                if len(value)<=4: out+=value.ljust(4,b"\0")
                else:
                    out+=p("I",heap_at+len(heap))
                    heap.extend(value)
                    if len(heap)%2:heap.append(0)
            return out+p("I",0)
        return emit(root)+emit(exif)+heap
    cursor=8+len(tables())
    new_offsets=[]
    for strip in strips:
        new_offsets.append(cursor)
        cursor+=len(strip)
    root[273]=(4,len(strips),p(str(len(strips))+"I",*new_offsets))
    path.write_bytes(blob[:2]+p("HI",42,8)+tables()+b"".join(strips))


def make(directory):
    directory.mkdir(parents=True,exist_ok=True)
    # A real odd stored ActiveArea sized for Apple CIRAW. The portable M27
    # serializer and the TIFF re-reader remain the separate wire/math oracle.
    reference.W, reference.H=329,287
    area=(7,11,281,323)
    cfa=(2,1,1,0)
    inputs={}
    for mode in ("profile","duplicate"):
        for role,byte_order in (("negative","<"),("open",">"),("dark","<")):
            payload_role="open" if mode=="duplicate" and role=="dark" else role
            file=directory/f"m28-{mode}-{role}.dng"
            reference.write(file,payload_role,order=byte_order,area=area,cfa=cfa,
                            override={"orientation":7,"comment":"Synthetic M28 native transmission"})
            before=reference.read_finished(file)
            apple_metadata(file)
            assert reference.read_finished(file)==before
            inputs[f"{mode}-{role}"]=hashlib.sha256(file.read_bytes()).hexdigest()
    reports=reference.oracle(directory,["m28-profile-negative","m28-profile-open","m28-profile-dark"])
    assert reports["first"]==[103,80]
    o=reference.read_finished(directory/"m28-duplicate-open.dng")
    b=reference.read_finished(directory/"m28-duplicate-dark.dng")
    assert o==b and inputs["duplicate-open"]!=inputs["duplicate-dark"]
    portable={}
    modes={"rggb":(0,1,1,2),"grbg":(1,0,2,1),"gbrg":(1,2,0,1),"bggr":(2,1,1,0)}
    for name,layout in modes.items():
        names=[]
        for role,order in (("negative","<"),("open",">"),("dark","<")):
            stem=f"m28-{name}-{role}"
            flavor="unity" if name=="grbg" else "homogeneous" if name=="gbrg" else ""
            reference.write(directory/f"{stem}.dng",role,order=order,area=area,cfa=layout,flavor=flavor,override={"orientation":7})
            names.append(stem)
        sample=reference.oracle(directory,names)
        portable[name]=sample
    for label,options in (("other-iso",{"iso":250}),("other-shutter",{"shutter":(100000,8000001)}),
                          ("other-analog",{"analog":((2,1),(1,1),(1,1))}),
                          ("other-orient",{"orientation":8}),("truncated",{"truncated":True}),
                          ("nr00",{"nr":(0,0)})):
        reference.write(directory/f"m28-deny-{label}.dng","dark",order=">",area=area,cfa=cfa,
                        override={"orientation":7,**options})
    for role in ("negative","open","dark"):
        reference.write(directory/f"m28-clipped-{role}.dng",role,area=area,cfa=cfa,
                        flavor="clip" if role=="negative" else "clip-"+role,override={"orientation":7})
    result={"synthetic_only":True,"hashes":inputs,"profile":reports,"portable":portable}
    (directory/"m28-oracle.json").write_text(json.dumps(result,indent=2,sort_keys=True)+"\n")


def verify(oracle,mode,owned,shown):
    assert owned=={"captureID":shown["captureID"],"mode":mode,"state":"imported",
                   "sha256":oracle["hashes"][mode+"-negative"]}
    for key in ("captureID","request"):
        assert str(uuid.UUID(shown[key])).upper()==shown[key]
    if mode=="duplicate":
        assert shown["state"]=="refused" and shown["reason"]=="duplicate" and "report" not in shown
        print("original Files: identical G_R duplicate refused")
        return
    assert shown["state"]=="ready" and "reason" not in shown
    p=shown["report"]
    r=oracle["profile"]
    assert [p["region"]["firstX"],p["region"]["firstY"]]==r["first"]
    assert len(p["bands"])==len(r["bands"])==8
    err=0.0
    for i,(a,b) in enumerate(zip(p["bands"],r["bands"]),1):
        assert a["index"]==i and a["firstX"]==b["x"]
        for short,long in (("signal","signalDn"),("open","openDn"),("T","transmission"),("D","density")):
            value=abs(float(b[short])-a[long])
            assert value<=1e-12
            err=max(err,value)
    print("original Files:",r["first"],"8 bands exact against independent TIFF/Decimal within",err)


def verify_exports(jpeg: Path, rgb16: Path, dims=(267,301)):
    png=inspect_rgb16(rgb16.read_bytes())
    assert (png["width"],png["height"],png["bit_depth"])==(*dims,16)
    assert min(png["unique_rgb"])>=32 and png["not_8bit_promoted"]>0
    data=jpeg.read_bytes()
    assert data[:2]==b"\xff\xd8"
    pos=2
    while pos+4<=len(data):
        assert data[pos]==255
        code=data[pos+1]
        n=int.from_bytes(data[pos+2:pos+4],"big")
        assert 2<=n<=len(data)-pos-2
        if code in (0xc0,0xc1,0xc2):
            bits,width_height=data[pos+4],data[pos+5:pos+9]
            h,w=struct.unpack(">HH",width_height)
            assert (w,h,bits)==(*dims,8)
            print(json.dumps({"raw_png16":png,"jpeg_sof":[w,h,bits]},sort_keys=True))
            return
        assert code != 0xda
        pos += 2+n
    raise ValueError("Missing JPEG SOF")


if __name__=="__main__":
    p=argparse.ArgumentParser(description=__doc__)
    sub=p.add_subparsers(dest="action",required=True)
    sub.add_parser("fixtures").add_argument("directory",type=Path)
    v=sub.add_parser("verify")
    v.add_argument("oracle",type=Path);v.add_argument("mode",choices=("profile","duplicate"))
    v.add_argument("owned",type=Path);v.add_argument("shown",type=Path)
    e=sub.add_parser("exports")
    e.add_argument("jpeg",type=Path);e.add_argument("rgb16",type=Path)
    a=p.parse_args()
    if a.action=="fixtures":make(a.directory)
    elif a.action=="exports":verify_exports(a.jpeg,a.rgb16)
    else:
        load=lambda path:json.loads(path.read_text())
        verify(load(a.oracle),a.mode,load(a.owned),load(a.shown))
