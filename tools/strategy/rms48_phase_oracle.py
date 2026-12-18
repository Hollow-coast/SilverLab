"""Independent synthetic RMS48 phase ABI, FP64 sinc samples and 48 µm disk ensemble."""
import argparse
from functools import lru_cache
import hashlib
import json
import math
from pathlib import Path
import random
import re
import statistics
import struct

LABEL=b"silverlab-rms48-phase-v1\0"

def phase_bits(container):
    digest=hashlib.sha256(container).digest()
    tags=[hashlib.sha256(LABEL+digest+bytes([i])).digest() for i in range(32)]
    raw=[struct.pack(">f",math.tau*int.from_bytes(h[:3],"big")/16777216) for h in tags]
    return dict(original_sha=digest.hex(), phase_sha=[h.hex() for h in tags], bits=[x.hex() for x in raw])

def float_round(x):
    return struct.unpack("<f",struct.pack("<f",x))[0]

@lru_cache(maxsize=1)
def roots():
    root=Path(__file__).resolve().parents[2]
    s=(root/"app/src/main/resources/silverlab/grain.glsl").read_text()
    a=s.split("const vec4 rms48Wave",1)[1].split("float rms48Sinc",1)[0]
    w=[tuple(map(float,t.split(","))) for t in re.findall(r"vec4\((.*?)\)",a)]
    assert len(w)==32
    return tuple(w)

def seed_inputs():
    return [b"SilverLab synthetic RMS48 aperture/2026-12-18/v1\0"+bytes([i]) for i in range(16)]

def density_oracle(position,footprint,phase):
    p=[struct.unpack(">f",bytes.fromhex(x))[0] for x in phase]
    sinc=lambda x:1.0 if abs(x)<0.0001 else math.sin(x)/x
    return math.fsum(weight*math.sin(kx*position[0]+ky*position[1]+phi)*
                     sinc(.5*kx*footprint[0])*sinc(.5*ky*footprint[1])
                     for (kx,ky,_,weight),phi in zip(roots(),p))

def gpu_vectors():
    r=random.Random(1971)
    corners=[(0,0),(999.999,0.0001),(35999.97,23999.88),(35999.12,23999.93),(24100.39,36099.625),
             (0.001,24000),(36099.785,0.031),(18000.125,11999.625)]
    points=[tuple(float_round(x) for x in c) for c in corners+
            [(r.random()*1000,r.random()*1000) for _ in range(96)]+
            [(r.random()*36099,r.random()*24000) for _ in range(112)]]
    pitch=[(.13,.7),(2.,2.),(7.09,13.81),(16.04,19.11),(38.,52.),(.01,.07)]
    rows=[]
    for n,container in enumerate(seed_inputs()):
        p=phase_bits(container)
        for m,c in enumerate(points):
            f=tuple(float_round(v) for v in pitch[(n+m)%len(pitch)])
            oracle=density_oracle(c,f,p["bits"])
            rows.append(dict(seed=n,xy=c,footprint=f,field=oracle))
    return rows

def disk_ensemble():
    # J1 power series plus low discrepancy finite physical XY window.
    def gain(k):
        z=(24*k*.5)**2
        a=1.
        s=1.
        for i in range(1,40):
            a*=(-z)/(i*(i+1))
            s+=a
        return s
    def halton(n,b):
        v=0.;f=1.
        while n:
            f=f/b
            v+=(n%b)*f
            n//=b
        return v
    rows=[(kx,ky,weight*gain(math.hypot(kx,ky))) for kx,ky,_,weight in roots()]
    analytic=math.sqrt(math.fsum(w*w/2 for _,_,w in rows))
    xy=[(36000*halton(i,2),24000*halton(i,3)) for i in range(1,8193)]
    runs=[]
    for seed in seed_inputs():
        bits=phase_bits(seed)["bits"]
        p=[struct.unpack(">f",bytes.fromhex(x))[0] for x in bits]
        a=[math.fsum(w*math.sin(kx*x+ky*y+phi) for (kx,ky,w),phi in zip(rows,p)) for x,y in xy]
        runs.append(statistics.pstdev(a))
    return dict(window_um=[36000,24000], samples_per_seed=len(xy),seeds=len(runs),analytic=analytic,
                mean=statistics.mean(runs),between_seed_sd=statistics.stdev(runs),min=min(runs),max=max(runs))

def make_fixtures(path):
    from hp5_fixture import make
    path.mkdir(parents=True,exist_ok=True)
    base=bytearray(make((1,100),False))
    first=struct.unpack_from("<I",base,4)[0]
    mark,=[first+2+12*i+8 for i in range(struct.unpack_from("<H",base,first)[0])
           if struct.unpack_from("<HHI",base,first+2+12*i)==(274,3,1)]
    cases=[("rms48-A.dng",1,b"A"),("rms48-A-renamed.dng",1,b"A"),("rms48-B.dng",1,b"B"),
           ("rms48-C.dng",1,b"C"),("rms48-P.dng",6,b"P"),("rms48-Q.dng",8,b"Q")]
    for name,orientation,marker in cases:
        b=bytearray(base)
        struct.pack_into("<H",b,mark,orientation)
        (path/name).write_bytes(b+b"\0SL_SYNTHETIC_PHASE_"+marker)

if __name__=="__main__":
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("mode",choices=["fixture","fixture-bits","vectors","disk"])
    p.add_argument("path",nargs="?",type=Path)
    a=p.parse_args()
    if a.mode=="fixture":
        make_fixtures(a.path)
    elif a.mode=="fixture-bits":
        print(json.dumps({f.name:phase_bits(f.read_bytes()) for f in sorted(a.path.glob("*.dng"))},indent=2))
    elif a.mode=="vectors":
        print(json.dumps(dict(seeds=[phase_bits(x)["bits"] for x in seed_inputs()],records=gpu_vectors())))
    else:
        print(json.dumps(disk_ensemble(),indent=2))
