"""Synthetic original Bayer and independent SOF3/linear e-SFR references for iOS."""
import argparse
import hashlib
import json
import math
from pathlib import Path
import struct
import uuid

from ios_sof3_fixture import assemble, existing_bayer, tiff_tag
from slanted_edge import sfr

W,H=387,345
TOP,LEFT,BOTTOM,RIGHT=4,6,341,383
S=128
X=LEFT+(((RIGHT-LEFT-2*S)//2)&~1)
Y=TOP+(((BOTTOM-TOP-2*S)//2)&~1)

def binary16(q, order="<"):
    return struct.pack(order+"H"*len(q),*q)

def hash_bytes(q):
    return hashlib.sha256(q).hexdigest()

def word_plane(depth,cfa,angle,sigma,phase,kind):
    w=(1<<depth)-1
    gr=next(i for i in range(4) if cfa[i]==1 and 0 in cfa[i//2*2:i//2*2+2])
    sx,sy=X+gr%2,Y+gr//2
    cosine,sine=math.cos(math.radians(angle)),math.sin(math.radians(angle))
    offsets=[(cosine*(j/8-7/16)+sine*(k/8-7/16)) for k in range(8) for j in range(8)]
    gaussian=math.sqrt(2)*sigma
    gr_codes=[]
    for row in range(S):
        for col in range(S):
            d=(col-(S-1)/2)*cosine+(row-(S-1)/2)*sine-phase
            transition=sum(.5+.5*math.erf((d+off)/gaussian) for off in offsets)/len(offsets)
            gr_codes.append(round(w*(.24+.39*transition)))
    if kind=="clipped":
        gr_codes[29*S+55]=w
    if kind=="flat":
        gr_codes=[round(.4*w)]*(S*S)
    p=[round(w*(.12+.2*((17*x+23*y+9*(x*y)+16*(x%2)+49*(y%2))%293)/292))
       for y in range(H) for x in range(W)]
    for j,q in enumerate(gr_codes):
        row,col=divmod(j,S)
        p[(sy+2*row)*W+sx+2*col]=q
    if depth==16:
        p[0]=0  # one category-16 value in the masked margin
    return p,gr_codes,(sx,sy,gr)

def forward_jpeg(codes,depth,pred):
    def marker(q,body):
        return b"\xff"+bytes((q,))+struct.pack(">H",len(body)+2)+body
    bits=[]
    cat16=0
    for j,q in enumerate(codes):
        y,x=divmod(j,W)
        if not j: previous=1<<(depth-1)
        elif not y: previous=codes[j-1]
        elif not x: previous=codes[j-W]
        else:
            a,b,c=codes[j-1],codes[j-W],codes[j-W-1]
            previous=a+b-c if pred==4 else a
        difference=(q-previous+32768)%65536-32768
        category=abs(difference).bit_length()
        bits.append(f"{category:06b}")
        if category==16:
            assert difference==-32768
            cat16+=1
        elif category:
            magnitude=difference if difference>0 else difference+(1<<category)-1
            bits.append(f"{magnitude:0{category}b}")
    bit_string="".join(bits)
    bit_string+="1"*((-len(bit_string))%8)
    count=len(bit_string)//8
    entropy=int(bit_string,2).to_bytes(count,"big")
    stuffing=entropy.count(255)
    entropy=entropy.replace(b"\xff",b"\xff\x00")
    # An independent six-bit canonical DC table; no shared encoder decoder.
    dht=bytes([0]+[0]*5+[17]+[0]*10+list(range(17)))
    sof=struct.pack(">BHHBBBB",depth,H,W,1,1,0x11,0)
    sos=bytes((1,1,0,pred,0,0))
    header=b"\xff\xd8"+marker(0xc3,sof)+marker(0xc4,dht)+marker(0xda,sos)
    return header+entropy+b"\xff\xd9",dict(cat16=cat16,stuffing=stuffing,header=len(header),entropy=len(entropy))

def fixtures(path):
    out={}
    schedule=[
        ("vertical12",12,(0,1,1,2),1,4,5.8,.91,-.18,"ready"),
        ("sharp16",16,(2,1,1,0),6,1,94.2,.31,.19,"ready"),
        ("no-eoi12",12,(0,1,1,2),1,4,5.8,.91,-.18,"no_eoi"),
        ("nr00-16",16,(2,1,1,0),6,1,94.2,.31,.19,"unknown_nr"),
        ("clip12",12,(0,1,1,2),1,4,5.8,.91,-.18,"clipped"),
        ("flat16",16,(2,1,1,0),6,1,94.2,.31,.19,"flat"),
    ]
    for name,bits,cfa,ori,pred,angle,sigma,phase,kind in schedule:
        codes,gr,(sx,sy,i)=word_plane(bits,cfa,angle,sigma,phase,kind)
        white=(1<<bits)-1
        blacks=tuple((q if bits==12 else 16*q) for q in (17,29,37,43))
        _,_,tags,_=existing_bayer()
        tags.update({
            256:tiff_tag(4,W),257:tiff_tag(4,H),274:tiff_tag(3,ori),278:tiff_tag(4,H),
            33422:(1,4,bytes(cfa)),50714:tiff_tag(3,*blacks),50717:tiff_tag(4,white),
            50829:tiff_tag(4,TOP,LEFT,BOTTOM,RIGHT),
            50935:(5,1,struct.pack("<II",0,0 if kind=="unknown_nr" else 1))
        })
        encoded,trace=forward_jpeg(codes,bits,pred)
        full_entropy_sha=hash_bytes(encoded[:-2])
        if kind=="no_eoi":
            encoded=encoded[:-2]
        variants={}
        for label,storage,compression,body in (
                ("wire",bits,7,encoded),("plain",16,1,binary16(codes))):
            ts=dict(tags)
            ts[258]=tiff_tag(3,storage);ts[259]=tiff_tag(3,compression)
            blob=assemble(ts,[body])
            filename=f"m24-{name}-{label}.dng"
            (path/filename).write_bytes(blob)
            variants[label]=dict(file=filename,sha256=hash_bytes(blob))
        words=binary16([codes[y*W+x] for y in range(TOP,BOTTOM) for x in range(LEFT,RIGHT)])
        roi=binary16(gr)
        (path/f"m24-{name}-active.u16").write_bytes(words)
        (path/f"m24-{name}-roi.u16").write_bytes(roi)
        ref=None
        if kind=="ready":
            reading=[[q/white for q in gr[j:j+S]] for j in range(0,len(gr),S)]
            ref=sfr(reading,"near_vertical" if angle<45 else "near_horizontal")
        out[name]=dict(meta=variants,shape=[W,H],area=[TOP,LEFT,BOTTOM,RIGHT],orientation=ori,
                       raw_depth=bits,cfa=list(cfa),predictor=pred,roi=[X,Y,sx,sy,i],active_sha=hash_bytes(words),
                       roi_sha=hash_bytes(roi),full_entropy_and_header_sha=full_entropy_sha,trace=trace,
                       expected=kind,reference=ref)
    (path/"m24-oracle.json").write_text(json.dumps(out,sort_keys=True,indent=2)+"\n")

def verify(oracle,mode,receipt,observed):
    e=oracle[mode]
    assert receipt["sha256"]==e["meta"]["wire"]["sha256"] and receipt["mode"]==mode
    if observed is None:  # Only the genuinely corrupted origin may be refused at ingress.
        assert mode=="no-eoi12" and receipt["state"]=="ingress_refused"
        assert set(receipt)=={"state","sha256","mode"}
        return "ingress_refused"
    assert receipt["state"]=="imported" and str(uuid.UUID(receipt["captureID"])).upper()==receipt["captureID"]
    assert observed.pop("captureID")==receipt["captureID"]
    assert observed["panel"]=="visible"
    ref=e["reference"]
    if ref is None:
        reason,stage={"no_eoi":("source","storage"),"unknown_nr":("source","not_eligible"),
                      "clipped":("levels","not_eligible")}[e["expected"]]
        assert observed=={"panel":"visible","state":"refused","reason":reason,"proof":stage}
        return "refused"
    assert set(observed)=={"panel","state","proof","angle","normal","axis","phases","max","curve","sfr50","sfr10","roi"}
    assert observed["state"]=="ready" and observed["proof"]=="verified"
    i=e["roi"][4]
    black=(17,29,37,43)[i]*(1 if e["raw_depth"]==12 else 16)
    assert observed["roi"]==dict(xy=e["roi"][:2],sample=e["roi"][2:4],index=i,width=S,height=S,
                                 white=(1<<e["raw_depth"])-1,black=black)
    f=ref["edge_fit"]
    assert observed["axis"]==f["orientation"] and observed["phases"]==f["phase_counts"]
    assert abs(observed["max"]-ref["usable_max_cycles_per_pixel"])<=1e-8
    assert abs(observed["angle"]-f["angle_from_axis_deg"])<=1e-6
    assert len(observed["normal"])==2
    assert max(abs(a-b) for a,b in zip(observed["normal"],f["normal_xy_dark_to_bright"]))<=1e-6
    assert len(observed["curve"])==len(ref["curve"])==251
    assert max(abs(x-y[1]) for x,y in zip(observed["curve"],ref["curve"]))<=1e-6
    for a,k in (("sfr50","mtf50"),("sfr10","mtf10")):
        x,y=observed[a],ref[k]["cycles_per_pixel"]
        assert (x is None)==(y is None)
        if x is not None: assert abs(x-y)<=5e-6
    return "no-crossing" if observed["sfr10"] is None else "ready"


def main():
    p=argparse.ArgumentParser(description=__doc__)
    verbs=p.add_subparsers(dest="command",required=True)
    verbs.add_parser("fixtures").add_argument("directory",type=Path)
    v=verbs.add_parser("verify")
    v.add_argument("oracle",type=Path);v.add_argument("mode")
    v.add_argument("receipt",type=Path);v.add_argument("observed",type=Path,nargs="?")
    args=p.parse_args()
    if args.command=="fixtures":
        args.directory.mkdir(parents=True,exist_ok=True)
        fixtures(args.directory)
    else:
        load=lambda path:json.loads(path.read_text())
        print(verify(load(args.oracle),args.mode,load(args.receipt),load(args.observed) if args.observed else None))


if __name__=="__main__":
    main()
