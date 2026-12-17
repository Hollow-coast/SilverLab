#!/usr/bin/env python3
"""Generate explicit synthetic controls; no film/developer curve or coefficient is measured."""
import argparse
import json
import math
from pathlib import Path

from reaction_diffusion import BOUNDARY, SCHEMA, UNITS


def experiment(kind, cells=160, dx=.05, dt=.01, steps=150, stride=15):
    x=[(i+.5)*dx for i in range(cells)]
    length=cells*dx
    p=dict(k=1.5,alpha=2.4,nu=.9,eta=.75,kappa=.31,d_a=.032,d_b=.011)
    s=[.26]*cells
    a=[.78]*cells
    b=[.035]*cells
    if kind in ("edge","closed-local"):
        s=[.26 if u<length*.5 else .73 for u in x]
        if kind=="closed-local":
            p.update(d_a=0.,d_b=0.)
    elif kind=="strips":
        intervals=((.15,.175),(.35,.40),(.65,.75))
        s=[.73 if any(lo<=u/length<hi for lo,hi in intervals) else .26 for u in x]
    elif kind=="flat":
        s=[.56]*cells
    elif kind=="cosine":
        p.update(k=0., kappa=0.)
        a=[.48+.21*math.cos(3*math.pi*u/length) for u in x]
        b=[.23+.08*math.cos(5*math.pi*u/length) for u in x]
    else:
        raise ValueError("unsupported synthetic fixture")
    return {"schema":SCHEMA,"provenance":"synthetic","evidence_id":"synthetic-"+kind,
            "units":UNITS,"boundary":BOUNDARY,
            "grid":{"cells":cells,"dx":dx},"time":{"dt":dt,"steps":steps,"trace_every":stride},
            "parameters":p,"initial":{"s":s,"a":a,"b":b}}


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("folder",type=Path)
    args=p.parse_args()
    folder=args.folder
    folder.mkdir(parents=True,exist_ok=True)
    if any(folder.iterdir()):
        p.error("use an empty fixture directory")
    for kind in ("flat","edge","strips","closed-local","cosine"):
        with (folder/(kind+".json")).open("x",encoding="utf8") as f:
            json.dump(experiment(kind),f,indent=2,allow_nan=False)
            f.write("\n")


if __name__=="__main__":
    main()
