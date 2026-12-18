"""Measure optical density on Android grain-model output, not on film or a scanner."""
import argparse, cmath, csv, hashlib, json, math, shutil, statistics as stats, struct
import subprocess, tarfile
from pathlib import Path
from v042_gpu_parity import validate_destination

BIN=5.0
COMMON_NYQUIST=1000/(2*6)
MAX_BIN=80.0
REFERENCE_BASE="43aab71a03dbf62e498a64914336e155a259549f"
PROFILES={
    "kodak_portra_400":"portra400", "kodak_ektar_100":"ektar100",
    "kodak_vision3_500t":"vision500t", "fuji_velvia_50":"velvia50",
    "ilford_hp5_400":"hp5plus400", "kodak_tmax_100":"tmax100",
}
SEED_DOMAIN="SL-V042-A1-virtual-phase/2026-12-18/"
ARCHIVE=("gradlew","gradle","gradle.properties","build.gradle.kts","settings.gradle.kts",
         "app/build.gradle.kts","app/proguard-rules.pro","app/src/main","tools/p1/AndroidManifest.xml")
XY_UM=((1900,2700),(8000,10000),(16000,12500),(27000,17000))

def require(good,msg):
    if not good: raise ValueError(msg)

def rms(x):
    center=stats.fmean(x)
    return math.sqrt(stats.fmean((v-center)**2 for v in x))

def correlation(layers):
    centered=[]
    for data in layers:
        m=stats.fmean(data)
        centered.append([v-m for v in data])
    covariance=[[stats.fmean(a*b for a,b in zip(u,v)) for v in centered] for u in centered]
    return covariance,[[covariance[i][j]/math.sqrt(covariance[i][i]*covariance[j][j])
                        if covariance[i][i]*covariance[j][j]>1e-30 else None
                        for j in range(len(centered))] for i in range(len(centered))]

def disk(pitch,radius=24.0,oversample=12):
    # Centres are at the origin-relative pixel *edges*; matches both 3 and 6 μm grids.
    margin=math.ceil(radius/pitch)
    out={}
    for y in range(-margin,margin):
        for x in range(-margin,margin):
            cov=sum(((x+(i+.5)/oversample)*pitch)**2+((y+(j+.5)/oversample)*pitch)**2 <= radius**2
                    for i in range(oversample) for j in range(oversample))
            if cov: out[x,y]=cov
    total=sum(out.values())
    require(total>0,"empty aperture")
    return [(x,y,w/total) for (x,y),w in out.items()], total * pitch**2/oversample**2

def aperture(data,base,n,pitch,kernel):
    # Same non-overlapping anchor centres on the virtual tile at both pitches.
    step=48//pitch
    half=24//pitch
    sample=[]
    for y in range(half,n-half+1,step):
        for x in range(half,n-half+1,step):
            a=math.fsum(data[(y+dy)*n+x+dx]*w for dx,dy,w in kernel)
            b=math.fsum(base[(y+dy)*n+x+dx]*w for dx,dy,w in kernel)
            require(a>0 and b>0,"invalid transmission")
            sample.append(-math.log10(a/b))
    return sample

def fft_plan(n):
    bits=n.bit_length()-1
    rev=[int(f"{k:0{bits}b}"[::-1],2) for k in range(n)]
    tw={m:[cmath.exp(-2j*math.pi*k/m) for k in range(m//2)] for m in (1<<j for j in range(1,bits+1))}
    return rev,tw

def fft(values,plan):
    r,w=plan
    a=[values[k] for k in r]
    for m,tw in w.items():
        half=m//2
        for start in range(0,len(a),m):
            for i,t in enumerate(tw):
                v=a[start+i+half]*t; u=a[start+i]
                a[start+i]=u+v; a[start+i+half]=u-v
    return a

def nps(values,n,pitch):
    win=[.5-.5*math.cos(2*math.pi*x/n) for x in range(n)]
    weight=[win[x]*win[y] for y in range(n) for x in range(n)]
    mean=math.fsum(a*b for a,b in zip(values,weight))/math.fsum(weight)
    power_norm=math.fsum(w*w for w in weight)
    windowed=[(a-mean)*w for a,w in zip(values,weight)]
    q=fft_plan(n)
    rows=[fft(windowed[y*n:(y+1)*n],q) for y in range(n)]
    df=1000/(n*pitch)
    norm=(pitch*.001)**2/power_norm
    radial=[[] for _ in range(round(MAX_BIN/BIN))]
    total=0.
    for x in range(n):
        xx=min(x,n-x)*df
        column=fft([row[x] for row in rows],q)
        for y,z in enumerate(column):
            yy=min(y,n-y)*df
            p=abs(z)**2*norm
            total+=p*df*df
            hz=math.hypot(xx,yy)
            if hz<MAX_BIN:radial[int(hz//BIN)].append(p)
    direct=math.fsum(w*w for w in windowed)/power_norm
    error=abs(total-direct)
    require(error<=max(1e-15,direct*2e-10),"NPS Parseval control failed")
    return [[k*BIN,(k+1)*BIN,len(vals),stats.fmean(vals) if vals else None]
            for k,vals in enumerate(radial)],direct,error

def after_dyes(path,before,delta,lo,n,pitch):
    if not path.exists():
        return None
    data=tuple(v[0] for v in struct.iter_unpack("<f",path.read_bytes()))
    require(len(data)==81*8 and all(math.isfinite(x) for x in data),"malformed runtime dye table")
    table=[data[4*i:4*i+4]+data[4*(81+i):4*(81+i)+3] for i in range(81)]
    # Same linear combination as GLSL transmittedLight, double precision, without display gamma/clipping.
    # This is an independent replay of shipped model data, not a sensor/scanner RGB covariance.
    def rgb(width):
        X=Y=Z=0.
        for a,b,c,d,wx,wy,wz in table:
            t=10**(-max(d+a*width[0]+b*width[1]+c*width[2],0))
            X+=wx*t;Y+=wy*t;Z+=wz*t
        return (3.2404542*X-1.5371385*Y-.4985314*Z,
                -.9692660*X+1.8760108*Y+.0415560*Z,
                .0556434*X-.2040259*Y+1.0572252*Z)
    step=12//pitch
    output=[[],[],[]]
    below=[0,0,0]
    for y in range(step//2,n,step):
        for x in range(step//2,n,step):
            # Centre of the same physical cell at both pitches: the four neighbouring
            # sample centres straddle the common coordinate by half a pixel each way.
            ij=((y-1)*n+x-1,(y-1)*n+x,y*n+x-1,y*n+x)
            old=[stats.fmean(before[c][i]-lo[c] for i in ij) for c in range(3)]
            new=[stats.fmean(before[c][i]-lo[c]+delta[c][i] for i in ij) for c in range(3)]
            a,b=rgb(old),rgb(new)
            for c in range(3):
                output[c].append(b[c]-a[c])
                below[c]+=min(a[c],b[c])<0
    cov,rho=correlation(output)
    return dict(domain="unclamped model linear sRGB transmission, D65 observer; deterministic FP64 replay",
                support_samples=len(output[0]),support_spacing_um=12,negative=below,covariance=cov,rho=rho)


def row_metric(folder,r):
    n=int(r["side"]); pitch=int(r["pitch"])
    require((n,pitch) in ((128,3),(64,6)),"unexpected measurement size")
    case=r["case"]; kernel,area=disk(pitch)
    h=(folder/(case+".half")).read_bytes(); b=(folder/(case+".base")).read_bytes()
    require(len(h)==n*n*8 and len(b)==n*n*16,"bad readback length")
    phase=int(r["phase"])
    lo=[float(r["lo"+c]) for c in "RGB"]; hi=[float(r["hi"+c]) for c in "RGB"]
    reverse=r["reversal"]=="true"
    ds=[[] for _ in range(3)]; base=[[] for _ in range(3)]; pert=[[] for _ in range(3)]
    before=[[] for _ in range(3)]; logH=[]; clip=[0]*3
    for (R,G,B,_),(lh,p,q,z) in zip(struct.iter_unpack("<4e",h),struct.iter_unpack("<4f",b)):
        if math.isfinite(lh): logH.append(lh)
        for c,(x,d) in enumerate(zip((p,q,z),(R,G,B))):
            require(math.isfinite(x) and math.isfinite(d) and 0<=x<=1,"bad sampled field")
            y=x+d
            clip[c]+=not (0<=y<=1)
            y=min(1.,max(0.,y))
            dd=hi[c]-lo[c]
            v=lo[c]+dd*(1-x if reverse else x)
            t=lo[c]+dd*(1-y if reverse else y)
            before[c].append(v)
            ds[c].append(t-v)
            base[c].append(10**(-v));pert[c].append(10**(-t))
    if r["condition"]=="zero": require(max(abs(x) for l in ds for x in l)==0,"zero control not constant")
    elif not any(abs(x)>1e-5 for layer in ds for x in layer):
        raise ValueError("unexpected zero field "+case)
    aps=[aperture(pert[c],base[c],n,pitch,kernel) for c in range(3)]
    cov,rho=correlation(ds); apcov,aprho=correlation(aps)
    band=[nps(c,n,pitch) for c in ds]
    grid=[float(r[k]) for k in ("grid0","grid1","grid2","grid3")]
    require(grid[2]>0 and math.isfinite(grid[2]),"invalid model grid")
    cell_um=pitch/grid[2]
    near=[grid[0]*cell_um,grid[1]*cell_um,grid[2]*cell_um,grid[3]*cell_um]
    require(max(abs(x-y) for x,y in zip(near,(*XY_UM[int(r["roi"])],pitch,pitch)))<.02,"field geometry")
    return dict(case=case,stock=r["stock"],profile=r["profile"],mode=r["mode"],condition=r["condition"],
                setting=float(r["setting"]),push=float(r["push"]),seed=int(r["seed"]),phase=phase,roi=int(r["roi"]),
                pitch_um=pitch,field_origin_um=near[:2],field_width_um=n*pitch,model_unit_um=cell_um,
                model=[float(r[f"model{j}"]) for j in range(4)], log_H_rel_bounds=[min(logH),max(logH)] if logH else None,
                D_abs_mean=[stats.fmean(v) for v in before],D_net_mean=[stats.fmean(v)-lo[c] for c,v in enumerate(before)],
                D_clipping=clip,NPS_r=[k[0] for k in band],NPS_parseval_D2=[x[1] for x in band],NPS_error=[x[2] for x in band],
                aperture_um=48,aperture_area_um2=area,apertures=len(aps[0]),RMS_aperture_1000D=[1000*rms(c) for c in aps],
                density_covariance_D2=cov,density_rho=rho,D48_covariance_D2=apcov,D48_rho=aprho,
                post_dye=after_dyes(folder/("dye-"+r["profile"]+".f32"),before,ds,lo,n,pitch))

def schema(rows):
    require(len(rows)==114,"expected all 114 records")
    cases={r["case"]:r for r in rows}
    require(len(cases)==114,"duplicate case names")
    expected=set()
    for stock in PROFILES:
        expected.update((stock,"PHYSICAL","slope-logH",ev,0,-1,0) for ev in (-2,0,2))
    for roi in range(len(XY_UM)):
        for seed in (-1,17,29):
            expected.add(("fuji_velvia_50","RMS_48","absolute-1",1,0,seed,roi))
            expected.add(("fuji_velvia_50","RMS_48","net-1",1,0,seed,roi))
            expected.add(("kodak_tmax_100","RMS_48","net-1",1,0,seed,roi))
    expected.update((
        ("kodak_vision3_500t","SCAN_16","slope-logH",0,0,-1,0),
        ("ilford_hp5_400","PHYSICAL","scanner-pushed",0,2,-1,0),
        ("kodak_portra_400","PHYSICAL","zero",0,0,-1,0),
    ))
    def identity(r):
        return (r["stock"],r["mode"],r["condition"],float(r["setting"]),float(r["push"]),
                int(r["seed"]),int(r["roi"]))
    found=set()
    for idx in range(57):
        pair=[cases.get(f"scene-{idx:03d}-{pitch}") for pitch in (3,6)]
        require(all(pair),"missing pitch pair")
        key=identity(pair[0])
        require(key==identity(pair[1]) and key not in found,"invalid or duplicate scene pairing")
        found.add(key)
        for pitch,r in zip((3,6),pair):
            require(r["profile"]==PROFILES.get(r["stock"]) and
                    (int(r["pitch"]),int(r["side"]),int(r["rays"]))==(pitch,384//pitch,16),
                    "wrong runtime profile or sampling schema")
            seed=int(r["seed"])
            phase=0 if seed<0 else 1
            digest="-" if seed<0 else hashlib.sha256((SEED_DOMAIN+r["seed"]).encode()).hexdigest()
            require(int(r["phase"])==phase and r["seedSHA"]==digest,"incorrect phase identity")
    require(found==expected,"wrong six-stock/seed/scale matrix")

def extract(archive,dest):
    dest=Path(dest)
    require(dest.parent.is_dir() and not dest.exists() and not dest.is_symlink(),
            "choose a fresh extraction directory")
    permitted={"manifest.csv"}
    for i in range(57):
        for pitch in (3,6):
            permitted.update(f"scene-{i:03d}-{pitch}.{suffix}" for suffix in ("half","base"))
    permitted.update("dye-"+id+".f32" for id in ("portra400","ektar100","vision500t","velvia50"))
    with tarfile.open(archive,mode="r:") as t:
        items={}
        for m in t:
            if m.name in (".","./") and m.isdir(): continue
            name=m.name.removeprefix("./")
            require(m.isfile() and name in permitted and name not in items,"unexpected archive entry")
            # Bound small scalar/spectral records and known-size fixed-width wave arrays.
            if name.endswith((".half",".base")):
                n=384//int(name.split(".")[0][-1])
                require(m.size==n*n*(8 if name.endswith(".half") else 16),"bad array size")
            elif name.endswith(".f32"):
                require(m.size==81*8*4,"bad spectral table size")
            else:
                require(0<m.size<100_000,"bad metadata size")
            items[name]=m
        require(set(items)==permitted,"incomplete field archive")
        dest.mkdir(mode=0o700)
        for name,m in items.items():
            with (dest/name).open("xb") as target, t.extractfile(m) as source:
                shutil.copyfileobj(source,target)

def run(folder):
    with (folder/"manifest.csv").open(newline="") as f: source=list(csv.DictReader(f))
    schema(source)
    rows=[row_metric(folder,r) for r in source]
    for r in rows:
        require((r["post_dye"] is None)==(r["profile"] in ("hp5plus400","tmax100")),"missing or unexpected spectral table")
    return dict(conditions="synthetic Android field; Vulkan half transport; virtual 36x24 mm; 16 rays; no film or scanner measurement",
                common_nyquist_cy_mm=COMMON_NYQUIST, radial_bin_max_cy_mm=MAX_BIN, records=rows)

def selfcheck():
    for pitch in (3,6):
        n=384//pitch
        wave=[math.sin(2*math.pi*4*x/n) for y in range(n) for x in range(n)]
        _,total,err=nps(wave,n,pitch)
        require(err<1e-13 and abs(total-.5)<1e-12,"sinusoidal NPS variance")
        require(correlation([[0]*10,wave[:10]])[1][0][0] is None,"constant-channel correlation")
        for oversample in (12,32):
            k,area=disk(pitch,oversample=oversample)
            require(abs(area/(math.pi*24**2)-1)<.002,"fractional-area disk normalization")
            base=[.12]*(n*n)
            require(max(abs(x) for x in aperture(base,base,n,pitch,k))<1e-14,"constant T")
            # Analytic continuous disk transfer 2 J1(kR)/(kR) by convergent series.
            freq=12.; argument=2*math.pi*.024*freq
            term=1.; ratio=1.
            for m in range(1,20):
                term*=-(argument**2)/(4*m*(m+1));ratio+=term
            # Verify the full mean(T) -> relative D pipeline at identical centre grids.
            y=[.12*(1+.01*math.sin(2*math.pi*freq*((i%n)+.5)*pitch*.001)) for i in range(n*n)]
            d=aperture(y,base,n,pitch,k)
            xs=list(range(24//pitch,n-24//pitch+1,48//pitch))
            for i,v in enumerate(d):
                expected=-math.log10(1+.01*ratio*math.sin(2*math.pi*freq*xs[i%len(xs)]*pitch*.001))
                require(abs(v-expected)<6e-5,"full T/disk/relative D analytic sinus")
            sampled=math.fsum(w*math.cos(2*math.pi*freq*(x+.5)*pitch*.001) for x,y,w in k)
            require(abs(ratio-sampled)<.012,"analytic disk OTF")
            print(f"pitch {pitch} µm subgrid {oversample}: area {area:.7f}; J1 {ratio:.7f} vs grid {sampled:.7f}, Parseval {err:.3g}")

def prepare(root,dst,revision):
    dst=validate_destination(root,dst)
    def git(*args):
        return subprocess.check_output(["git",*args],cwd=root).decode().strip()
    require(Path(git("rev-parse","--show-toplevel")).resolve()==root,"run from project root")
    require(len(revision)==40 and all(c in "0123456789abcdef" for c in revision),"pin a full commit SHA")
    require(git("rev-parse",revision+"^{commit}")==revision,"unknown revision")
    git("merge-base","--is-ancestor",REFERENCE_BASE,revision)
    dst.mkdir(mode=0o700)
    # Only the listed tracked trees at the explicit commit. Read neither working
    # paths nor private _devlog; streaming extraction refuses links and traversal.
    with subprocess.Popen(["git","archive",revision,*ARCHIVE],cwd=root,stdout=subprocess.PIPE) as archive:
        with tarfile.open(fileobj=archive.stdout,mode="r|") as t:
            for m in t:
                path=Path(m.name)
                require(not path.is_absolute() and ".." not in path.parts,"unexpected tracked path")
                if m.isdir():
                    (dst/path).mkdir(parents=True,exist_ok=True)
                else:
                    require(m.isfile(),"diagnostic source must be a regular tracked file")
                    (dst/path).parent.mkdir(parents=True,exist_ok=True)
                    with (dst/path).open("xb") as outset, t.extractfile(m) as source:
                        shutil.copyfileobj(source,outset)
                    (dst/path).chmod(m.mode & 0o777)
        require(archive.wait()==0,"could not export pinned Android source")
    manifest=(dst/"tools/p1/AndroidManifest.xml").read_text()
    require("CAMERA" not in manifest and "SensorLab" not in manifest,"not a camera-free manifest")
    (dst/"app/src/main/AndroidManifest.xml").write_text(manifest)
    gradle=dst/"app/build.gradle.kts"
    content=gradle.read_text()
    anchor='        applicationId = if (deviceTest) "com.silverlab.film.test042" else "com.silverlab.film"'
    require(content.count(anchor)==1,"unexpected diagnostic applicationId template")
    line='        check(deviceTest) { "v0.42 grain QA requires -PsilverlabDeviceTest=true" }'
    gradle.write_text(content.replace(anchor,line+"\n"+anchor))
    probe=Path(__file__).with_name("v042_grain_a1_probe.kt")
    shutil.copyfile(probe,dst/"app/src/main/java/com/silverlab/film/Probe.kt")
    (dst/"qa-a1-receipt.json").write_text(json.dumps(dict(
        revision=revision,probe_sha256=hashlib.sha256(probe.read_bytes()).hexdigest(),
        required_package="com.silverlab.film.test042",data="entirely synthetic; no DNG",
        shader_sha256={str(p.relative_to(dst)):hashlib.sha256(p.read_bytes()).hexdigest()
                       for p in (dst/"app/src/main/cpp/shaders").rglob("*") if p.is_file()},
    ),sort_keys=True,indent=2)+"\n")

if __name__=="__main__":
    p=argparse.ArgumentParser()
    sub=p.add_subparsers(dest="action",required=True)
    sub.add_parser("selfcheck")
    build=sub.add_parser("prepare")
    build.add_argument("revision");build.add_argument("scratch",type=Path)
    unpack=sub.add_parser("extract")
    unpack.add_argument("archive",type=Path);unpack.add_argument("output",type=Path)
    report=sub.add_parser("analyze")
    report.add_argument("folder",type=Path)
    args=p.parse_args()
    if args.action=="selfcheck": selfcheck()
    elif args.action=="prepare": prepare(Path.cwd().resolve(),args.scratch,args.revision)
    elif args.action=="extract": extract(args.archive,args.output)
    else: print(json.dumps(run(args.folder),sort_keys=True,allow_nan=False))
