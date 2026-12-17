#!/usr/bin/env python3
"""End-to-end linear slanted-edge SFR. Not an optical MTF or camera calibration."""
import argparse
from collections import defaultdict
import csv
import hashlib
import json
import math
from pathlib import Path
import re
import statistics
import struct
import sys

SCHEMA = "silverlab.slanted-edge/1"
TOKEN = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$")
TEST_IDS = re.compile(r"(synthetic|fixture|simulation|\bqa\b)", re.I)
MIN_SIDE, MAX_SIDE, MAX_PIXELS = 64, 1024, 262144
STEP, HALFWIDTH = .25, 16.
NF = 250
MIN_ANGLE, MAX_ANGLE = 2.5, 9.
SPACE = b" \t\r\n\v\f"


class Invalid(ValueError):
    pass


def need(ok, message):
    if not ok:
        raise Invalid(message)


def valid_id(x, name):
    need(isinstance(x,str) and TOKEN.fullmatch(x),f"invalid {name} ID")
    return x


def obj(x,name):
    need(isinstance(x,dict),f"missing {name} object")
    return x


def finite(x,lo,hi,name):
    need(type(x) in (int,float) and math.isfinite(x) and lo <= x <= hi,
         f"invalid {name}: expected {lo:g}..{hi:g}")
    return float(x)


def file_bytes(path,budget):
    with path.open("rb") as f:
        b=f.read(budget+1)
    need(0<len(b)<=budget,"input missing or exceeds byte budget")
    return b


def unique(pairs):
    result={}
    for k,v in pairs:
        need(k not in result,"duplicate manifest key")
        result[k]=v
    return result


def pgm(data):
    pos=0
    def token():
        nonlocal pos
        while pos<min(len(data),4096):
            if data[pos] in SPACE:
                pos+=1
            elif data[pos]==35:
                stop=data.find(b"\n",pos,min(len(data),4096))
                need(stop!=-1,"unterminated or long PGM comment")
                pos=stop+1
            else:
                break
        start=pos
        while pos<min(len(data),4096) and data[pos] not in SPACE and data[pos]!=35:
            pos+=1
        need(start<pos<4096,"invalid or oversized PGM header")
        return data[start:pos]

    need(token()==b"P5","input must be binary (16-bit big-endian) PGM P5")
    items=[token() for _ in range(3)]
    need(all(v.isdigit() and len(v)<=6 for v in items),"invalid PGM sizes or max value")
    w,h,maximum=map(int,items)
    need(MIN_SIDE<=min(w,h)<=max(w,h)<=MAX_SIDE and w*h<=MAX_PIXELS,
         "ROI too short or exceeds pixel budget")
    need(256<=maximum<=65535,"16-bit PGM required")
    need(pos<len(data) and data[pos] in SPACE,"missing PGM header/raster separator")
    # Only the required raster delimiter (CRLF accepted when the exact
    # length demands it). A lone CR may be followed by raster byte 0x0A.
    expected=2*w*h
    if len(data)-pos-1==expected:
        pos+=1
    elif data[pos:pos+2]==b"\r\n" and len(data)-pos-2==expected:
        pos+=2
    else:
        raise Invalid("PGM raster size differs from header")
    raster=memoryview(data)[pos:]
    native_hash=hashlib.sha256(struct.pack(">II",w,h))
    native_hash.update(raster)
    values=[x[0] for x in struct.iter_unpack(">H",raster)]
    need(max(values)<maximum and min(values)>0,"clipped or out-of-range guard codes")
    return [[v/maximum for v in values[i:i+w]] for i in range(0,w*h,w)],maximum,native_hash.hexdigest()


def mean(a):
    return math.fsum(a)/len(a)


def line_fit(points):
    x=mean([x for x,y in points])
    y=mean([y for x,y in points])
    xx=math.fsum((a-x)**2 for a,b in points)
    need(xx>0,"edge fit has no support")
    k=math.fsum((a-x)*(b-y) for a,b in points)/xx
    return k,y-k*x


def locate_edge(rows):
    n,m=len(rows),len(rows[0])
    side=max(6,m//8)
    plates=[(statistics.median(r[:side]),statistics.median(r[-side:])) for r in rows]
    plate_a=statistics.median(a for a,b in plates)
    plate_b=statistics.median(b for a,b in plates)
    polarity=1 if plate_b>plate_a else -1
    contrast_h=abs(plate_b-plate_a)
    contrast_m=contrast_h/(plate_a+plate_b)
    need(.06<=contrast_m<=.72 and contrast_h>=.025,"insufficient or excessive edge contrast (linear Michelson gate)")
    # Plateau drift, unlike random sensor noise, changes the edge weighting
    # along one ROI. It should not be cancelled by row-by-row renormalization.
    for i in (0,1):
        mid=statistics.median(p[i] for p in plates)
        deviations=sorted(abs(p[i]-mid) for p in plates)
        need(deviations[int(.9*len(plates))] <= .09*contrast_h,
             "plateau not stationary along the edge")
    points=[]
    artifacts=0
    for y,row in enumerate(rows):
        delta=[polarity*(b-a) for a,b in zip(row,row[1:])]
        i=max(range(side-1,m-side),key=lambda j:delta[j])
        lo=max(0,i-8)
        hi=min(m-1,i+9)
        mass=math.fsum(delta[lo:hi])
        # Quantify concentrated signed step in an isolated neighborhood.
        # Another edge of appreciable amplitude, including the same polarity,
        # must not masquerade as a longer trail of the fitted LSF.
        local_step=polarity*(plates[y][1]-plates[y][0])
        far=max((abs(sum(delta[j:j+3])) for j in range(side-1,m-side-2)
                 if j+3<=lo or j>=hi),default=0.)
        if far>.14*contrast_h:
            artifacts+=1
            continue
        if .65*contrast_h<=mass<=1.24*contrast_h and abs(local_step-contrast_h)<=.21*contrast_h:
            x=math.fsum((j+.5)*delta[j] for j in range(lo,hi))/mass
            if side<x<m-1-side:
                points.append((y,x))
    need(artifacts<=.04*n,"secondary edge, textured plateau or large distant halo")
    need(len(points)>=.86*n,"single isolated edge not tracked through enough rows")
    k,b=line_fit(points)
    residuals=[x-k*y-b for y,x in points]
    med=statistics.median(residuals)
    mad=statistics.median(abs(r-med) for r in residuals)
    gate=max(.23,4.5*mad)
    good=[p for p,r in zip(points,residuals) if abs(r-med)<=gate]
    need(len(good)>=.86*n,"edge trajectory fit rejected too many rows")
    k,b=line_fit(good)
    residual=[(y,x-k*y-b) for y,x in good]
    rms=math.sqrt(mean([e*e for y,e in residual]))
    need(rms<=.19,"edge trajectory is curved, wavy or poorly resolved")
    for i in range(4):
        section=[e for y,e in residual if i*n/4 <= y < (i+1)*n/4]
        need(len(section)>=.72*n/4 and abs(mean(section))<=.13,"edge fit/coverage changes with ROI position")
    angle=math.degrees(math.atan(abs(k)))
    need(MIN_ANGLE<=angle<=MAX_ANGLE,"edge angle lacks usable subpixel phases or exceeds pilot range")
    norm=math.hypot(1,k)
    need(min(b,b+(n-1)*k,m-1-b,m-1-b-(n-1)*k)>=HALFWIDTH*norm+1,
         "edge too close to ROI boundary for the full LSF window")
    return k,b,rms,len(good),angle,polarity,plate_a,plate_b


def cross(curve, target, usable):
    valid=[(f,m) for f,m in curve if f<=usable+1e-12]
    for i,((f0,a),(f1,b)) in enumerate(zip(valid,valid[1:])):
        if a>=target and a>b and b<=target:
            # A crossing at Nyquist can use its immediate downward bracket;
            # farther inside, avoid isolated one-bin numerical dips.
            future=valid[i+2:i+4]
            if not future or all(x<=target+.012 for f,x in future):
                t=f0+(a-target)*(f1-f0)/(a-b)
                return {"cycles_per_pixel":t,"reason":None,"bracket_cycles_per_pixel":[f0,f1]}
    return {"cycles_per_pixel":None,"reason":"not_reached_in_usable_band","bracket_cycles_per_pixel":None}


def sfr(rows, orientation):
    # The caller describes orientation; contrast, phases and fit independently
    # confirm that this description matches one isolated edge in the ROI.
    horiz=orientation=="near_horizontal"
    if horiz:
        rows=[list(v) for v in zip(*rows)]
    k,b,rms,count,angle,polarity,left,right=locate_edge(rows)
    norm=math.hypot(1,k)
    bins=int(2*HALFWIDTH/STEP)
    sums,counts,phases=[0.]*bins,[0]*bins,[0]*4
    for y,row in enumerate(rows):
        center=b+k*y
        phases[int(math.floor((center%1)*4))%4]+=1
        for x,v in enumerate(row):
            d=(x-center)/norm
            j=math.floor((d+HALFWIDTH)/STEP)
            if 0<=j<bins:
                sums[j]+=v
                counts[j]+=1
    need(min(phases)>=.095*len(rows) and min(counts)>=max(4,len(rows)//12),
         "insufficient phase or ESF bin coverage; no infilling")
    a=[s/n for s,n in zip(sums,counts)]
    lo,hi=mean(a[:16]),mean(a[-16:])
    contrast=polarity*(hi-lo)
    need(contrast>=.025 and abs(contrast-abs(right-left))<=.13*contrast,
         "ESF plateaus or DC inconsistent with the isolated step")
    normal_esf=[(u-lo)/(hi-lo) for u in a]
    overshoot=max(0.,max(normal_esf)-1.,-min(normal_esf))
    need(overshoot<=.085,"strong halo, ringing or overshoot; not a trustworthy linear SFR")
    # The signed first difference is an LSF sample centered between adjacent
    # ESF bin centers. Fixed Tukey-like window: full gain for |d|<=12 px,
    # cosine taper to zero at 16 px. Never rectify the LSF or monotonicize SFR.
    ls=[]
    negative_lsf=0.
    for i,(z,t) in enumerate(zip(normal_esf,normal_esf[1:])):
        x=-HALFWIDTH+(i+1)*STEP
        radius=abs(x)
        taper=1. if radius<=12 else .5*(1+math.cos(math.pi*(radius-12)/4.))
        g=(t-z)*taper
        negative_lsf+=max(0.,-g)
        ls.append((x,g))
    dc=math.fsum(g for x,g in ls)
    need(.90<=dc<=1.10,"untrustworthy signed LSF DC")
    need(negative_lsf<=.22,"strong ringing or high LSF noise")
    # Tiny coherent high-frequency ripple is reported but not suppressed.
    usable=.5 if overshoot<=.04 and negative_lsf<=.12 else .4
    curve=[]
    for i in range(NF+1):
        f=.5*i/NF
        ang=2*math.pi*f
        real=math.fsum(g*math.cos(ang*x) for x,g in ls)
        imag=math.fsum(g*math.sin(ang*x) for x,g in ls)
        t=math.pi*f*STEP
        # The exact gain reciprocal of this first difference. Its maximum
        # at native Nyquist is only ~1.026; avoid division at f=0.
        correction=t/math.sin(t) if i else 1.
        curve.append((f,math.hypot(real,imag)*correction/dc))
    nx,ny=polarity/norm,-polarity*k/norm
    if horiz:
        nx,ny=ny,nx
    return {"edge_fit":{"orientation":orientation,"angle_from_axis_deg":angle,
                        "normal_xy_dark_to_bright":[nx,ny],"rms_edge_error_px":rms,
                        "accepted_scan_lines":count,"total_scan_lines":len(rows),"phase_counts":phases,
                        "polarity_along_processed_axis":"rising" if polarity>0 else "falling"},
            "esf":{"step_px":STEP,"start_px":-HALFWIDTH+.5*STEP,
                   "signal_relative_to_plateaus":normal_esf,"sample_counts":counts,
                   "contrast_michelson":abs(hi-lo)/(hi+lo),"overshoot_fraction":overshoot},
            "lsf":{"signed_dc_after_window":dc,"negative_mass_fraction":negative_lsf},
            "native_nyquist_cycles_per_pixel":.5,"usable_max_cycles_per_pixel":usable,
            "quality":("accepted" if usable==.5 else "accepted_reduced_band_ringing_noise"),
            "mtf50":cross(curve,.5,usable),"mtf10":cross(curve,.1,usable),"curve":curve}


def scales(s):
    s=obj(s,"sampling")
    layout=s.get("layout")
    stride=s.get("source_pixel_stride")
    need(isinstance(stride,list) and len(stride)==2 and all(type(x) is int for x in stride)
         and ((layout=="mono_plane" and stride==[1,1]) or (layout=="single_cfa_site" and stride==[2,2])),
         "sampling layout/stride unknown; do not report CFA subsampling as native full frame")
    ip=s.get("image_sample_pitch_um")
    op=s.get("object_sample_pitch_um")
    mag=s.get("projection_magnification")
    if ip is not None:
        ip=finite(ip,.01,100000,"image sample pitch µm")
        valid_id(s.get("image_pitch_evidence_id"),"image pitch calibration")
    if op is not None:
        op=finite(op,.01,100000,"object sample pitch µm")
        valid_id(s.get("object_pitch_evidence_id"),"object pitch calibration")
    if mag is not None:
        mag=finite(mag,.0001,1000,"projection magnification")
        valid_id(s.get("magnification_evidence_id"),"magnification calibration")
    derived=False
    if ip is not None and mag is not None:
        if op is None:
            op=finite(ip/mag,.01,100000,"derived object sample pitch µm")
            derived=True
        else:
            need(abs(ip/mag-op)<=.01*op,"image/object scale and magnification disagree")
    return {"layout":layout,"source_pixel_stride":stride,"image_sample_pitch_um":ip,
            "object_sample_pitch_um":op,"object_pitch_derived_from_image_and_magnification":derived,
            "projection_magnification":mag,
            "image_pitch_evidence_id":s.get("image_pitch_evidence_id") if ip is not None else None,
            "object_pitch_evidence_id":s.get("object_pitch_evidence_id") if op is not None and not derived else None,
            "magnification_evidence_id":s.get("magnification_evidence_id") if mag is not None else None}


def parse(data):
    s=obj(json.loads(data,object_pairs_hook=unique),"manifest")
    need(s.get("schema")==SCHEMA,f"expected {SCHEMA}")
    prov=s.get("provenance")
    need(prov in ("synthetic","measurement_supplied"),"declare acquisition provenance")
    need(s.get("mode") in ("camera","scanner"),"declare camera or scanner end-to-end scope")
    capture=obj(s.get("capture"),"capture")
    inside={}
    for f in ("device_id","module_id","focus_id","evidence_id"):
        inside[f]=valid_id(capture.get(f),f)
    if prov=="measurement_supplied":
        need(not any(TEST_IDS.search(v) for v in inside.values()),"synthetic fixture cannot be promoted to supplied measurement")
    a=capture.get("aperture_f_number")
    inside["aperture_f_number"]=finite(a,.1,256,"aperture f-number") if a is not None else None
    need(capture.get("linear") is True and capture.get("sharpened") is False and
         capture.get("resampled") is False and type(capture.get("gamma")) in (int,float) and capture["gamma"]==1,
         "need explicitly linear, unsharpened, unresampled grayscale; reject gamma/JPEG/RAW+")
    units=scales(s.get("sampling"))
    rows=s.get("records")
    need(isinstance(rows,list) and 1<=len(rows)<=36,"need 1..36 ROI records")
    seen_ids,seen_repeats,seen_source_frames,groups=set(),set(),set(),{}
    for r in rows:
        obj(r,"record")
        id_,group,rep,field=(valid_id(r.get(k),k) for k in ("id","group","repeat","field_id"))
        need(id_ not in seen_ids and (group,rep) not in seen_repeats,"duplicate ROI record or repeat ID")
        seen_ids.add(id_)
        seen_repeats.add((group,rep))
        source_id=r.get("source_frame_id")
        if source_id is not None or prov=="measurement_supplied":
            valid_id(source_id,"original source frame")
            need((group,source_id) not in seen_source_frames,
                 "original frame reused as a repeat within the same group")
            seen_source_frames.add((group,source_id))
        f=r.get("file")
        need(isinstance(f,str) and 1<=len(f)<=512 and not Path(f).is_absolute() and
             ".." not in Path(f).parts and Path(f).suffix.lower()==".pgm","ROI path must be a relative PGM below the manifest directory")
        orientation=r.get("orientation")
        need(orientation in ("near_vertical","near_horizontal"),"declare near_vertical or near_horizontal orientation")
        need(groups.setdefault(group,(field,orientation))==(field,orientation),"repeat group differs in field/orientation")
        origin=r.get("roi_origin_px")
        need(isinstance(origin,list) and len(origin)==2 and all(type(v) is int and 0<=v<=100000 for v in origin),
             "invalid native crop origin")
    return s,inside,units


def analyze(manifest, root):
    s,capture,unit=parse(manifest)
    recs=[]
    groups=defaultdict(list)
    seen=set()
    setup_maxval=None
    rejects=0
    base=root.resolve()
    for r in s["records"]:
        label={k:r[k] for k in ("id","group","repeat","field_id","orientation","roi_origin_px")}
        label["source_frame_id"]=r.get("source_frame_id")
        path=(base/r["file"]).resolve()
        need(path.is_relative_to(base),"ROI resolved outside the manifest directory")
        try:
            data=file_bytes(path, 2*MAX_PIXELS+4096)
        except OSError:
            raise Invalid("cannot read declared PGM ROI") from None
        sha=hashlib.sha256(data).hexdigest()
        try:
            rows,maximum,raw_sha=pgm(data)
            need(raw_sha not in seen,"duplicate ROI payload (even if PGM header differs)")
            seen.add(raw_sha)
            if setup_maxval is None:
                setup_maxval=maximum
            need(maximum==setup_maxval,"inconsistent maxval for the same acquisition setup")
            detail=sfr(rows,r["orientation"])
        except Invalid as e:
            rejects+=1
            result={**label,"status":"rejected_roi","reason":str(e),"input_sha256":sha}
        else:
            ip,op=unit["image_sample_pitch_um"],unit["object_sample_pitch_um"]
            for k in ("mtf50","mtf10"):
                metric=detail[k]
                f=metric["cycles_per_pixel"]
                metric["cycles_per_image_mm"]=f*1000/ip if f is not None and ip else None
                metric["cycles_per_object_mm"]=f*1000/op if f is not None and op else None
            result={**label,"status":"accepted_sfr","size_px":[len(rows[0]),len(rows)],"input_sha256":sha,**detail}
        groups[r["group"]].append(result)
        recs.append(result)
    summary={}
    for name,items in groups.items():
        vals=[q["mtf50"]["cycles_per_pixel"] for q in items if q["status"]=="accepted_sfr" and
              q["mtf50"]["cycles_per_pixel"] is not None]
        m=mean(vals) if vals else None
        delta=(max(vals)-min(vals))/m if len(vals)>=3 and m is not None and m>0 else None
        state=("not_enough_eligible_repeats" if delta is None or len(vals)!=len(items) else
               "agrees_with_10_percent_target" if delta<=.10 else "repeatability_target_not_met")
        summary[name]={"state":state,"n":len(items),"n_mtf50":len(vals),"mean_mtf50_cycles_per_pixel":m,
                       "mtf50_sample_sd_cycles_per_pixel":statistics.stdev(vals) if len(vals)>=3 else None,
                       "mtf50_max_minus_min_over_mean":delta}
    return {"schema":"silverlab.slanted-edge-result/1","scope":"end_to_end_system_sfr_not_lens_mtf",
            "mode":s["mode"],"provenance":s["provenance"],
            "status":"has_rejected_roi" if rejects else "completed",
            "known_lens_mtf":None,"known_scanner_only_mtf":None,"traceable_uncertainty":None,
            "manifest_sha256":hashlib.sha256(manifest).hexdigest(),"capture":capture,"sampling":unit,
            "method":{"esf_oversample":4,"esf_step_px":STEP,"window_halfwidth_px":HALFWIDTH,
                      "lsf":"signed adjacent difference; fixed cosine tapered outer 4 px, normalize by DC",
                      "correction":"first difference gain reciprocal only; no sensor/pixel-aperture deconvolution",
                      "frequency":"cycles per effective input pixel along edge normal, native Nyquist 0.5",
                      "quality":"engineering gate, not ISO compliance"},
            "records":recs,"repeatability":summary}


def csv_summary(path,report):
    with path.open("x",encoding="utf8",newline="") as f:
        w=csv.writer(f)
        w.writerow(("id","group","field_id","orientation","quality","cycles_per_pixel",
                    "cycles_per_image_mm","cycles_per_object_mm","sfr"))
        ip,op=(report["sampling"][k] for k in ("image_sample_pitch_um","object_sample_pitch_um"))
        for row in report["records"]:
            if row["status"]=="accepted_sfr":
                for x,y in row["curve"]:
                    w.writerow((row["id"],row["group"],row["field_id"],row["orientation"],
                                "usable" if x<=row["usable_max_cycles_per_pixel"] else "diagnostic_only",
                                x,x*1000/ip if ip else None,x*1000/op if op else None,y))


def main(argv=None):
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("manifest",type=Path)
    p.add_argument("--out",type=Path,required=True)
    p.add_argument("--csv",type=Path)
    a=p.parse_args(argv)
    try:
        paths=[z.resolve() for z in (a.out,a.csv) if z is not None]
        need(len(paths)==len(set(paths)) and not any(x.exists() for x in paths),
             "use distinct fresh output filenames")
        need(a.out.suffix==".json" and (a.csv is None or a.csv.suffix==".csv"),
             "choose .json report and optional .csv SFR curves")
        source=a.manifest.resolve()
        report=analyze(file_bytes(source,128*1024),source.parent)
        with a.out.open("x",encoding="utf8") as f:
            json.dump(report,f,indent=2,allow_nan=False)
            f.write("\n")
        if a.csv is not None:
            csv_summary(a.csv,report)
        good=sum(r["status"]=="accepted_sfr" for r in report["records"])
        print(f"{report['mode']} / {report['provenance']}: {good}/{len(report['records'])} accepted end-to-end SFR ROIs")
        return 0 if report["status"]=="completed" else 3
    except Invalid as e:
        print(f"Slanted edge rejected: {e}",file=sys.stderr)
    except (ArithmeticError,OSError,ValueError,TypeError,RecursionError):
        print("Slanted edge rejected: invalid manifest, ROI, number or output path",file=sys.stderr)
    return 2


if __name__=="__main__":
    sys.exit(main())
