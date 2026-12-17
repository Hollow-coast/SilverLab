#!/usr/bin/env python3
"""Forward spectral readout of one already developed negative; never a print LUT."""
import argparse
import csv
import hashlib
import json
import math
from pathlib import Path
import re
import sys

SCHEMA = "silverlab.spectral-scan/1"
DENSITY_UNIT = "optical_density_log10"
CHANNELS = ("r", "g", "b")
ORIGINS = ("synthetic", "reference_standard", "measurement_supplied")
SOURCE_UNITS = ("relative_energy_per_nm", "relative_photons_per_nm")
RECEIVER_UNITS = ("relative_response_per_energy", "relative_response_per_photon")
MAX_INPUT = 2 * 1024 * 1024
OVERLAP_FLOOR_NM = 1e-6
TOKEN = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$")
TEST_ID = re.compile(r"(synthetic|fixture|simulation|\bqa\b)", re.I)


class Invalid(ValueError):
    pass


def require(test, description):
    if not test:
        raise Invalid(description)


def obj(x, name):
    require(isinstance(x,dict), f"missing {name} object")
    return x


def identity(x, name):
    require(isinstance(x,str) and TOKEN.fullmatch(x), f"invalid {name} ID")
    return x


def finite(x, lo, hi, name):
    require(type(x) in (int,float) and math.isfinite(x) and lo <= x <= hi,
            f"{name} must contain finite values in {lo:g}..{hi:g}")
    return float(x)


def sequence(x, n, lo, hi, name):
    require(isinstance(x,list) and len(x)==n, f"{name} length differs from wavelength grid")
    return tuple(finite(v,lo,hi,name) for v in x)


def wavelength_grid(x):
    require(isinstance(x,list) and 5<=len(x)<=1601, "need 5..1601 wavelength nodes in nm")
    v = tuple(finite(a,300,1000,"wavelength_nm") for a in x)
    steps = tuple(b-a for a,b in zip(v,v[1:]))
    require(v[-1]-v[0]>=10 and min(steps)>0 and max(steps)<=5,
            "use strictly increasing wavelengths, >=10 nm span, <=5 nm maximum step")
    return v,max(steps)


def same_grid(x, grid, name):
    require(sequence(x,len(grid),300,1000,name)==grid,
            f"{name} shifted/mismatched: no implicit resampling or extrapolation")


def band(x, name):
    require(isinstance(x,list) and len(x)==2, f"declare usable {name} limits [lo,hi] in nm")
    lo,hi = [finite(a,300,1000,name) for a in x]
    require(lo < hi, f"reversed {name} limits")
    return lo,hi


def adequate_sampling(x, step, name):
    feature = finite(x,.01,700,f"{name} min_feature_nm")
    require(step <= feature/4 + 1e-10, f"wavelength step too coarse for {name} feature width")
    return feature


def unique_object(pairs):
    data = {}
    for k,v in pairs:
        require(k not in data, "duplicate JSON key")
        data[k]=v
    return data


def digest(x):
    serial=json.dumps(x,separators=(",",":"),sort_keys=True,allow_nan=False).encode("utf-8")
    return hashlib.sha256(serial).hexdigest()


def source_info(d, kind, require_id=True):
    identity(d.get("evidence_id"),f"{kind} evidence")
    if require_id:
        identity(d.get("id"),kind)
    origin=d.get("provenance")
    require(origin in ORIGINS, f"unknown {kind} provenance")
    if origin!="synthetic":
        fields=[d["evidence_id"]]+([d["id"]] if require_id else [])
        require(not any(TEST_ID.search(s) for s in fields), f"test identity cannot be labeled {origin}")
    return origin


def spectral_data(d, grid, step, label):
    d=obj(d,label)
    scope=band(d.get("support_nm"),f"{label} support")
    require(grid[0]<=scope[0]<scope[1]<=grid[-1],
            f"{label} usable support is not covered by input grid")
    width=adequate_sampling(d.get("min_feature_nm"),step,label)
    v=sequence(d.get("values"),len(grid),0,1e100,f"{label} values")
    require(max(v)>0,f"{label} has no nonzero values")
    require(all(a==0 or scope[0]<=w<=scope[1] for w,a in zip(grid,v)),
            f"{label} has nonzero values outside its declared usable support")
    return {"values":v,"support_nm":scope,"min_feature_nm":width}


def density_data(d, grid, step, name):
    d=obj(d,name)
    origin=source_info(d,name)
    require(d.get("unit")==DENSITY_UNIT,f"{name} is not log10 optical density")
    same_grid(d.get("wavelength_nm"),grid,f"{name} wavelength grid")
    adequate_sampling(d.get("min_feature_nm"),step,name)
    v=sequence(d.get("density"),len(grid),0,12,f"{name} density")
    return v,origin


def negative_data(d, grid, step):
    values,origin=density_data(d,grid,step,"negative")
    kind=d.get("density_kind")
    require(kind in ("absolute","net_of_base_fog"), "negative must declare absolute or net_of_base_fog density")
    base=obj(d.get("base_fog"),"base+fog")
    base_kind=base.get("kind")
    require(base_kind in ("absent","declared","measured"),"declare base+fog as absent, declared, or measured")
    bv=bo=None
    if base_kind!="absent":
        bv,bo=density_data(base,grid,step,"base+fog")
        require(base_kind!="measured" or bo in ("measurement_supplied","synthetic"),
                "measured base+fog needs an operator measurement or explicit synthetic QA")
        if kind=="absolute":
            require(all(a+1e-10>=b for a,b in zip(values,bv)), "supplied base+fog exceeds absolute density")
    else:
        require(set(base)=={"kind"},"contradictory absent base+fog data")
    if kind=="net_of_base_fog":
        require(bv is not None,"net density needs explicit base+fog; do not assume zero")
        absolute=tuple(a+b for a,b in zip(values,bv))
        require(max(absolute)<=12,"net plus base+fog exceeds pilot density domain")
    else:
        absolute=values
    return absolute,bv,{"id":d["id"],"provenance":origin,"input_density_kind":kind,
                        "input_sha256":digest(d),"absolute_density_sha256":digest(absolute),
                        "base_fog":{"kind":base_kind,"provenance":bo,"input_sha256":digest(base),
                                    "applied_to_get_absolute":kind=="net_of_base_fog"}}


def profile_list(profiles, grid, step, kind):
    require(isinstance(profiles,list) and 1<=len(profiles)<=8,f"need 1..8 {kind} profiles")
    found={}
    for d in profiles:
        d=obj(d,kind)
        origin=source_info(d,kind)
        same_grid(d.get("wavelength_nm"),grid,f"{kind} wavelength grid")
        require(d["id"] not in found,f"duplicate {kind} ID")
        if kind=="illuminant":
            require(d.get("unit") in SOURCE_UNITS,"unknown illuminant radiometric unit")
            parsed=spectral_data(d,grid,step,kind)
        else:
            require(d.get("unit") in RECEIVER_UNITS,"unknown receiver responsivity unit")
            bands=obj(d.get("channels"),"receiver channels")
            require(set(bands)==set(CHANNELS),"receiver must have r,g,b channels, not sRGB colors")
            parsed={c:spectral_data(bands[c],grid,step,f"receiver {c}") for c in CHANNELS}
        found[d["id"]]={"id":d["id"],"unit":d["unit"],"origin":origin,"sha256":digest(d),
                        "spectra":parsed}
    return found


def normalized_clear_dark(ref, capture):
    ref=obj(ref,"clear/dark reference")
    mode=ref.get("kind")
    if mode=="ideal_clear_zero_dark":
        require(set(ref)=={"kind","clear_transmission","dark_signal"},
                "ideal clear/dark must not include measured or ambiguous reference fields")
        require(type(ref.get("clear_transmission")) in (int,float) and ref["clear_transmission"]==1 and
                type(ref.get("dark_signal")) in (int,float) and ref["dark_signal"]==0,
                "ideal clear/dark must explicitly declare unity transmission and zero detector offset")
        return {"kind":mode,"sha256":digest(ref),"provenance":None}, None
    require(mode=="matched_linear_dn" and ref.get("unit")=="linear_dn", "missing compatible clear/dark reference")
    origin=source_info(ref,"detector reference",False)
    require(origin!="reference_standard" and ref.get("attested_same_settings") is True and
            ref.get("illuminant_id")==capture["illuminant_id"] and ref.get("receiver_id")==capture["receiver_id"],
            "clear and dark must match the declared source/receiver/settings")
    white=finite(ref.get("white_dn"),16,2**32,"reference white code")
    dark=obj(ref.get("dark_dn"),"reference dark DN")
    clear=obj(ref.get("clear_dn"),"reference clear DN")
    require(set(dark)==set(clear)==set(CHANNELS),"clear/dark need exactly r,g,b readings")
    pairs={}
    for c in CHANNELS:
        d=finite(dark[c],0,white,"reference dark DN")
        a=finite(clear[c],0,white,"reference clear DN")
        require(a<white and a-d>=1,"reference saturated or clear minus dark below 1 DN")
        pairs[c]=d,a
    return ({"kind":mode,"sha256":digest(ref),"unit":"linear_dn","provenance":origin,
             "clear_dn":clear,"dark_dn":dark,"white_dn":white},pairs)


def scan_channel(grid, density, base, illuminant, detector, e_unit, r_unit):
    """Non-gamma physical kernel on one validated common grid (trapezoidal integration)."""
    emax=max(illuminant)
    rmax=max(detector)
    factor = (1 if e_unit==SOURCE_UNITS[0] and r_unit==RECEIVER_UNITS[1] else
              -1 if e_unit==SOURCE_UNITS[1] and r_unit==RECEIVER_UNITS[0] else 0)
    weights=tuple((e/emax)*(r/rmax)*(w/550.)**factor for w,e,r in zip(grid,illuminant,detector))
    def trap(y):
        return math.fsum((x1-x0)*.5*(y0+y1) for x0,x1,y0,y1 in zip(grid,grid[1:],y,y[1:]))
    clear=trap(weights)
    require(clear>OVERLAP_FLOOR_NM,"empty/spectrally disjoint detector channel or clear overlap below floor")
    def ratio(a):
        sig=trap(tuple(w*10**(-d) for w,d in zip(weights,a)))
        t=sig/clear
        require(0<t<=1,"invalid normalized transmittance")
        return t,-math.log10(t) if t<1 else 0.
    t,dc=ratio(density)
    bt,bd=ratio(base) if base is not None else (None,None)
    return {"transmission_over_clear":t,"density_scan":dc,
            "base_transmission_over_clear":bt,"base_density_scan":bd,
            "scaled_clear_overlap_nm":clear},factor


def analyze(data):
    spec=obj(json.loads(data,object_pairs_hook=unique_object),"spectral scan manifest")
    require(spec.get("schema")==SCHEMA,f"expected {SCHEMA}")
    grid,step=wavelength_grid(spec.get("wavelength_nm"))
    policy=obj(spec.get("passband"),"optical passband")
    require(band(policy.get("band_nm"),"integration band")== (grid[0],grid[-1]),
            "integration band must match both endpoints; no extrapolation")
    require(policy.get("basis") in ("full_usable_support","measured_optical_band"),
            "declare full usable support or a verified optical passband")
    identity(policy.get("evidence_id"),"passband evidence")
    physical,base,negative=negative_data(spec.get("negative"),grid,step)
    lights=profile_list(spec.get("illuminants"),grid,step,"illuminant")
    readers=profile_list(spec.get("receivers"),grid,step,"receiver")
    user_captures=spec.get("captures")
    require(isinstance(user_captures,list) and 1<=len(user_captures)<=16,"need 1..16 labeled readouts")
    seen=set()
    outputs=[]
    for c in user_captures:
        obj(c,"capture")
        id_=identity(c.get("id"),"capture")
        require(id_ not in seen,"duplicate capture ID")
        seen.add(id_)
        eid=identity(c.get("illuminant_id"),"illuminant link")
        rid=identity(c.get("receiver_id"),"receiver link")
        require(eid in lights and rid in readers,"capture references an unknown source or receiver")
        e,r=lights[eid],readers[rid]
        ref,pairs=normalized_clear_dark(c.get("reference"),c)
        vals={}
        for name in CHANNELS:
            vals[name],factor=scan_channel(grid,physical,base,e["spectra"]["values"],r["spectra"][name]["values"],
                                           e["unit"],r["unit"])
            if pairs is not None:
                dark,opn=pairs[name]
                vals[name]["predicted_linear_dn"]=dark+(opn-dark)*vals[name]["transmission_over_clear"]
        origins={x for x in (e["origin"],r["origin"],negative["provenance"],
                            negative["base_fog"]["provenance"],ref["provenance"]) if x is not None}
        label=("contains_synthetic" if "synthetic" in origins else
               "includes_reference_standard" if "reference_standard" in origins else "operator_measurements_unverified")
        outputs.append({"id":id_,"claim_scope":label,"negative_sha256":negative["absolute_density_sha256"],
                        "illuminant":{k:v for k,v in e.items() if k!="spectra"},
                        "receiver":{k:v for k,v in r.items() if k!="spectra"},
                        "usable_support_nm":{"illuminant":e["spectra"]["support_nm"],
                                             "receiver":{k:r["spectra"][k]["support_nm"] for k in CHANNELS}},
                        "clear_dark_reference":ref,"wavelength_conversion_exponent":factor,"channels":vals})
    return {"schema":"silverlab.spectral-scan-result/1",
            "scope":"linear relative radiometric preview / no camera or film certification",
            "input_sha256":hashlib.sha256(data).hexdigest(),
            "wavelength":{"band_nm":[grid[0],grid[-1]],"max_step_nm":step,"nodes":len(grid),
                          "grid_sha256":digest(grid),"basis":policy["basis"],"quadrature":"trapezoid"},
            "negative":negative,"captures":outputs,"absolute_photon_count":None,"traceable_uncertainty":None,
            "notes":["Capture changes readout only; same computed absolute density for all sources and receivers.",
                     "A global constant in photon/energy conversion and relative calibration scales cancels in S/S0.",
                     "An overlap floor and declared sampling/support are input sanity checks, not spectral metrology."]}


def summary(path,report):
    with path.open("x",encoding="utf-8",newline="") as f:
        w=csv.writer(f)
        w.writerow(("capture","source","receiver","channel","S_over_S0","D_scan","base_D_scan","predicted_linear_dn"))
        for cap in report["captures"]:
            for c,v in cap["channels"].items():
                w.writerow((cap["id"],cap["illuminant"]["id"],cap["receiver"]["id"],c,
                            v["transmission_over_clear"],v["density_scan"],v["base_density_scan"],
                            v.get("predicted_linear_dn")))


def main(argv=None):
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("manifest",type=Path)
    p.add_argument("--out",type=Path,required=True)
    p.add_argument("--csv",type=Path)
    a=p.parse_args(argv)
    try:
        paths=[x.resolve() for x in (a.out,a.csv) if x is not None]
        require(len(set(paths))==len(paths) and not any(x.exists() for x in paths),
                "use distinct, fresh output filenames")
        require(a.out.suffix==".json" and (a.csv is None or a.csv.suffix==".csv"),
                "report must be .json with an optional .csv summary")
        with a.manifest.open("rb") as f:
            data=f.read(MAX_INPUT+1)
        require(0<len(data)<=MAX_INPUT,"spectral manifest empty or exceeds byte budget")
        report=analyze(data)
        with a.out.open("x",encoding="utf-8") as f:
            json.dump(report,f,allow_nan=False,indent=2)
            f.write("\n")
        if a.csv:
            summary(a.csv,report)
        print(f"{len(report['captures'])} spectral readouts, {report['wavelength']['nodes']} samples, "
              "one unchanged developed negative (no calibration claimed)")
        return 0
    except Invalid as e:
        print(f"Spectral scan rejected: {e}",file=sys.stderr)
    except (ArithmeticError,OSError,ValueError,TypeError,RecursionError):
        print("Spectral scan rejected: invalid file, number or output",file=sys.stderr)
    return 2


if __name__=="__main__":
    sys.exit(main())
