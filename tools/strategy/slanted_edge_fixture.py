#!/usr/bin/env python3
"""Exact square-pixel integration of a directional Gaussian edge; synthetic QA only."""
import argparse
import json
import math
from pathlib import Path
import random
import struct

from slanted_edge import SCHEMA

WIDTH,HEIGHT=156,160

def phi(q):
    return math.exp(-.5*q*q)/math.sqrt(2*math.pi)


def cdf(q):
    return .5*(1+math.erf(q/math.sqrt(2.)))


def step_area(t,nx,ny,sigma):
    """Integral of the Gaussian ESF over a unit, square pixel aperture."""
    a,b=(abs(nx),abs(ny))
    if t>9*sigma+.5*(a+b):
        return 1.
    if t<-(9*sigma+.5*(a+b)):
        return 0.
    def first(q):
        s=q/sigma
        return q*cdf(s)+sigma*phi(s)
    def second(q):
        s=q/sigma
        return .5*(q*q+sigma*sigma)*cdf(s)+.5*q*sigma*phi(s)
    if min(a,b)<1e-12:
        w=max(a,b)
        return (first(t+.5*w)-first(t-.5*w))/w
    p=.5*(a+b); q=.5*(a-b)
    return (second(t+p)-second(t+q)-second(t-q)+second(t-p))/(a*b)


def normal(angle_degrees):
    a=math.radians(angle_degrees)
    return math.cos(a),math.sin(a)


def mtf(f,angle,sigx,sigy):
    nx,ny=normal(angle)
    def sinc(x):return math.sin(math.pi*x)/(math.pi*x) if x else 1.
    return math.exp(-2*math.pi**2*f*f*((sigx*nx)**2+(sigy*ny)**2))*abs(sinc(f*nx)*sinc(f*ny))


def mtf_cross(q,angle,sigx,sigy):
    if mtf(.5,angle,sigx,sigy)>q:
        return None
    a,b=0.,.5
    for i in range(60):
        m=(a+b)/2
        if mtf(m,angle,sigx,sigy)>q:a=m
        else:b=m
    return (a+b)/2


def raw_pgm(grid,w=WIDTH,h=HEIGHT):
    v=[round(x*65535) for x in grid]
    return f"P5\n# SilverLab synthetic 16-bit edge\n{w} {h}\n65535\n".encode()+struct.pack(">"+str(w*h)+"H",*v)


def edge(angle=5.,sigx=.84,sigy=1.31,phase=.1,fall=False,seed=4,defect=None,w=WIDTH,h=HEIGHT):
    nx,ny=normal(angle)
    sig=math.hypot(sigx*nx,sigy*ny)
    rng=random.Random(seed)
    values=[]
    for y in range(h):
        u=y-(h-1)/2
        for x in range(w):
            t=nx*(x-(w-1)/2)+ny*u-phase
            if defect=="curved":
                t-=.0016*u*u
            s=step_area(t,nx,ny,sig)
            if defect=="flat":s=.5
            if defect=="double":s=s+.43*step_area(t-13,nx,ny,sig)
            if defect=="halo":s+=.31*math.exp(-.5*((t-3.7)/1.15)**2)
            if defect=="drift":s+=.0055*u
            v=.25+.29*(1-s if fall else s)+rng.gauss(0,.00019)
            values.append(min(1,max(0,v)))
    if defect=="clip":values[0]=1.
    return raw_pgm(values,w,h)


def config(provenance="synthetic"):
    real=provenance=="measurement_supplied"
    pref="" if real else "synthetic-"
    return {
        "schema":SCHEMA,"provenance":provenance,"mode":"camera",
        "capture":{"device_id":pref+"detector","module_id":pref+"wide","focus_id":pref+"focus-1",
                   "evidence_id":pref+"linear-protocol","aperture_f_number":None,
                   "linear":not real,"gamma":1.0,"sharpened":False,"resampled":False},
        "sampling":{"layout":"mono_plane","source_pixel_stride":[1,1],
                    "image_sample_pitch_um":None,"object_sample_pitch_um":None,
                    "projection_magnification":None},"records":[],
    }


def generate(directory):
    s=config()
    truth={}
    for angle,group,orientation,sx,sy,phases in [
        (5.1,"center-v","near_vertical",.84,1.31,(-.23,.06,.35)),
        (94.8,"center-h","near_horizontal",.84,1.31,(-.18,.18,.39)),
        (4.5,"sharp-v","near_vertical",.31,.39,(.2,)),
    ]:
        for i,phase in enumerate(phases):
            id_=f"{group}-r{i+1}"
            f=id_+".pgm"
            (directory/f).write_bytes(edge(angle,sx,sy,phase,i%2==1,i+1))
            s["records"].append({"id":id_,"repeat":f"r{i+1}","group":group,"file":f,
                                 "field_id":"center","orientation":orientation,"roi_origin_px":[0,0]})
            truth[id_]={"normal_angle_deg":angle,"sigma_x":sx,"sigma_y":sy,"phase":phase,
                        "mtf50_true":mtf_cross(.5,angle,sx,sy),"mtf10_true":mtf_cross(.1,angle,sx,sy)}
    (directory/"manifest.json").write_text(json.dumps(s,indent=2)+"\n",encoding="utf8")
    (directory/"truth.json").write_text(json.dumps({"scope":"synthetic only, square aperture, no real calibration",
                                                   "records":truth},indent=2)+"\n",encoding="utf8")


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("directory",type=Path)
    p.add_argument("--template",action="store_true",help="empty operator manifest, no invented physical evidence")
    a=p.parse_args()
    a.directory.mkdir(parents=True,exist_ok=True)
    if any(a.directory.iterdir()):p.error("use a new or empty directory")
    if a.template:
        c=config("measurement_supplied")
        c["records"]=[{"id":"center-v-r1","group":"center-v","repeat":"r1","file":"edge.pgm",
                       "field_id":"center","orientation":"near_vertical","roi_origin_px":[0,0],
                       "source_frame_id":"replace-with-original-frame-id"}]
        (a.directory/"manifest.json").write_text(json.dumps(c,indent=2)+"\n",encoding="utf8")
    else:
        generate(a.directory)


if __name__=="__main__":
    main()
