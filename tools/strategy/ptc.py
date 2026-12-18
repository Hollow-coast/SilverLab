#!/usr/bin/env python3
"""C05 photon-transfer pilot: independent native Bayer pairs, pre-ISP DN."""
import argparse
import csv
from collections import defaultdict
import json
import math
from pathlib import Path
import random
import re
import statistics as stats
import sys
from ptc_dng import NativeDng, RawError

SCHEMA="silverlab.ptc/1"
MAX_PAIRS=300
MAX_ROI=262_144
MAX_CLIPPED=.01
MIN_TRAIN=6
MIN_HOLDOUT=2
MIN_SPAN=.15
LABEL=re.compile(r"^[A-Za-z0-9_.-]{1,64}$")


def require(ok,message):
    if not ok: raise RawError(message)


def scalar(v):
    return type(v) in (int,float) and math.isfinite(v)


def label(v):
    return type(v) is str and bool(LABEL.fullmatch(v))


def eq(a,b):
    return math.isclose(a,b,rel_tol=1e-5,abs_tol=1e-9)


def no_duplicates(pairs):
    out={}
    for k,v in pairs:
        require(k not in out,"duplicate JSON manifest key")
        out[k]=v
    return out


def manifest(file):
    require(file.stat().st_size<=1_000_000,"manifest exceeds byte budget")
    spec=json.loads(file.read_text(encoding="utf-8"),object_pairs_hook=no_duplicates)
    require(isinstance(spec,dict) and spec.get("schema")==SCHEMA,"expected "+SCHEMA)
    require(spec.get("dataset_kind") in ("synthetic","native"),"declare synthetic or native dataset_kind")
    for k in ("module","mode","gain_token"):
        require(label(spec.get(k)),f"declare safe nonpersonal {k}")
    iso=spec.get("iso")
    require(type(iso) is int and 0<iso<=1_000_000,"declare one ISO per manifest")
    roi=spec.get("roi")
    require(isinstance(roi,list) and len(roi)==4 and all(type(z) is int and z>=0 and z%2==0 for z in roi),
            "ROI must be even [x,y,width,height] in native pixels")
    require(min(roi[2:])>=32 and roi[2]*roi[3]<=MAX_ROI,"ROI area/side outside pilot")
    pairs=spec.get("pairs")
    require(isinstance(pairs,list) and MIN_TRAIN+MIN_HOLDOUT+1<=len(pairs)<=MAX_PAIRS,"pair count outside pilot")
    for row in pairs:
        require(isinstance(row,dict),"pair must be an object")
        require(row.get("kind") in ("dark","train","holdout") and label(row.get("level")),"invalid pair kind/level")
        seconds=row.get("exposure_seconds")
        require(scalar(seconds) and 0<seconds<=600,"declare per-pair exposure_seconds")
        require(row.get("iso",iso)==iso and row.get("gain_token",spec["gain_token"])==spec["gain_token"],
                "mixed ISO/gain in manifest")
        require(row.get("mode",spec["mode"])==spec["mode"] and row.get("module",spec["module"])==spec["module"],
                "mixed module/readout mode in manifest")
        files=row.get("files")
        require(isinstance(files,list) and len(files)==2 and all(type(x) is str and 0<len(x)<=512 for x in files),
                "pair needs two relative file names")
    if spec["dataset_kind"]=="native":
        require(spec.get("capture")=="single-linear-bayer-native","native dataset must explicitly attest single linear Bayer capture")
    return spec


def local_file(root,name):
    raw=Path(name)
    require(not raw.is_absolute() and ".." not in raw.parts,"pair path must stay under manifest directory")
    p=(root/raw).resolve()
    require(p.is_relative_to(root) and p.is_file(),"pair file missing or outside manifest directory")
    return p


def burst_pair(a,b,roi):
    ma,mb=a.metadata,b.metadata
    require(ma.sites==mb.sites and ma.black==mb.black and ma.white==mb.white,"pair disagrees on CFA or black/white level")
    out=[[0,0,0,0,0,0] for _ in range(4)] # n, A, B, diff, diff², clip
    x,y,w,h=roi
    for m in (ma,mb):
        t,l,bt,r=m.active
        require(x>=l and y>=t and x+w<=r and y+h<=bt,"ROI outside ActiveArea")
    # Compare four quadrants of each original separately. Equal global means
    # cannot reveal a stable shadow or opposite gradients in a pair.
    tiles=[[[0,0,0] for _ in range(4)] for _ in range(4)]
    for j in range(h):
        line_a,line_b=a.row(y+j,x,w),b.row(y+j,x,w)
        rows=out[(j%2)*2:(j%2)*2+2]
        for i,(v,z) in enumerate(zip(line_a,line_b)):
            acc=rows[i%2]
            if min(v,z)<=0 or max(v,z)>=ma.white:
                acc[5]+=1
                continue
            tile=tiles[2*(j%2)+i%2][2*(j>=h//2)+(i>=w//2)]
            tile[0]+=1;tile[1]+=v;tile[2]+=z
            diff=v-z
            acc[0]+=1;acc[1]+=v;acc[2]+=z;acc[3]+=diff;acc[4]+=diff*diff
    result={}
    for site, (n,sa,sb,sd,ss,clipped) in zip(ma.sites,out):
        require(n>=256 and clipped/(n+clipped)<=MAX_CLIPPED,"clipped or insufficient native CFA samples: "+site)
        v=(ss-sd*sd/n)/(2*(n-1))
        quadrants=tiles[ma.sites.index(site)]
        require(all(q[0] for q in quadrants),"missing quadrant")
        span=max(max(means)-min(means) for means in
                 ([q[k]/q[0] for q in quadrants] for k in (1,2)))
        result[site]={"quadrant_span_dn":span,"sample_count":n,"clip_fraction":clipped/(n+clipped),"mean_dn":(sa+sb)/(2*n),
                      "mean_a_minus_b_dn":sd/n,"temporal_variance_dn2":v}
    return result


def read_all(file,spec):
    root=file.parent.resolve()
    seen=set()
    model=None
    groups={}
    pair_results=[]
    for no,p in enumerate(spec["pairs"],1):
        key=p["kind"],p["level"]
        for (kind,level) in groups:
            require(level!=p["level"] or kind==p["kind"],"train/holdout/dark labels must be disjoint")
        g=groups.setdefault(key,{"seconds":p["exposure_seconds"],"pairs":[]})
        require(eq(g["seconds"],p["exposure_seconds"]),"one level must use matching shutter")
        try:
            files=[local_file(root,f) for f in p["files"]]
            with NativeDng(files[0]) as a, NativeDng(files[1]) as b:
                digests=[]
                for f in (a,b):
                    m=f.metadata
                    require(m.iso==spec["iso"],"decoded ISO missing or incompatible")
                    require(m.exposure_s is not None and eq(m.exposure_s,g["seconds"]),
                            "decoded shutter missing or differs from manifest/matching pair")
                    require(m.model or m.unique_model,"need camera model identity metadata")
                    if spec["dataset_kind"]=="native":
                        identity=" ".join(z for z in (m.make,m.model,m.unique_model) if isinstance(z,str))
                        require(not re.search(r"(?:\bqa\b|synthetic|fixture|simulation)",identity,re.I),
                                "synthetic/test identity refused for native interpretation")
                    key_model=(m.width,m.height,m.active,m.sites,m.black,m.white,m.make,m.model,m.unique_model)
                    if model is None: model=key_model
                    require(model==key_model,"mixed camera model, CFA, active raster or native DN scales")
                    file_sha,native_sha=f.digests()
                    require(native_sha not in seen,"duplicate CFA payload even if the TIFF header differs")
                    seen.add(native_sha)
                    digests.append({"sha256":file_sha,"native_sha256":native_sha,
                                    "noise_reduction_applied":m.noise_reduction})
                values=burst_pair(a,b,spec["roi"])
                row={"pair":no,"kind":p["kind"],"level":p["level"],"exposure_seconds":g["seconds"],
                     "sources":digests,"sites":values}
                g["pairs"].append(row)
                pair_results.append(row)
        except RawError as ex:
            raise RawError(f"pair {no} ({p['kind']}/{p['level']}): {ex}") from None
        except OSError:
            raise RawError(f"pair {no}: cannot open native fixture") from None
    return model,groups,pair_results


def avg_spread(interval):
    vals=list(interval)
    return stats.mean(vals),stats.stdev(vals) if len(vals)>1 else None


def fit(points):
    # Weighted by squared observed level variance, with a floor. Kept
    # deterministic and auditable; no holdout data enters the fit or weights.
    ws=[n/max(v,1.0)**2 for x,v,n in points]
    total=sum(ws)
    mx=sum(w*p[0] for w,p in zip(ws,points))/total
    mv=sum(w*p[1] for w,p in zip(ws,points))/total
    xx=sum(w*(p[0]-mx)**2 for w,p in zip(ws,points))
    require(xx>0,"zero weighted dynamic span")
    slope=sum(w*(p[0]-mx)*(p[1]-mv) for w,p in zip(ws,points))/xx
    offset=mv-slope*mx
    residual=sum(w*(p[1]-(slope*p[0]+offset))**2 for w,p in zip(ws,points))
    return slope,offset,residual


def conditional_ci(levels,seed):
    # Resample independent *pairs within each training level*. If none are
    # replicated, do not manufacture a repeatability interval.
    repeated=sum(len(rows)>1 for rows in levels)
    if repeated<3:
        return None
    rng=random.Random(seed)
    slopes,offsets=[],[]
    for _ in range(256):
        draws=[[rng.choice(level) for _ in level] for level in levels]
        k,o,_=fit([(stats.mean(x for x,v in r),stats.mean(v for x,v in r),len(r)) for r in draws])
        slopes.append(k);offsets.append(o)
    return {"method":"seeded pair bootstrap conditional on these training levels, not hardware certification",
            "replicated_training_levels":repeated,
            "slope_interval_95":[sorted(slopes)[6],sorted(slopes)[249]],
            "offset_interval_95":[sorted(offsets)[6],sorted(offsets)[249]]}


def analyse(spec,model,groups,pairs):
    w,h,active,sites,black,white,make,device,unique=model
    dark_groups=[g for (k,l),g in groups.items() if k=="dark"]
    training=[(l,g) for (k,l),g in groups.items() if k=="train"]
    holdout=[(l,g) for (k,l),g in groups.items() if k=="holdout"]
    require(len(training)>=MIN_TRAIN and len(holdout)>=MIN_HOLDOUT,"need at least six fit + two independent holdout levels")
    def matching(t):
        rows=[r for g in dark_groups if eq(t,g["seconds"]) for r in g["pairs"]]
        require(bool(rows),"missing paired dark at one or more flat shutter durations")
        return rows
    result={}
    for i,site in enumerate(sites):
        rows=[]
        boot=[]
        for (kind,level),g in groups.items():
            dr=matching(g["seconds"])
            offset=stats.mean(r["sites"][site]["mean_dn"] for r in dr)
            values=[]
            for pair in g["pairs"]:
                m=pair["sites"][site]
                x=m["mean_dn"]-offset if kind!="dark" else 0.
                require(kind=="dark" or m["quadrant_span_dn"]<=max(2.,.10*x),
                        f"{site}/{level}: flat quadrant span exceeds 2 DN or 10% of signal")
                drift=abs(m["mean_a_minus_b_dn"])
                require(drift<=max(1.,.01*max(0.,x)),
                        f"{site}/{level}: pair frame mean drift exceeds 1 DN or 1% of net signal")
                require(kind=="dark" or x>0,f"{site}/{level}: nonpositive flat signal")
                values.append((x,m["temporal_variance_dn2"]))
                m["matching_dark_mean_dn"]=offset
                m["net_mean_dn"]=x
            x,sx=avg_spread(p[0] for p in values)
            v,sv=avg_spread(p[1] for p in values)
            rows.append({"kind":kind,"level":level,"exposure_seconds":g["seconds"],"pairs":len(values),
                         "net_mean_dn":x,"mean_repeat_sd_dn":sx,"temporal_variance_dn2":v,"repeat_sd_dn2":sv})
            if kind!="holdout": boot.append(values)
        fit_rows=[r for r in rows if r["kind"]!="holdout"]
        flat_fit=sorted(r["net_mean_dn"] for r in rows if r["kind"]=="train")
        flat_all=sorted(r["net_mean_dn"] for r in rows if r["kind"]!="dark")
        span=flat_fit[-1]-flat_fit[0]; usable=white-black[i]
        require(span>=max(64,MIN_SPAN*usable),f"{site}: insufficient native dynamic range")
        require(min(b-a for a,b in zip(flat_all,flat_all[1:]))>=max(2,.003*usable),
                f"{site}: independent flat levels not separated in measured DN")
        k,o,_=fit([(r["net_mean_dn"],r["temporal_variance_dn2"],r["pairs"]) for r in fit_rows])
        require(k>0 and o>0,f"{site}: non-positive fitted slope or intercept")
        y=stats.mean(r["temporal_variance_dn2"] for r in fit_rows)
        ss=sum((r["temporal_variance_dn2"]-y)**2 for r in fit_rows)
        residual=sum((k*r["net_mean_dn"]+o-r["temporal_variance_dn2"])**2 for r in fit_rows)
        r2=1-residual/ss if ss>0 else 0
        require(r2>=.97,f"{site}: poor linear fit")
        errors=[]
        for r in rows:
            pred=k*r["net_mean_dn"]+o
            r["predicted_variance_dn2"]=pred
            r["residual_dn2"]=r["temporal_variance_dn2"]-pred
            r["relative_error"]=abs(r["residual_dn2"])/max(r["temporal_variance_dn2"],.24)
            if r["kind"]=="holdout": errors.append(r["relative_error"])
        require(stats.median(errors)<=.15 and max(errors)<=.30,f"{site}: held-out variance inconsistent with model")
        dark=[r["temporal_variance_dn2"] for r in rows if r["kind"]=="dark"]
        dark_med=stats.median(dark)
        require(max(abs(o-v)/max(v,.24) for v in dark)<=.35,
                f"{site}: fitted intercept disagrees with matching dark noise")
        result[site]={"slope_k_dn2_per_dn":k,"intercept_temporal_dn2":o,"usable_dn":usable,
                      "normalized_s":k/usable,"normalized_o":o/usable**2,
                      "training_span_dn":span,"weighted_fit_unweighted_r2":r2,
                      "training_rmse_dn2":math.sqrt(residual/len(fit_rows)),
                      "holdout_median_relative_error":stats.median(errors),"holdout_max_relative_error":max(errors),
                      "matched_dark_variance_median_dn2":dark_med,"dark_temporal_rms_dn":math.sqrt(dark_med),
                      "low_dark_below_0p24_dn2":dark_med<.24,"conditional_repeat_ci":conditional_ci(boot,51+i),
                      "electrons":None,"levels":rows}
    return {"schema":"silverlab.ptc-result/1","dataset_kind":spec["dataset_kind"],
            "outcome":"engineering_fit_not_hardware_certification",
            "module":spec["module"],"mode":spec["mode"],"iso":spec["iso"],"gain_token":spec["gain_token"],
            "source":{"make":make,"model":device,"unique_camera_model":unique,"dimensions":[w,h],"active_area":active},
            "roi":spec["roi"],"sites":result,"pairs":pairs,
            "limits":["samples are native DN before demosaic; no synthetic coefficient is used in rendering",
                      "temporal variance includes quantization and shutter-dependent dark contributions",
                      "do not infer read-electrons, quantum efficiency or post-ISP variance from this pilot"]}


def report_rows(result,path):
    with path.open("x",newline="",encoding="utf-8") as f:
        fields=("site","kind","level","pairs","exposure_seconds","net_mean_dn","mean_repeat_sd_dn",
                "temporal_variance_dn2","repeat_sd_dn2","predicted_variance_dn2","residual_dn2","relative_error")
        w=csv.DictWriter(f,fieldnames=fields);w.writeheader()
        for site,info in result["sites"].items():
            for r in info["levels"]: w.writerow({"site":site,**r})


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("manifest",type=Path)
    p.add_argument("--out",type=Path,required=True)
    p.add_argument("--csv",type=Path)
    a=p.parse_args()
    try:
        outs=[x.resolve() for x in (a.out,a.csv) if x]
        require(len(set(outs))==len(outs) and all(x.suffix in (".json",".csv") for x in outs),
                "result files must be distinct .json/.csv outputs")
        require(all(not x.exists() for x in outs),"refusing to overwrite existing output (including earlier measurements)")
        root=a.manifest.resolve()
        spec=manifest(root)
        result=analyse(spec,*read_all(root,spec))
        if a.csv: report_rows(result,a.csv)
        with a.out.open("x",encoding="utf-8") as f: json.dump(result,f,indent=2,allow_nan=False);f.write("\n")
        for site,m in result["sites"].items():
            print(f"{site}: K={m['slope_k_dn2_per_dn']:.5g}, O={m['intercept_temporal_dn2']:.5g} DN²; "
                  f"held-out median={m['holdout_median_relative_error']:.1%}")
    except (RawError,ValueError,OverflowError,TypeError,OSError) as ex:
        message=str(ex) if isinstance(ex,RawError) else "cannot read/validate manifest, input or output"
        print("PTC rejected: "+message,file=sys.stderr)
        return 2
    return 0


if __name__=="__main__":
    sys.exit(main())
