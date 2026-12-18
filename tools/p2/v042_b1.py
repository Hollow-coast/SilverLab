"""Verify RGB16 pixels across B1 builds and keep CPU and queue clocks distinct."""
from pathlib import Path
import argparse, hashlib, json, statistics, struct, subprocess, zlib

import v042_grain_a1 as a1

BASE = "3192a00958eff368d26b81dd75db9f3dbe039834"
RAW_SHA = "14dc45528376ee8354ccacd658bf7cc94855e0ca2e4dede947e00b0592fb838d"

def need(ok,msg):
    if not ok: raise ValueError(msg)

def png(path):
    d=path.read_bytes()
    need(d[:8]==b"\x89PNG\r\n\x1a\n","not PNG")
    pos=8; chunks=[]; idat=[]; width=height=None
    while pos<len(d):
        n,k=struct.unpack_from(">I4s",d,pos); end=pos+n+12
        q=d[pos+8:end-4]
        need(end<=len(d) and zlib.crc32(k+q)==struct.unpack_from(">I",d,end-4)[0],"PNG CRC")
        chunks.append(k)
        if k==b"IHDR":
            width,height,depth,color,c,f,interlace=struct.unpack(">II5B",q)
            need((depth,color,c,f,interlace)==(16,2,0,0,0),"not RGB16 direct")
        elif k==b"IDAT":idat.append(q)
        elif k==b"IEND":
            need(end==len(d) and not q,"trailing PNG data")
        pos=end
    need(chunks[:1]==[b"IHDR"] and chunks[-1:]==[b"IEND"] and idat,"invalid PNG chunk layout")
    ids=[i for i,k in enumerate(chunks) if k==b"IDAT"]
    need(ids==list(range(ids[0],ids[-1]+1)),"discontinuous IDAT")
    need(0<width<=2048 and 0<height<=2048,"invalid dimensions")
    row=1+6*width; z=zlib.decompressobj()
    raw=z.decompress(b"".join(idat),row*height+1)
    need(z.eof and not z.unused_data and not z.unconsumed_tail and len(raw)==row*height,"invalid PNG IDAT stream")
    h=hashlib.sha256(); varied=0
    for i in range(height):
        k=i*row; need(raw[k]==0,"unexpected filter on production PNG16")
        rgb=raw[k+1:k+row];h.update(rgb)
        varied+=sum(rgb[j]!=rgb[j+1] for j in range(0,len(rgb),2))
    need(varied>width*height//3,"RGB16 precision control failed")
    return dict(width=width,height=height,pixel_sha=h.hexdigest(),png_sha=hashlib.sha256(d).hexdigest(),
                non257_channels=varied,channels=width*height*3)

def fields(line):
    r={}
    for token in line.split():
        if "=" not in token:continue
        k,v=token.split("=",1)
        try:v=int(v)
        except ValueError:
            try:v=float(v)
            except ValueError:pass
        need(k not in r,"duplicated log field")
        r[k]=v
    return r

def log_read(path,run,profile,backend,cap,warm_control=False):
    start=[]; gl=[]; probe=[]; kt=[]; vk=[]; done=[]
    last_event=-1
    pid=int((path/"pid.txt").read_text())
    for i,line in enumerate((path/"run.log").read_text().splitlines()):
        p=line.split(maxsplit=6)
        if len(p)<7:continue
        name=p[5].rstrip(":"); msg=p[6].lstrip(": ")
        if name not in ("B1Probe","B1Kotlin","B1Native"): continue
        need(int(p[2])==pid,"stale PID")
        if name=="B1Kotlin":kt.append(fields(msg))
        elif name=="B1Native":vk.append(fields(msg))
        elif msg.startswith("sample "):probe.append(fields(msg))
        elif msg.startswith("begin "):
            need(fields(msg)["run"]==run,"wrong begin identity")
            start.append(msg)
        elif msg.startswith("renderer "):
            need(fields(msg)["run"]==run,"wrong renderer identity")
            gl.append(msg)
        elif msg.startswith("B1_FAILED"):
            raise ValueError("device reported B1_FAILED")
        elif msg.startswith("B1_DONE"):
            need(msg=="B1_DONE run="+run,"wrong success identity")
            done.append(i)
            continue
        else:continue
        last_event=i
    count=7 if cap<=1024 and (profile or warm_control) else 1
    need(len(done)==1 and done[0]>last_event,"missing or nonterminal B1_DONE")
    need(len(probe)==count and len(gl)==len(start)==1,"missing sample or identity")
    need(len(kt)==len(vk)==(count if profile else 0),"missing phase timings")
    samples=[]
    for i,x in enumerate(probe):
        need(x["run"]==run and x["tag"]==f"{run}-{i}" and
             x["backend"]==("VULKAN" if backend=="vk" else "GLES"),"wrong backend or capture identity")
        need(x["pipelineNs"]==x["developNs"]+x["pngFinishNs"],"pipeline clocks")
        need(x["pass"]==("warm" if count==7 and i<2 else "record"),"warmup protocol")
        if profile:
            need(kt[i].get("tag")==vk[i].get("tag")==x["tag"],"stage tag does not match sample")
            x.update(kt[i]);x.update(vk[i])
            if backend=="vk":
                w,h=x["w"],x["h"]; rows=min(h,512,(16*1024*1024)//(8*w)); strips=(h+rows-1)//rows
                need(x["strips"]==x["n_vk_strips"]==strips and x["maxRows"]==rows and x["tailRows"]==h-(strips-1)*rows,
                     "wrong Vulkan strip accounting")
                need(x["allocCount"]==3*strips and x["copiesEachWay"]==8*w*h==x["n_vk_gl_to_host_bytes"],
                     "wrong Vulkan transfer accounting")
                need(x["deviceQueries"] in range(strips+1),"wrong Vulkan timestamp count")
                if x["deviceQueries"]!=strips: x["deviceNs"]=None
            else:
                need(x["strips"]==x["deviceQueries"]==0 and "n_vk_strips" not in x,"GLES vk fallback")
                x["deviceNs"]=None
                # No Vulkan dispatch occurred; omit unexecuted stage clocks.
                for field in tuple(k for k in x if k.startswith("vk") and k.endswith("Ns")):
                    x[field]=None
        samples.append(x)
    image=png(path/"frame.png")
    need(all(x["sha"]==image["png_sha"] and x["w"]==image["width"] and x["h"]==image["height"] for x in samples),
         "frame inconsistent with measured PNG outcome")
    usable=[x for x in samples if x["pass"]=="record"]
    summary={}
    for k in usable[0]:
        if (k.endswith("Ns") or k.startswith("t_")) and all(isinstance(x.get(k),(float,int)) for x in usable):
            vals=[x[k]/1e6 for x in usable]
            summary[k]=dict(median_ms=statistics.median(vals),min_ms=min(vals),max_ms=max(vals),n=len(vals))
    return dict(id=run,source=start[0],renderer=gl[0],image=image,summary=summary,samples=samples)

def prepare(root,path,role):
    # Reuse A1's isolated pinned-commit exporter, Debug test042 guard and no camera manifest.
    dst=a1.validate_destination(root,path)
    a1.prepare(root,dst,BASE)
    directory=Path(__file__).parent
    template=(directory/"v042_b1_probe.kt").read_text()
    profile=role=="profile"
    probe=template.replace("MODE_PROFILE",str(profile).lower())
    probe=probe.replace("NATIVE_METHODS","private external fun b1Begin()\n    private external fun b1Finish(tag:String)" if profile else "")
    probe=probe.replace("BEGIN_TIMING","b1Begin(); B1Profile.begin()" if profile else "")
    probe=probe.replace("END_TIMING","B1Profile.finish(tag); b1Finish(tag)" if profile else "")
    if role=="warm-control":
        probe=probe.replace("val loops=if(prof && cap<=1024) 7 else 1","val loops=if(cap<=1024) 7 else 1")
    path=dst/"app/src/main/java/com/silverlab/film/Probe.kt"
    path.write_text(probe)
    patch=directory/"v042_b1_trace.patch"
    if profile:
        subprocess.run(["git","apply","--check","--unidiff-zero","--whitespace=error",str(patch)],cwd=dst,check=True)
        subprocess.run(["git","apply","--unidiff-zero","--whitespace=error",str(patch)],cwd=dst,check=True)
    (dst/"qa-a1-receipt.json").unlink()
    (dst/"b1-build-receipt.json").write_text(json.dumps(dict(
        base=BASE,program_sha256=hashlib.sha256(path.read_bytes()).hexdigest(),
        patch_sha256=hashlib.sha256(patch.read_bytes()).hexdigest() if profile else None,
        role=role,package="com.silverlab.film.test042",public_raw_sha256=RAW_SHA,
        permit_camera=False,backend="run parameter; verify observed",
    ),indent=2,sort_keys=True)+"\n")

def report(folder,warm_control=False):
    all_runs={}
    for cap in (1024,2048):
        for backend in ("vk","gles"):
            for m in ("control","prof"):
                run=f"B1-{m[0]}{backend}{cap}"
                all_runs[run]=log_read(folder/run,run,m=="prof",backend,cap)
            a,b=[all_runs[f"B1-{m[0]}{backend}{cap}"]["image"] for m in ("control","prof")]
            need(a["pixel_sha"]==b["pixel_sha"] and (a["width"],a["height"])==(b["width"],b["height"]),
                 "diagnostic changed decoded RGB16 "+backend+"/"+str(cap))
            if warm_control and cap==1024:
                run=f"B1-w{backend}{cap}"
                all_runs[run]=log_read(folder/run,run,False,backend,cap,True)
                need(all_runs[run]["image"]["pixel_sha"]==a["pixel_sha"],"unprofiled warm control differs")
    return all_runs

if __name__=="__main__":
    p=argparse.ArgumentParser()
    sub=p.add_subparsers(dest="action",required=True)
    b=sub.add_parser("prepare")
    b.add_argument("role",choices=("control","profile","warm-control"))
    b.add_argument("scratch",type=Path)
    r=sub.add_parser("report")
    r.add_argument("captures",type=Path)
    r.add_argument("--warm-control",action="store_true")
    args=p.parse_args()
    if args.action=="prepare":prepare(Path.cwd().resolve(),args.scratch,args.role)
    else:print(json.dumps(report(args.captures,args.warm_control),indent=2,sort_keys=True,allow_nan=False))
