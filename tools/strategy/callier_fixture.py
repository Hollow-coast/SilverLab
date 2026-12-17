#!/usr/bin/env python3
"""Make a synthetic paired Callier demonstration or a blank acquisition template."""
import argparse
import csv
import json
from pathlib import Path
import random

from callier import FIELDS, GEOMETRIES, ROLES, SCHEMA

# Alter the ratio with density so a fixed scanner contrast cannot match.
LEVELS = (
    ("base","base_fog",0.0), ("s01","train",.18), ("s02","holdout",.34),
    ("s03","train",.51), ("s04","train",.87), ("s05","holdout",1.08),
    ("s06","train",1.34), ("s07","train",1.61),
)
BASE = {"diffuse":.135,"directed":.219}


def expected(geometry, step):
    return BASE[geometry] + (step if geometry=="diffuse" else 1.14*step + .105*step*step)


def manifest(template=False):
    prefix = "" if template else "synthetic-"
    return {
        "schema":SCHEMA,"provenance":"measurement_supplied" if template else "synthetic",
        "sample":{"id":prefix+"hp5-wedge", "stock":"ILFORD HP5 PLUS",
                  "batch":prefix+"enter-lot", "same_strip_attested":not template,
                  "process":{"developer":"enter-developer" if template else "synthetic-developer",
                             "dilution":"enter-dilution" if template else "fake-dilution",
                             "agitation":"enter-agitation" if template else "fake-agitation",
                             "temperature_c": None if template else 20.,"minutes":None if template else 8.}},
        "detector":{"id":prefix+"detector","mode":"linear","channel":"relative-mono",
                    "width_px":None if template else 1200,"height_px":None if template else 800,
                    "encoding":"linear_dn","auto_levels":False,"gamma":1.,"white_dn":None if template else 65535,
                    "linearity":{"verified":not template,"evidence_id":prefix+"linearity-control",
                                 "max_deviation_fraction":None if template else .006,
                                 "valid_dn":[None,None] if template else [64,65000]}},
        "patches":[{"id":p,"split":tag,"region_mm":[2 + 2*i,3,1,1]}
                   for i,(p,tag,x) in enumerate(LEVELS)],
        "geometries":{
            g:{"config_id":g+"-1", "source_id":prefix+"light-1", "spectrum_id":prefix+"spectrum-1",
               "filter_id":prefix+"mono-filter", "registration_id":prefix+"registration-"+g,
               "registration_verified":not template,"max_registration_error_mm":None if template else .04,
               "exposure_s":None if template else (.1 if g=="diffuse" else .25),
               "gain":None if template else (1 if g=="diffuse" else 2),
               "temperature_c":None if template else 23.,
               "illumination_half_angle_deg":None if template else (58 if g=="diffuse" else 3),
               "collection_na":None if template else .12,"aperture_mm":None if template else 10,
               "source_distance_mm":None if template else 105,
               "collection_distance_mm":None if template else 42}
            for g in GEOMETRIES
        },
    }


def roi_rows(spec):
    rng = random.Random(1947)
    rows = []
    for g in GEOMETRIES:
        cfg = spec["geometries"][g]
        for r in range(3):
            temp = 23. + (r-1)*.07
            for i,(p,split,step) in enumerate(LEVELS):
                x,y = 40+70*i+2*r,45+2*r+(4 if g=="directed" else 0)
                dark = (145 if g=="diffuse" else 360) + r*.77 + .7*i
                open_signal = (43600 if g=="diffuse" else 30250)*(1+r*.003)*(1+i*.002)
                readings = {
                    "dark":dark,
                    "open":dark+open_signal,
                    "sample":dark+open_signal*10**(-expected(g,step)+rng.gauss(0,.00038)),
                }
                for role in ROLES:
                    center = readings[role]
                    noise = 2.8 if role=="dark" else 7.0
                    rows.append([g,f"r{r+1}",p,role,f"synthetic-{g}-{r+1}-{role}","",
                                 cfg["config_id"],cfg["exposure_s"],cfg["gain"],temp,x,y,40,40,
                                 f"{center:.7f}",noise,f"{center-3*noise:.7f}",f"{center+3*noise:.7f}",0])
    return rows


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("directory",type=Path)
    p.add_argument("--template",action="store_true",help="blank operator inputs; no invented readings/external claims")
    a = p.parse_args()
    a.directory.mkdir(parents=True,exist_ok=True)
    if any(a.directory.iterdir()):
        p.error("use a new or empty directory")
    m = manifest(a.template)
    (a.directory/"manifest.json").write_text(json.dumps(m,indent=2)+"\n",encoding="utf8")
    with (a.directory/"roi.csv").open("x",encoding="utf8",newline="") as f:
        out = csv.writer(f)
        out.writerow(FIELDS)
        if not a.template:
            out.writerows(roi_rows(m))
    if not a.template:
        truth = {"scope":"synthetic only, never a film/phone calibration",
                 "d":{p:{g:expected(g,x) for g in GEOMETRIES} for p,_,x in LEVELS}}
        (a.directory/"truth.json").write_text(json.dumps(truth,indent=2)+"\n",encoding="utf8")


if __name__ == "__main__":
    main()
