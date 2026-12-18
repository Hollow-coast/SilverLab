"""Independent double trilinear baseline for the existing C1/C2 data; no photo/scan measurements."""
from bisect import bisect_right
from hashlib import sha256
from itertools import product
import json, math, random, struct, sys
from pathlib import Path

root=Path(sys.argv[1])
paper=root/'paperluts'
kind=sys.argv[2] if len(sys.argv)>2 else 'endura'
assert kind in ('endura','2383')
profile,stock,medium=('vision500t','kodak_vision3_500t','kodak_2383') if kind=='2383' else (
    'portra400','kodak_portra_400','kodak_endura_premier')
v2=(root/f'filmprofiles/v2/{profile}.slfp2').read_bytes()
core_v1=(root/f'filmprofiles/{profile}.slfp').read_bytes()
assert v2[:8]==b'SLFP\x02\0\0\0' and sha256(v2[:-32]).digest()==v2[-32:]
nparts,size=struct.unpack_from('<II',v2,8);p=16;chunks={}
assert size==len(v2)-p-32
for _ in range(nparts):
    tag,l=struct.unpack_from('<4sI',v2,p);p+=8;chunks[tag]=v2[p:p+l];p+=l
assert p==len(v2)-32 and chunks[b'CORE']==core_v1 and chunks[b'META']==profile.encode('ascii')
assert struct.unpack_from('<4sIIII',core_v1)==(b'SLFP',1,0,3,struct.unpack_from('<I',core_v1,16)[0])
knots=struct.unpack_from('<I',core_v1,16)[0]; assert 2<=knots<=1024
rows=[struct.unpack_from('<'+'f'*(knots*2),core_v1,20+i*8*knots) for i in range(3)]
def density_mid(xs,ys):
    i=bisect_right(xs,0)-1;assert 1<=i<len(xs)-2
    m=lambda i:(ys[i+1]-ys[i])/(xs[i+1]-xs[i])
    hm=lambda a,b:2*a*b/(a+b) if a*b>0 else 0.
    h=xs[i+1]-xs[i];t=-xs[i]/h
    return ((1+2*t)*(1-t)**2*ys[i]+t*(1-t)**2*h*hm(m(i-1),m(i))
        +t*t*(3-2*t)*ys[i+1]+t*t*(t-1)*h*hm(m(i),m(i+1)))
base=[min(row[knots:]) for row in rows]
top=[max(row[knots:]) for row in rows]
scale=[b-a for a,b in zip(base,top)]
s=(root/f'filmprofiles/metal/{stock}.slm1').read_bytes()
slm=struct.unpack_from('<19f',s,0)
assert slm[0]==1. and list(slm[10:13])==base and list(slm[13:16])==top
pairs=[]
if kind=='2383':
    assert sha256(core_v1).hexdigest()=='951c58cdc62af46082321679dcdba244c5f28f6731e5a9576ce316c231829241'
    assert sha256(s).hexdigest()=='ab38f82eefd9532f3cafcd987b4dd800f56d5d06d1acc11ac11628a66c72c427'
    digs=('51c96baf326789079b5be51aeb26d0a1c3d8f9f2fa023b107676cdd578be2583',
          '1ff675023f1a8b6ffb13fcaa92b1c789708a32b8453e77a5d2dede0fd0931dea')
else:
    digs=('fa1b2a35049a4fa1f7c5e69daaf1c977d2fa0374ab94391dcfc7b9a1325c5aac',
          '316d8486267a04e82bc7fcb8f047e094ee180a39e0221067ef6c91c9cf9305e0')
for role,dig,target in zip(('c1','c2'),digs,(27,45)):
    raw=(paper/f'{medium}_{role}.sllut').read_bytes()
    assert sha256(raw).hexdigest()==dig
    assert struct.unpack_from('<4sIII',raw)==(b'SLL1',1,1,target) and len(raw)==72+target**3*6
    domain=struct.unpack_from('<12f',raw,16); table=struct.unpack_from('<'+'H'*(target**3*3),raw,72)
    pairs.append((target,domain,table))
def sample(p,point):
    size,dom,table=p
    v=[min(1,max(0,(x-dom[c])/(dom[c+3]-dom[c])))*(size-1) for c,x in enumerate(point)]
    lo=[int(x) for x in v]; t=[v[i]-lo[i] for i in range(3)]
    out=[0.,0.,0.]
    for corner in product((0,1),repeat=3):
        ix=[min(lo[i]+corner[i],size-1) for i in range(3)]
        index=3*((ix[0]*size+ix[1])*size+ix[2])
        w=math.prod(t[i] if corner[i] else 1-t[i] for i in range(3))
        for c in range(3):out[c]+=w*(dom[6+c]+table[index+c]/65535*(dom[9+c]-dom[6+c]))
    return out
c1,c2=pairs
sampled=[density_mid(row[:knots],row[knots:])-base[c] for c,row in enumerate(rows)]
mid_d=[min(c1[1][3+c],max(0,sampled[c])) for c in range(3)]
raw_mid=sample(c1,mid_d)
floor=[min(.08,max(0,c2[1][6+c]*.78)) for c in range(3)]
target=[.18*(1-f)+f for f in floor]
printer_mid=[0.]*3
for _ in range(5):
    for c in range(3):
        low=c2[1][c];high=c2[1][c+3]
        for _ in range(24):
            m=(low+high)/2;a=list(printer_mid);a[c]=m
            measured=sample(c2,a)[c]
            if measured>target[c]:low=m
            else:high=m
        printer_mid[c]=(low+high)/2
bias=[printer_mid[c]-raw_mid[c] for c in range(3)]
def stage(d,contrast):
    physical=[max(0,min(x,1))*scale[c] for c,x in enumerate(d)]
    Eraw=sample(c1,physical)
    logE=[printer_mid[c]+contrast*(Eraw[c]+bias[c]-printer_mid[c]) for c in range(3)]
    linear=sample(c2,logE)
    paper=[min(1,max(0,(linear[c]-floor[c])/max(.1,1-floor[c]))) for c in range(3)]
    srgb=[12.92*x if x<=.0031308 else 1.055*x**(1/2.4)-.055 for x in paper]
    return dict(normalized_density=d,net_D=physical,raw_C1=Eraw,paper_logH=logE,C2_linear_before_floor=linear,
                linear=paper,srgb=srgb,contrast=contrast)

mid_d_normalized=[x/y for x,y in zip(mid_d,scale)]
assert max(abs(v-.18) for v in stage(mid_d_normalized,1)['linear'])<3e-5
rng=random.Random(45604)
records=[stage(mid_d_normalized,c) for c in (0., .55, 1.,1.4,2.)]
records.extend(stage([float(x) for x in d],c) for d in product((-1,0,1,2),repeat=3) for c in (.65,1.4))
records.extend(stage([rng.uniform(-.2,1.2) for _ in range(3)],rng.uniform(.45,1.8)) for _ in range(60))
def cube_controls(role,p):
    n,d,table=p
    points=[]
    for pos in product((0,n-1),repeat=3):
        points.append(tuple(float(i) for i in pos))
    points += [(3.,5.,12.),(7.,11.,9.),(n-2.,1.,n//2),(-4.,n+1.,6.)]
    points += [tuple(rng.uniform(-2,n+2) for _ in range(3)) for _ in range(40)]
    out=[]
    for g in points:
        x=tuple(d[c]+(d[c+3]-d[c])*g[c]/(n-1) for c in range(3))
        out.append(dict(role=role,input=x,output=sample(p,x)))
    return out
direct=cube_controls("c1",c1)+cube_controls("c2",c2)
# Independently estimate how the existing 512-knot H&D table approaches
# the exact CORE anchor. This isn't a claim about a camera's RAW gray balance.
slm_mid=[]
for c in range(3):
    low,high=struct.unpack_from("<ff",s,4*(19+c*512+255))
    slm_mid.append((low+high)/2)
approx_mid=stage(slm_mid,1)["linear"]
a=dict(scale=scale,base_fog=base,dmax=top,mid_net_D=mid_d,raw_C1_mid=raw_mid,floor=floor,printer_bias=bias,printer_mid_logH=printer_mid,
       max_neutral_error=max(abs(v-.18) for v in records[0]['linear']),records=records,direct=direct,slm_mid_normalized=slm_mid,slm_mid_linear=approx_mid)
print(json.dumps(a,indent=2))
