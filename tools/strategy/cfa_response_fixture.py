#!/usr/bin/env python3
"""Synthetic bands and four known CFA shapes on one artificial photon-dose scale."""
import argparse
from copy import deepcopy
import hashlib
import json
import math
from pathlib import Path

from cfa_response import ENERGY_RATE, ENERGY_DOSE, PHOTON_RATE, PHOTON_DOSE, SCHEMA, SITES

GRID=tuple(range(390,711))
NAMES={"R":(608.,140.,.17,.51),"G1":(539.,111.,.15,.54),
       "G2":(545.,122.,.23,.42),"B":(456.,122.,.14,.55)}
DARK_DN={"R":128.,"G1":134.,"G2":136.,"B":123.}
MODES=(ENERGY_RATE,PHOTON_DOSE,PHOTON_RATE,ENERGY_DOSE)


def site(c, w):
    center,width,baseline,amp=NAMES[c]
    return baseline+amp*math.exp(-4*math.log(2)*((w-center)/width)**2)


def expected(x,y,c):
    # Simpson on each interval; here y is the *dose spectrum*, not a rate;
    # integrate continuously smooth truth rather than reusing C09's proxy.
    n=d=0.
    for a,b,u,v in zip(x,x[1:],y,y[1:]):
        n+=(b-a)*(u*site(c,a)+2*(u+v)*site(c,(a+b)*.5)+v*site(c,b))/6
        d+=(b-a)*(u+v)*.5
    return d,n


def base(template=False):
    prefix="" if template else "synthetic-"
    return {
        "schema":SCHEMA,"provenance":"measurement_supplied" if template else "synthetic",
        "capture":{"module_id":prefix+"bayer", "geometry_id":prefix+"plane-1","mode":"single-raw",
                   "iso":100,"gain_id":"fixed-iso100","focus_id":"focus-fixed","aperture_f_number":None,
                   "temperature_c":23.,"linear":not template,"processing":"single_native_bayer",
                   "linearity_evidence_id":prefix+"linearity"},
        "roi":[32,32,128,128],"native_range_dn":[0.,4095.],
        "reference":{"scale_id":prefix+"reference-scale","monitor_id":prefix+"monitor",
                     "evidence_id":prefix+"source-spd","same_optical_plane":not template,
                     "common_across_bands":not template,"unit_convention":"relative_photon_unit_at_550nm"},
        "dark_sets":[],"bands":[],
    }


def frame(cfg,t,label,net,delta):
    capture=cfg["capture"]
    data={"id":label,"sha256":hashlib.sha256(label.encode()).hexdigest(),"exposure_s":t,
          "temperature_c":23.+delta*.02,"roi":cfg["roi"],
          **{k:capture[k] for k in ("iso","gain_id","module_id","geometry_id","mode")}}
    data["sites"]={}
    for j,c in enumerate(SITES):
        v=DARK_DN[c]+net[c]+delta*(1+j*.1)
        data["sites"][c]={"mean_dn":v,"sd_dn":2+j*.13,"min_dn":v-8.,"max_dn":v+8.,"clipped":0}
    return data


def synthetic(all_photon_dose=False):
    s=base()
    ground={}
    for i,t in enumerate((.01,.025)):
        label=f"d{i+1}"
        s["dark_sets"].append({"id":label,"exposure_s":t,
                               "frames":[frame(s,t,f"synthetic-{label}-{j+1}",dict.fromkeys(SITES,0.),delta)
                                         for j,delta in enumerate((-.18,.02,.16))]})
    schedule=[(f"b{c}","train",[(c,1.)]) for c in range(410,691,10)]
    schedule += [(f"h{c}","holdout",[(c,1.)]) for c in (455,535,625)]
    schedule += [("h-mix","holdout_mixture",[(455,.53),(625,.78)])]
    for i,(name,split,peaks) in enumerate(schedule):
        ds=s["dark_sets"][i%2]
        t=ds["exposure_s"]
        dose_density=[520.*sum(a*max(0.,1.-abs(w-c)/4) for c,a in peaks) for w in GRID]
        support=[peaks[0][0]-5,peaks[-1][0]+5]
        ranges=[[c-5,c+5] for c,a in peaks]
        unit=PHOTON_DOSE if all_photon_dose else MODES[i%4]
        rate=unit in (ENERGY_RATE,PHOTON_RATE)
        energy=unit in (ENERGY_RATE,ENERGY_DOSE)
        values=[q/(t if rate else 1.)/(w/550. if energy else 1.) for w,q in zip(GRID,dose_density)]
        net={c:expected(GRID,dose_density,c)[1] for c in SITES}
        dose=expected(GRID,dose_density,"R")[0]
        ground[name]={"dose":dose,"expected_dn_per_dose":{c:y/dose for c,y in net.items()}}
        item={"id":name,"split":split,"scale_id":s["reference"]["scale_id"],
              "evidence_id":"synthetic-spectrum","exposure_s":t,"dark_set_id":ds["id"],"unit":unit,
              "wavelength_nm":GRID,"values":values,"usable_support_nm":support,
              "components_nm":ranges,"declared_leak_fraction":0.,
              "frames":[frame(s,t,f"synthetic-{name}-{j+1}",net,delta) for j,delta in enumerate((-.21,.035,.175))]}
        s["bands"].append(item)
    return s,{"scope":"all synthetic DN and optical dose; no device measurements","bands":ground}


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("folder",type=Path)
    p.add_argument("--template",action="store_true",help="operator skeleton; not a runnable measured fixture")
    a=p.parse_args()
    a.folder.mkdir(parents=True,exist_ok=True)
    if any(a.folder.iterdir()):p.error("use an empty output directory")
    def write(name,value):
        (a.folder/name).write_text(json.dumps(value,indent=2,allow_nan=False)+"\n",encoding="utf8")
    if a.template:
        write("manifest.json",base(True))
    else:
        mixed,truth=synthetic()
        photon,_=synthetic(True)
        write("manifest.json",mixed)
        write("all-photon-dose.json",photon)
        write("truth.json",truth)


if __name__=="__main__":
    main()
