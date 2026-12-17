#!/usr/bin/env python3
"""Make a wholly synthetic same-negative, three-readout demo. No CIE/Kodak data."""
import argparse
import json
import math
from pathlib import Path

from spectral_scan import DENSITY_UNIT, SCHEMA


def gaussian(x, center, fwhm):
    return math.exp(-4.*math.log(2.)*((x-center)/fwhm)**2)


def reference():
    return {"kind":"ideal_clear_zero_dark","clear_transmission":1,"dark_signal":0}


def fixture(step=1):
    grid=list(range(380,781,step))
    assert grid[-1]==780
    support=[grid[0],grid[-1]]

    def shape(id_, **args):
        return {"id":"synthetic-"+id_, "provenance":"synthetic", "evidence_id":"fixture-analytic",
                "wavelength_nm":grid,**args}

    def energy(x):
        return (.8*gaussian(x,448,10) + gaussian(x,543,8) + .62*gaussian(x,627,12))

    def broad(x):
        return .65 + .20*math.sin((x-380.)/400.*math.pi) + .12*(x-380.)/400.

    def light(id_,unit,f,width):
        return shape(id_,unit=unit,values=[f(x) for x in grid],min_feature_nm=width,support_nm=support)

    def channel(center,width):
        return {"support_nm":support,"min_feature_nm":width,
                "values":[gaussian(x,center,width) for x in grid]}

    base=[.18+.13*gaussian(x,450,100) for x in grid]
    density=[b+.15+.75*gaussian(x,620,94)+.34*gaussian(x,550,72)+.62*gaussian(x,445,83)
             for x,b in zip(grid,base)]
    lamps=[light("broad-energy","relative_energy_per_nm",broad,60),
           light("tri-energy","relative_energy_per_nm",energy,8),
           light("tri-photons","relative_photons_per_nm",lambda x:energy(x)*x/550.,8)]
    response=shape("receiver",unit="relative_response_per_photon",
                   channels={"r":channel(610,115),"g":channel(540,104),"b":channel(455,92)})
    return {
        "schema":SCHEMA,"wavelength_nm":grid,
        "passband":{"band_nm":support,"basis":"full_usable_support","evidence_id":"fixture-explicit-band"},
        "negative":shape("negative",density_kind="absolute",unit=DENSITY_UNIT,min_feature_nm=60,density=density,
                         base_fog=shape("base",kind="declared",unit=DENSITY_UNIT,density=base,min_feature_nm=60)),
        "illuminants":lamps,"receivers":[response],
        "captures":[{"id":b["id"],"illuminant_id":b["id"],"receiver_id":response["id"],"reference":reference()}
                    for b in lamps],
    }


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("out",type=Path)
    p.add_argument("--step",type=int,choices=(1,2,4,5),default=1,help="4/5 nm are intentional aliasing-rejection controls")
    a=p.parse_args()
    with a.out.open("x",encoding="utf-8") as f:
        json.dump(fixture(a.step),f,indent=2,allow_nan=False)
        f.write("\n")


if __name__=="__main__":
    main()
