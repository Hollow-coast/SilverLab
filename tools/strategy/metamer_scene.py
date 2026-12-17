#!/usr/bin/env python3
"""Construct bounded example scene metamers; never invert arbitrary RGB or calibrate film."""
import argparse
import csv
import hashlib
import json
import math
from pathlib import Path
import sys

from spectral_scan import (CHANNELS, MAX_INPUT, OVERLAP_FLOOR_NM, RECEIVER_UNITS, SOURCE_UNITS,
                           Invalid, adequate_sampling, band, digest, finite, identity, obj,
                           require, same_grid, sequence, source_info, spectral_data, unique_object,
                           wavelength_grid)

SCHEMA="silverlab.metamer-scene/1"
RAW_PAIR_TOL=1e-6
RANK_PIVOT_FLOOR=1e-6
FILM_SAME_RESPONSE=1e-9
MIN_INFORMATIVE_H=1e-10


def dot(a,b):
    return math.fsum(x*y for x,y in zip(a,b))


def norm(a):
    return math.sqrt(dot(a,a))


def project_null(v,q):
    x=tuple(v)
    # Second pass limits numerical drift for close-but-accepted rows.
    for _ in range(2):
        for a in q:
            d=dot(x,a)
            x=tuple(b-d*c for b,c in zip(x,a))
    return x


def orthonormal_rows(rows):
    if any(norm(x)<=1e-15 for x in rows):
        return (),[]
    remaining=[tuple(v/norm(x) for v in x) for x in rows]
    out=[]
    pivots=[]
    while remaining:
        rr=[project_null(x,out) for x in remaining]
        j=max(range(len(rr)),key=lambda i:norm(rr[i]))
        score=norm(rr[j])
        pivots.append(score)
        if score<RANK_PIVOT_FLOOR:
            return tuple(out),pivots
        out.append(tuple(q/score for q in rr[j]))
        remaining.pop(j)
    return tuple(out),pivots


def trapezoid_weights(x):
    z=[0.]*len(x)
    for i,(a,b) in enumerate(zip(x,x[1:])):
        z[i]+=.5*(b-a)
        z[i+1]+=.5*(b-a)
    return z


def check_continuous_support(d,grid,label):
    a,b=d["support_nm"]
    v=d["values"]
    require(all(u==z==0 or a<=x<y<=b for x,y,u,z in zip(grid,grid[1:],v,v[1:])),
            f"{label} has a nonzero spectral segment beyond declared support")
    return d


def load_illuminant(d,w,step):
    obj(d,"scene illuminant")
    source_info(d,"illuminant")
    same_grid(d.get("wavelength_nm"),w,"scene illuminant grid")
    require(d.get("unit") in SOURCE_UNITS,"scene illuminant unit must be energy or photons per nm")
    return check_continuous_support(spectral_data(d,w,step,"illuminant"),w,"illuminant")


def load_receiver(d,w,step,what):
    obj(d,what)
    source_info(d,what)
    require(d.get("representation")=="spectral_curve",
            f"{what} requires a sampled spectral curve, not RGB, CCT or finite-band averages")
    require(d.get("unit") in RECEIVER_UNITS,f"{what} responsivity basis must be energy or photon")
    same_grid(d.get("wavelength_nm"),w,what+" wavelength grid")
    names="channels" if what=="camera" else "layers"
    v=obj(d.get(names),names)
    require(set(v)==set(CHANNELS),f"{what} must define exactly r,g,b {names}")
    return {c:check_continuous_support(spectral_data(v[c],w,step,f"{what} {c}"),w,what) for c in CHANNELS}


def get_model(w,source,receiver,e_unit,r_unit):
    e=source["values"]
    quad=trapezoid_weights(w)
    e_peak=max(e)
    global_peak=max(max(receiver[c]["values"]) for c in CHANNELS)
    exponent=(1 if e_unit==SOURCE_UNITS[0] and r_unit==RECEIVER_UNITS[1] else
              -1 if e_unit==SOURCE_UNITS[1] and r_unit==RECEIVER_UNITS[0] else 0)
    raw={}
    normalized={}
    whites={}
    for c in CHANNELS:
        r=receiver[c]["values"]
        row=tuple(z*(a/e_peak)*(b/global_peak)*(nm/550.)**exponent for z,a,b,nm in zip(quad,e,r,w))
        white=math.fsum(row)
        require(white>OVERLAP_FLOOR_NM,"camera/film channel has no illuminant overlap above floor")
        raw[c]=row
        whites[c]=white
        normalized[c]=tuple(x/white for x in row)
    return raw,normalized,whites,exponent


def slopes(w,r):
    return tuple((b-a)/(y-x) for a,b,x,y in zip(r,r[1:],w,w[1:]))


def raised_cosine_basis(w,n):
    spacing=(w[-1]-w[0])/(n-1)
    require(spacing>=4,"basis centers too close for a bounded smooth search")
    def atom(x,center):
        a=abs((x-center)/spacing)
        return .5*(1+math.cos(math.pi*a)) if a<1 else 0.
    centers=[w[0]+i*spacing for i in range(n)]
    return tuple(tuple(atom(x,k) for x in w) for k in centers),centers


def allowed_step(w,rho,delta,slope_limit):
    # Positive step only. Call again with the signed negative direction.
    size=1.
    for b,d in zip(rho,delta):
        if d>0:
            size=min(size,(1-b)/d)
        elif d<0:
            size=min(size,b/-d)
    for b,d in zip(slopes(w,rho),slopes(w,delta)):
        if d>0:
            size=min(size,(slope_limit-b)/d)
        elif d<0:
            size=min(size,(slope_limit+b)/(-d))
    # Retreat a tiny distance from any active constraint; never clip individual
    # wavelengths because that would change the camera projection.
    return max(0.,size)*(1-1e-7)


def physical_state(rho,w,slope_limit,base,rawcam,cam,film,tag):
    if min(rho)<0 or max(rho)>1 or max(map(abs,slopes(w,rho)))>slope_limit+1e-13:
        return None
    raw={c:dot(rawcam[c],rho) for c in CHANNELS}
    y={c:dot(cam[c],rho) for c in CHANNELS}
    error=max(abs(y[c]-base[c]) for c in CHANNELS)
    if error>RAW_PAIR_TOL/2:
        return None
    h={c:dot(film[c],rho) for c in CHANNELS}
    log={c:math.log10(x) if x>MIN_INFORMATIVE_H else None for c,x in h.items()}
    return {"id":tag,"reflectance":rho,
            "camera_raw_common_arbitrary_scale":raw,"camera_raw_normalized":y,
            "camera_max_abs_error_from_anchor":error,
            "film_layer_relative_H":h,"film_layer_relative_log10H":log}


def search(data):
    s=obj(json.loads(data,object_pairs_hook=unique_object),"scene experiment")
    require(s.get("schema")==SCHEMA,f"expected {SCHEMA}")
    require(s.get("scene_model")=="opaque_diffuse_nonfluorescent",
            "requires the same diffuse nonfluorescent opaque geometry and no tone response")
    w,step=wavelength_grid(s.get("wavelength_nm"))
    setting=obj(s.get("passband"),"optical passband")
    require(band(setting.get("band_nm"),"integration band")==(w[0],w[-1]),
            "integration endpoints must coincide with wavelength grid")
    require(setting.get("basis") in ("full_usable_support","measured_optical_band"),
            "declare common measured optical passband or full usable support")
    identity(setting.get("evidence_id"),"common support evidence")
    light, cam_data, film_data, anchor=(obj(s.get(k),k) for k in ("illuminant","camera","film","anchor"))
    il=load_illuminant(light,w,step)
    camera=load_receiver(cam_data,w,step,"camera")
    layer=load_receiver(film_data,w,step,"film")
    require(anchor.get("unit")=="linear_reflectance_fraction","anchor must be a physical reflectance fraction, not RGB")
    anchor_origin=source_info(anchor,"starting reflectance")
    same_grid(anchor.get("wavelength_nm"),w,"starting reflectance grid")
    rho=sequence(anchor.get("values"),len(w),0,1,"rho_0 reflectance")
    limit=finite(anchor.get("max_abs_slope_per_nm"),.001,.15,"fixed reflectance slope bound")
    require(max(map(abs,slopes(w,rho)))<=limit,"starting reflectance exceeds the declared smoothness bound")
    spec=obj(s.get("search",{"basis_count":16}),"search")
    n=spec.get("basis_count")
    require(type(n) is int and 8<=n<=32,"choose 8..32 localized spectral basis functions")
    phi,centers=raised_cosine_basis(w,n)
    rawcam,cam,whitecam,ex_cam=get_model(w,il,camera,light["unit"],cam_data["unit"])
    _,film,_,ex_film=get_model(w,il,layer,light["unit"],film_data["unit"])
    base={c:dot(cam[c],rho) for c in CHANNELS}
    initial=physical_state(rho,w,limit,base,rawcam,cam,film,"anchor")
    require(initial is not None,"invalid anchor projection")
    weights_cam=[tuple(dot(cam[c],v) for v in phi) for c in CHANNELS]
    weights_film={c:tuple(dot(film[c],v) for v in phi) for c in CHANNELS}
    q,pivots=orthonormal_rows(weights_cam)
    origins=[light["provenance"],cam_data["provenance"],film_data["provenance"],anchor_origin]
    out={"schema":"silverlab.metamer-scene-result/1","input_sha256":hashlib.sha256(data).hexdigest(),
         "provenance":"contains_synthetic" if "synthetic" in origins else "inputs_supplied_candidates_modeled",
         "scope":"witnessed_examples_only_no_global_bound_or_measured_color",
         "profiles":{k:{"id":d["id"],"provenance":d["provenance"],"unit":d["unit"],"sha256":digest(d)}
                     for k,d in (("illuminant",light),("camera",cam_data),("film",film_data),("anchor",anchor))},
         "sampling":{"wavelength_nm":w,"step_max_nm":step,"scope_nm":setting["band_nm"],
                     "physical_support_attested":setting["basis"],"quadrature":"trapezoid",
                     "continuous_reflectance_interpretation":"piecewise linear between supplied nodes"},
         "model":{"scene":s["scene_model"],"camera_basis_rank":len(q),"orthogonal_pivots":pivots,
                  "rank_pivot_floor":RANK_PIVOT_FLOOR,"basis":"raised-cosine bumps on one common wavelength grid",
                  "center_nm":centers,"slope_limit_per_nm":limit,"raw_pair_tolerance":RAW_PAIR_TOL,
                  "camera_energy_photon_conversion_power":ex_cam,"film_energy_photon_conversion_power":ex_film,
                  "camera_model_ideal_white":whitecam,
                  "normalization":"per-channel fixed hypothetical unit reflector under the same source, not measured white balance"},
         "traceable_uncertainty":None,"upper_bound_proved":False,
         "camera_pair_max_abs_delta":None,"selected_pair":None,"layer_ranges":{},
         "candidates":[initial],"attempted_directions":0}
    if len(q)!=3:
        return {**out,"status":"diagnostic_rank_deficiency"}
    if any(base[k]<=MIN_INFORMATIVE_H or initial["film_layer_relative_H"][k]<=MIN_INFORMATIVE_H for k in CHANNELS):
        return {**out,"status":"diagnostic_uninformative_zero_exposure"}

    for c,a in weights_film.items():
        remain=norm(project_null(a,q))/norm(a)
        out["layer_ranges"][c]={"projected_objective_norm_ratio":remain,
                               "near_row_span_in_sampled_basis":remain<=1e-10}

    # Film-directed candidates and deterministic non-film directions so the
    # span negative control still produces distinct, bounded RAW metamers.
    axes=[("film_"+c,a) for c,a in weights_film.items()]
    axes.extend((f"basis_{i}",tuple(float(j==i) for j in range(n))) for i in range(n))
    evaluated=out["candidates"]
    for label,a in axes:
        coefficient=project_null(a,q)
        if norm(coefficient)<=norm(a)*1e-12:
            continue
        v=tuple(dot(coefficient,x) for x in zip(*phi))
        scaling=max(map(abs,v))
        if scaling<=1e-13:
            continue
        out["attempted_directions"]+=1
        for sign,direction in ((-1,"minus"),(1,"plus")):
            d=tuple(sign*x/scaling for x in v)
            st=allowed_step(w,rho,d,limit)
            if st<1e-6:
                continue
            p=tuple(x+st*z for x,z in zip(rho,d))
            if any(max(abs(x-y) for x,y in zip(p,f["reflectance"]))<=1e-7 for f in evaluated):
                continue
            row=physical_state(p,w,limit,base,rawcam,cam,film,label+"_"+direction)
            if row is not None:
                evaluated.append(row)
    if len(evaluated)<2:
        return {**out,"status":"diagnostic_no_feasible_example_in_sampled_directions"}

    for c in CHANNELS:
        lo=min(evaluated,key=lambda row:row["film_layer_relative_H"][c])
        hi=max(evaluated,key=lambda row:row["film_layer_relative_H"][c])
        a,b=[x["film_layer_relative_H"][c] for x in (lo,hi)]
        delta_log=math.log10(b/a) if a>MIN_INFORMATIVE_H else None
        delta_ev=math.log2(b/a) if a>MIN_INFORMATIVE_H else None
        out["layer_ranges"][c].update({"witnessed_min_relative_H":a,"witnessed_max_relative_H":b,
                                       "witnessed_lower_bound_on_H_span":b-a,"witnessed_delta_log10H":delta_log,
                                       "witnessed_delta_EV":delta_ev,"min_candidate_id":lo["id"],"max_candidate_id":hi["id"]})
    best=max(CHANNELS,key=lambda c:out["layer_ranges"][c]["witnessed_lower_bound_on_H_span"])
    result=out["layer_ranges"][best]
    pair=[result["min_candidate_id"],result["max_candidate_id"]]
    spread=result["witnessed_lower_bound_on_H_span"]
    no_mismatch=spread<=FILM_SAME_RESPONSE
    if no_mismatch:
        pair=[evaluated[0]["id"],max(evaluated[1:],key=lambda x:norm(tuple(u-v for u,v in zip(x["reflectance"],rho))))["id"]]
    a,b=[next(x for x in evaluated if x["id"]==k) for k in pair]
    err=max(abs(a["camera_raw_normalized"][c]-b["camera_raw_normalized"][c]) for c in CHANNELS)
    require(err<=RAW_PAIR_TOL,"selected witnesses violate normalized RAW equality")
    out["camera_pair_max_abs_delta"]=err
    out["selected_pair"]={"ids":pair,"max_abs_reflectance_separation":max(abs(x-y) for x,y in zip(a["reflectance"],b["reflectance"])),
                          "largest_span_layer":None if no_mismatch else best,
                          "film_relative_H_signed_deltas":{c:b["film_layer_relative_H"][c]-a["film_layer_relative_H"][c] for c in CHANNELS}}
    return {**out,"status":"camera_metamers_no_film_mismatch_found" if no_mismatch else "witnessed_camera_metamer_pair"}


def write_spectra(path,out):
    with path.open("x",encoding="utf8",newline="") as f:
        wr=csv.writer(f)
        ids=[x["id"] for x in out["candidates"]]
        wr.writerow(["wavelength_nm",*ids])
        wr.writerows(zip(out["sampling"]["wavelength_nm"],*(x["reflectance"] for x in out["candidates"])))


def main(argv=None):
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("manifest",type=Path)
    p.add_argument("--out",type=Path,required=True)
    p.add_argument("--csv",type=Path)
    a=p.parse_args(argv)
    try:
        files=[f.resolve() for f in (a.out,a.csv) if f]
        require(len(files)==len(set(files)) and not any(f.exists() for f in files),"use fresh distinct outputs")
        require(a.out.suffix==".json" and (a.csv is None or a.csv.suffix==".csv"),"use .json and optional .csv results")
        with a.manifest.open("rb") as f:data=f.read(MAX_INPUT+1)
        require(0<len(data)<=MAX_INPUT,"input missing or exceeds byte budget")
        result=search(data)
        with a.out.open("x",encoding="utf8") as f:
            json.dump(result,f,allow_nan=False,indent=2)
            f.write("\n")
        if a.csv:write_spectra(a.csv,result)
        print(f"{result['status']}: {len(result['candidates'])} evaluated model reflectances")
        return 3 if result["status"].startswith("diagnostic_") else 0
    except Invalid as e:
        print(f"Metamer input rejected: {e}",file=sys.stderr)
    except (ArithmeticError,OSError,ValueError,TypeError,RecursionError):
        print("Metamer rejected: invalid manifest, number or destination",file=sys.stderr)
    return 2


if __name__=="__main__":
    sys.exit(main())
