#!/usr/bin/env python3
"""Synthetic lights, sensor, smooth reflector and independent/row-span layer controls."""
import argparse
from copy import deepcopy
import json
import math
from pathlib import Path

from metamer_scene import SCHEMA


def gaussian(x, center, fwhm):
    return math.exp(-4.*math.log(2.)*((x-center)/fwhm)**2)


def fixture(lamp="broad",span=False):
    w=list(range(400,701))
    scope=[w[0],w[-1]]
    def common(id_,**info):
        return {"id":"synthetic-"+id_,"evidence_id":"analytic-fixture","provenance":"synthetic",
                "wavelength_nm":w,**info}
    def sample(fn,width):
        return {"values":[fn(x) for x in w],"support_nm":scope,"min_feature_nm":width}
    broad=lambda x:.65+.24*gaussian(x,493,115)+.19*gaussian(x,591,78)
    narrow=lambda x:.012+.80*gaussian(x,442,10)+.59*gaussian(x,489,9)+gaussian(x,547,12)+.83*gaussian(x,626,14)
    e=common(lamp,unit="relative_energy_per_nm",
             **sample(broad if lamp=="broad" else narrow,60 if lamp=="broad" else 9))
    sensors={"r":sample(lambda x:.019+gaussian(x,615,70),62),
             "g":sample(lambda x:.023+gaussian(x,551,64),60),
             "b":sample(lambda x:.021+gaussian(x,450,58),55)}
    layer_r=deepcopy(sensors["r"])
    layer_g=deepcopy(sensors["g"])
    layer_b=(deepcopy(sensors["b"]) if span else
             sample(lambda x:.035+.95*gaussian(x,490,56)+.21*gaussian(x,576,41),40))
    return {
        "schema":SCHEMA,"scene_model":"opaque_diffuse_nonfluorescent",
        "wavelength_nm":w,
        "passband":{"band_nm":scope,"basis":"full_usable_support","evidence_id":"fixture-band"},
        "illuminant":e,
        "camera":common("camera",representation="spectral_curve",unit="relative_response_per_photon",channels=sensors),
        "film":common("three-layers",representation="spectral_curve",unit="relative_response_per_photon",
                      layers={"r":layer_r,"g":layer_g,"b":layer_b}),
        "anchor":common("start-reflector",unit="linear_reflectance_fraction",max_abs_slope_per_nm=.040,
                        values=[.43+.075*gaussian(x,532,125)-.035*gaussian(x,622,76) for x in w]),
        "search":{"basis_count":16},
    }


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("folder",type=Path)
    args=p.parse_args()
    pth=args.folder
    pth.mkdir(parents=True,exist_ok=True)
    if any(pth.iterdir()):
        p.error("use an empty fixture folder")
    for name, lamp, span in (("broad","broad",False),("led","led",False),("span-control","broad",True)):
        with (pth/(name+".json")).open("x",encoding="utf8") as f:
            json.dump(fixture(lamp,span),f,indent=2,allow_nan=False)
            f.write("\n")


if __name__=="__main__":
    main()
