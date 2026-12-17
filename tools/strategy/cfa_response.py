#!/usr/bin/env python3
"""Measure finite-band DN/relative photon dose from native per-site CFA ROI summaries."""
import argparse
from bisect import bisect_right
import csv
import hashlib
import json
import math
from pathlib import Path
import re
import statistics
import sys

SCHEMA="silverlab.cfa-spectral/1"
SITES=("R","G1","G2","B")
ENERGY_RATE="relative_energy_rate_per_nm"
ENERGY_DOSE="relative_energy_dose_per_nm"
PHOTON_RATE="relative_photon_rate_per_nm"
PHOTON_DOSE="relative_photon_dose_per_nm"
UNITS=(ENERGY_RATE,ENERGY_DOSE,PHOTON_RATE,PHOTON_DOSE)
SPLITS=("train","holdout","holdout_mixture")
MAX_BYTES=4*1024*1024
MAX_LEAK=.02
MAX_INTERP_GAP_NM=25.
TARGET=.05
TOKEN=re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$")
HEX=re.compile(r"^[a-f0-9]{64}$")
TEST_ID=re.compile(r"(synthetic|fixture|simulation|\bqa\b)",re.I)


class Reject(ValueError):
    pass


def need(test,message):
    if not test:
        raise Reject(message)


def obj(x,name):
    need(isinstance(x,dict),f"missing {name} object")
    return x


def token(x,name):
    need(isinstance(x,str) and TOKEN.fullmatch(x),f"invalid {name} ID")
    return x


def number(x,lo,hi,name):
    need(type(x) in (int,float) and math.isfinite(x) and lo<=x<=hi,
         f"{name} needs finite {lo:g}..{hi:g}")
    return float(x)


def vector(x,count,lo,hi,name):
    need(isinstance(x,list) and len(x)==count,f"missing/inconsistent {name} length")
    return tuple(number(v,lo,hi,name) for v in x)


def bounds(x,name,lo=300,hi=1000):
    q,r=vector(x,2,lo,hi,name)
    need(q<r,f"reversed {name}")
    return q,r


def roi(x):
    need(isinstance(x,list) and len(x)==4 and all(type(z) is int and z>=0 and z%2==0 for z in x),
         "native ROI must be even [x,y,width,height]")
    a,b,w,h=x
    need(a<=100000 and b<=100000 and min(w,h)>=32 and w*h<=262144,"native ROI outside pilot limits")
    return x


def count(a,lo,hi,name):
    need(isinstance(a,list) and lo<=len(a)<=hi,f"need {lo}..{hi} {name}")
    return a


def unique(pairs):
    result={}
    for k,v in pairs:
        need(k not in result,"duplicate JSON key")
        result[k]=v
    return result


def digest(o):
    return hashlib.sha256(json.dumps(o,separators=(",",":"),sort_keys=True,allow_nan=False).encode()).hexdigest()


def around(a,b):
    return math.isclose(a,b,rel_tol=1e-6,abs_tol=1e-9)


def trap(x,y):
    return math.fsum((b-a)*.5*(u+v) for a,b,u,v in zip(x,x[1:],y,y[1:]))


def finite_interp(x,y,a):
    need(x[0]<=a<=x[-1],"interpolation outside observed support")
    i=min(len(x)-2,bisect_right(x,a)-1)
    return y[i]+(y[i+1]-y[i])*(a-x[i])/(x[i+1]-x[i])


def integrate_slice(w,p,a,b):
    x=[a]+[v for v in w if a<v<b]+[b]
    return trap(x,[finite_interp(w,p,v) for v in x])


def reference_band(d, scale_id):
    label=token(d.get("id"),"spectral band")
    unit=d.get("unit")
    split=d.get("split")
    need(unit in UNITS,"unsupported optical reference unit")
    need(split in SPLITS,"band split must be train, holdout, or holdout_mixture")
    need(d.get("scale_id")==scale_id,"incompatible or independently normalized optical reference scale")
    token(d.get("evidence_id"),"reference spectrum evidence")
    t=number(d.get("exposure_s"),.000001,600,"band shutter")
    raw_grid=count(d.get("wavelength_nm"),5,1601,"wavelength nodes")
    w=vector(raw_grid,len(raw_grid),300,1000,"wavelength_nm")
    steps=[b-a for a,b in zip(w,w[1:])]
    need(min(steps)>0 and max(steps)<=2,"wavelength grid must be strictly increasing at <=2 nm steps")
    spec=vector(d.get("values"),len(w),0,1e60,"optical reference")
    support=bounds(d.get("usable_support_nm"),"measured optical support")
    need(w[0]<=support[0]<support[1]<=w[-1] and
         all((u==v==0) or support[0]<=a<b<=support[1]
             for a,b,u,v in zip(w,w[1:],spec,spec[1:])),
         "wavelength grid and nonzero spectral segments do not cover the declared usable support")
    ranges=sorted(bounds(a,"source passband") for a in count(d.get("components_nm"),1,3,"source components"))
    need((split=="holdout_mixture" and len(ranges)>=2) or
         (split!="holdout_mixture" and len(ranges)==1),"narrow and mixture splits need distinct passband shapes")
    need(all(support[0]<=a<b<=support[1] and 4*max(steps)<=b-a<=32 for a,b in ranges) and
         all(b<c for (a,b),(c,e) in zip(ranges,ranges[1:])),
         "components must be resolved non-overlapping sub-bands within measured spectral support")
    energy=unit in (ENERGY_RATE,ENERGY_DOSE)
    rate=unit in (ENERGY_RATE,PHOTON_RATE)
    p=tuple(v*(x/550. if energy else 1.)*(t if rate else 1.) for x,v in zip(w,spec))
    dose=trap(w,p)
    need(dose>1e-12,"zero or unsupported photon dose on common reference scale")
    total_inside=math.fsum(integrate_slice(w,p,a,b) for a,b in ranges)
    leaked=max(0.,1-total_inside/dose)
    stated=number(d.get("declared_leak_fraction"),0,1,"declared leak fraction")
    need(leaked<=MAX_LEAK and abs(leaked-stated)<=.003,"spectral leakage excessive or contradicts declared reference")
    # Exact centroid of the piecewise-linear photon spectrum, not the LED label.
    moment=math.fsum((b-a)*((2*a+b)*u+(a+2*b)*v)/6 for a,b,u,v in zip(w,w[1:],p,p[1:]))
    return {"id":label,"split":split,"dose":dose,"center_nm":moment/dose,"spectrum":p,"wavelength_nm":w,
            "support_nm":support,"exposure_s":t,"unit":unit,
            "max_step_nm":max(steps),"components_nm":ranges,"leak_fraction":leaked,
            "photon_equivalent_width_nm":dose/max(p),"input_spectrum_sha256":digest(d["wavelength_nm"]+d["values"])}


def parse_frame(f,s,temperature,t,seen_id,seen_sha):
    f=obj(f,"frame")
    capture=s["capture"]
    fid=token(f.get("id"),"native frame")
    need(fid not in seen_id,"repeated native frame ID")
    seen_id.add(fid)
    sha=f.get("sha256")
    if sha is not None or s["provenance"]=="measurement_supplied":
        need(isinstance(sha,str) and HEX.fullmatch(sha),"need valid original native pixel-payload SHA-256")
        need(sha not in seen_sha,"reused native frame payload / SHA-256")
        seen_sha.add(sha)
    if s["provenance"]=="measurement_supplied":
        need(not TEST_ID.search(fid),"synthetic native frame identity cannot be called measured")
    for k in ("iso","gain_id","module_id","geometry_id","mode"):
        need(type(f.get(k)) is type(capture[k]) and f[k]==capture[k],"unmatched module/geometry/ISO/gain/readout")
    need(roi(f.get("roi"))==s["roi"],"native ROI moved between reference samples")
    need(around(number(f.get("exposure_s"),.000001,600,"native shutter"),t),"frame exposure does not match its reference")
    temp=number(f.get("temperature_c"),-10,65,"sensor/bench temperature")
    need(abs(temp-temperature)<=1.,"temperature differs from declared setup")
    lo,hi=s["native_range_dn"]
    data=obj(f.get("sites"),"native Bayer sites")
    need(set(data)==set(SITES),"keep R/G1/G2/B as four independent site accumulations")
    record={}
    for site in SITES:
        a=obj(data[site],f"{site} ROI stats")
        u=number(a.get("min_dn"),lo,hi,"minimum site DN")
        v=number(a.get("max_dn"),lo,hi,"maximum site DN")
        m=number(a.get("mean_dn"),lo,hi,"mean site DN")
        sd=number(a.get("sd_dn"),0,hi-lo,"site spatial SD")
        need(type(a.get("clipped")) is int and a["clipped"]==0 and lo<u<=m<=v<hi and sd<=v-u+1e-8,
             "clipping, floor code, or inconsistent linear ROI statistics")
        record[site]={"mean_dn":m,"sd_dn":sd,"min_dn":u,"max_dn":v}
    return {"id":fid,"sha256":sha,"temperature_c":temp,"sites":record}


def mean_or_none(x):
    return statistics.mean(x) if x else None


def band_response(dark, signal, band):
    out={}
    for site in SITES:
        dark_dn=[r["sites"][site]["mean_dn"] for r in dark]
        base=statistics.mean(dark_dn)
        base_spatial=statistics.median(r["sites"][site]["sd_dn"] for r in dark)
        base_repeat=statistics.stdev(dark_dn)
        floor=max(1.,5*base_spatial,5*base_repeat)
        diff=[r["sites"][site]["mean_dn"]-base for r in signal]
        val=[x/band["dose"] for x in diff]
        count_ok=sum(v>floor for v in diff)
        ok=count_ok==len(diff)
        out[site]={"mean_net_dn":statistics.mean(diff),"net_dn_repeat_sd":statistics.stdev(diff),
                   "matching_dark_mean_dn":base,"matching_dark_spatial_sd_dn":base_spatial,
                   "matching_dark_repeat_sd_dn":base_repeat,"signal_floor_dn":floor,
                   "eligible_repeat_count":count_ok,"n_repeat":len(diff),
                   "dn_per_relative_photon_dose":statistics.mean(val) if ok else None,
                   "response_repeat_sd":statistics.stdev(val) if ok else None,
                   "status":"band_resolved" if ok else "below_floor_or_negative_net_signal"}
    return out


def predictor(training, band):
    x,y=tuple(zip(*training))
    if len(x)<4:
        return None,"not_enough_resolved_training_bands"
    if min(b-a for a,b in zip(x,x[1:]))<3:
        return None,"training_band_centers_not_distinct"
    a,b=band["support_nm"]
    if a<x[0] or b>x[-1]:
        return None,"outside_observed_training_support"
    if any(q-p>MAX_INTERP_GAP_NM and q>a and p<b for p,q in zip(x,x[1:])):
        return None,"unsupported_training_band_gap"
    w,s=band["wavelength_nm"],band["spectrum"]
    nodes=sorted({a,b,*(t for t in x if a<t<b),*(t for t in w if a<t<b)})
    vals=[]
    for z0,z1 in zip(nodes,nodes[1:]):
        m=.5*(z0+z1)
        def product(t):
            return finite_interp(w,s,t)*finite_interp(x,y,t)
        # Product of two linear interpolants is quadratic on each common
        # segment. Simpson integrates it exactly; no silently resampled bands.
        vals.append((z1-z0)*(product(z0)+4*product(m)+product(z1))/6)
    return math.fsum(vals)/band["dose"],"band_effective_prediction"


def holdout(bands):
    rows=[]
    for s in SITES:
        training=sorted((p["center_nm"],z) for p in bands if p["split"]=="train"
                        and (z:=p["sites"][s]["dn_per_relative_photon_dose"]) is not None)
        for band in bands:
            if band["split"]=="train":
                continue
            actual=band["sites"][s]["dn_per_relative_photon_dose"]
            pred,status=predictor(training,band) if actual is not None else (None,"heldout_signal_below_floor")
            err=abs(pred/actual-1) if pred is not None else None
            rows.append({"band_id":band["id"],"split":band["split"],"site":s,"status":status,
                         "predicted_dn_per_relative_photon_dose":pred,
                         "observed_dn_per_relative_photon_dose":actual,"absolute_relative_error":err})
    narrow=[r for r in rows if r["split"]=="holdout"]
    mixture=[r for r in rows if r["split"]=="holdout_mixture"]
    eligible=[r["absolute_relative_error"] for r in rows if r["absolute_relative_error"] is not None]
    informative=[r for r in rows if r["observed_dn_per_relative_photon_dose"] is not None]
    blocked=sum(r["absolute_relative_error"] is None for r in informative)
    complete=(not blocked and len({r["band_id"] for r in narrow})>=3 and bool(mixture)
              and all(any(r["site"]==s and r["absolute_relative_error"] is not None for r in mixture) for s in SITES)
              and all(sum(r["site"]==s and r["absolute_relative_error"] is not None for r in narrow)>=3 for s in SITES))
    stage=("compared" if complete else "partial_informative_support" if blocked else "insufficient_holdout_coverage")
    return {"model":"interpolation proxy of train band-effective summaries, not calibrated pointwise R",
            "status":stage,"target_abs_relative_error":TARGET,"evaluated_cases":len(eligible),
            "informative_cases":len(informative),"noninformative_below_floor_cases":len(rows)-len(informative),
            "unevaluated_informative_cases":blocked,
            "total_holdout_cases":len(rows),"enough_for_full_target":complete,
            "median_absolute_relative_error":statistics.median(eligible) if eligible else None,
            "max_absolute_relative_error":max(eligible) if eligible else None,
            "passes_engineering_target":complete and bool(eligible) and max(eligible)<=TARGET,
            "rows":rows}


def analyze(data):
    s=obj(json.loads(data,object_pairs_hook=unique),"CFA spectral manifest")
    need(s.get("schema")==SCHEMA,f"expected {SCHEMA}")
    need(s.get("provenance") in ("synthetic","measurement_supplied"),"declare synthetic or measurement_supplied")
    c=obj(s.get("capture"),"module capture")
    for k in ("module_id","geometry_id","mode","gain_id","focus_id","linearity_evidence_id"):
        token(c.get(k),k)
    need(type(c.get("iso")) is int and 1<=c["iso"]<=1_000_000,"declare fixed ISO")
    temperature=number(c.get("temperature_c"),-10,65,"capture temperature")
    if c.get("aperture_f_number") is not None:
        number(c["aperture_f_number"],.1,256,"aperture f-number")
    need(c.get("linear") is True and c.get("processing")=="single_native_bayer",
         "requires verified linear, single native Bayer, no HDR/RAW+/stack")
    roi(s.get("roi"))
    bounds(s.get("native_range_dn"),"verified linear DN range",0,65535)
    reference=obj(s.get("reference"),"reference dose")
    scale_id=token(reference.get("scale_id"),"common reference scale")
    token(reference.get("monitor_id"),"reference monitor")
    token(reference.get("evidence_id"),"reference evidence")
    need(reference.get("same_optical_plane") is True and reference.get("common_across_bands") is True and
         reference.get("unit_convention")=="relative_photon_unit_at_550nm",
         "need one measured relative reference scale, same optical plane, not independently peak-normalized LEDs")
    if s["provenance"]=="measurement_supplied":
        need(not any(TEST_ID.search(v) for v in (c["module_id"],c["linearity_evidence_id"],reference["monitor_id"],
                                                 reference["evidence_id"],scale_id)),
             "synthetic fixtures cannot be promoted to a supplied measurement")
    ids,hashes=set(),set()
    sets={}
    for d in count(s.get("dark_sets"),1,24,"matching dark sets"):
        obj(d,"dark set")
        k=token(d.get("id"),"dark set")
        need(k not in sets,"duplicate dark set ID")
        t=number(d.get("exposure_s"),.000001,600,"dark shutter")
        frames=[parse_frame(f,s,temperature,t,ids,hashes) for f in count(d.get("frames"),2,12,"independent dark captures")]
        sets[k]={"id":k,"exposure_s":t,"frames":frames}
    outputs=[]
    bands_seen=set()
    for x in count(s.get("bands"),1,64,"bands/holdouts"):
        x=obj(x,"band")
        b=reference_band(x,scale_id)
        need(b["id"] not in bands_seen,"duplicate optical band ID")
        bands_seen.add(b["id"])
        if s["provenance"]=="measurement_supplied":
            need(not any(TEST_ID.search(z) for z in (x["evidence_id"],b["id"])),"synthetic band identity declared a measurement")
        k=token(x.get("dark_set_id"),"matching dark reference")
        need(k in sets and around(sets[k]["exposure_s"],b["exposure_s"]),"missing dark/reference at matching exposure")
        d=sets[k]["frames"]
        signal=[parse_frame(f,s,temperature,b["exposure_s"],ids,hashes)
                for f in count(x.get("frames"),3,12,"independent signal captures")]
        temps=[r["temperature_c"] for r in d+signal]
        need(max(temps)-min(temps)<=1,"temperature drift within matched dark/signal block")
        b["sites"]=band_response(d,signal,b)
        b["dark_set_id"]=k
        b["signal_frames"]=signal
        outputs.append(b)
    sc=max((val for b in outputs if b["split"]=="train" for st in b["sites"].values()
            if (val:=st["dn_per_relative_photon_dose"]) is not None),default=0.)
    for b in outputs:
        for st in b["sites"].values():
            x=st["dn_per_relative_photon_dose"]
            st["one_common_weight"]=x/sc if sc>0 and x is not None else None
    check=holdout(outputs)
    report_bands=[{k:v for k,v in b.items() if k not in ("spectrum","wavelength_nm")} for b in outputs]
    return {"schema":"silverlab.cfa-spectral-result/1","provenance":s["provenance"],
            "scope":"finite_band_effective_response_of_one_module_not_a_pointwise_sensitivity_calibration",
            "status":"observations" if any(st["status"]=="band_resolved" for b in outputs for st in b["sites"].values()) else "below_floor",
            "manifest_sha256":hashlib.sha256(data).hexdigest(),
            "reference":{k:reference[k] for k in ("scale_id","monitor_id","evidence_id","unit_convention")},
            "module_capture":{k:c[k] for k in ("module_id","geometry_id","iso","gain_id","mode","focus_id",
                                              "linearity_evidence_id","temperature_c","aperture_f_number") if k in c},
            "roi_native_px":s["roi"],"verified_linear_dn_range":s["native_range_dn"],"dark_sets":list(sets.values()),
            "one_common_weight_divisor":sc or None,"electrons_per_photon":None,"absolute_qe":None,"traceable_uncertainty":None,
            "reports":report_bands,"heldout_band_prediction":check,
            "limits":["A band reports its measured photon-weighted average response, not a point sensitivity.",
                      "Cross-site weights share a single global divisor from resolved training bands.",
                      "Response repeat SD and detection floor are conditional engineering summaries, not traceable uncertainty.",
                      "No C07 measured receiver production profile or mobile rendering setting is exported."]}


def summarize(path,r):
    with path.open("x",encoding="utf8",newline="") as f:
        w=csv.writer(f)
        w.writerow(("band","split","site","photon_center_nm","equivalent_width_nm","leak_fraction",
                    "relative_photon_dose","mean_net_dn","dn_per_relative_photon_dose","one_common_weight","status"))
        for b in r["reports"]:
            for s,t in b["sites"].items():
                w.writerow((b["id"],b["split"],s,b["center_nm"],b["photon_equivalent_width_nm"],b["leak_fraction"],
                            b["dose"],t["mean_net_dn"],t["dn_per_relative_photon_dose"],t["one_common_weight"],t["status"]))


def main(argv=None):
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("manifest",type=Path)
    p.add_argument("--out",type=Path,required=True)
    p.add_argument("--csv",type=Path)
    a=p.parse_args(argv)
    try:
        paths=[x.resolve() for x in (a.out,a.csv) if x is not None]
        need(len(paths)==len(set(paths)) and not any(p.exists() for p in paths),"use distinct fresh output filenames")
        need(a.out.suffix==".json" and (a.csv is None or a.csv.suffix==".csv"),"use .json report and optional .csv summary")
        with a.manifest.open("rb") as f:data=f.read(MAX_BYTES+1)
        need(0<len(data)<=MAX_BYTES,"manifest missing or exceeds byte budget")
        r=analyze(data)
        with a.out.open("x",encoding="utf8") as f:
            json.dump(r,f,allow_nan=False,indent=2)
            f.write("\n")
        if a.csv:summarize(a.csv,r)
        pred=r["heldout_band_prediction"]
        print(f"{r['provenance']} / {r['status']}: {len(r['reports'])} finite spectral bands, "
              f"{pred['evaluated_cases']}/{pred['total_holdout_cases']} evaluable held-out site/band pairs")
        return 0 if r["status"]=="observations" else 3
    except Reject as e:
        print(f"CFA response rejected: {e}",file=sys.stderr)
    except (ArithmeticError,OSError,TypeError,ValueError,RecursionError):
        print("CFA response rejected: invalid manifest, statistic, units or destination",file=sys.stderr)
    return 2


if __name__=="__main__":
    sys.exit(main())
