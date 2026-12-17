"""Estimate radial spectrum of flat fields. Flat scans are measured in pixels;
physical pitch must be independently specified. A normalized PSD cannot set RMS."""
import numpy as np
from pathlib import Path
import subprocess,sys

def spectrum(a):
    n=128
    win=np.outer(np.hanning(n),np.hanning(n))
    blocks=a.reshape(a.shape[0]//n,n,a.shape[1]//n,n).transpose(0,2,1,3).reshape(-1,n,n)
    std=blocks.std(axis=(1,2))
    blocks=blocks[(std>0.6*np.median(std))&(std<1.6*np.median(std))]
    if len(blocks)<8: raise ValueError('Insufficient homogeneous samples')
    power=abs(np.fft.fft2((blocks-blocks.mean(axis=(1,2),keepdims=True))*win))**2
    ps=power.mean(axis=0)
    f=np.fft.fftfreq(n)
    radius=np.hypot(f[:,None],f)
    # 0.04..0.48 cycles/pixel, omitting field drift and Nyquist edge.
    edges=np.linspace(.04,.48,12)
    radial=np.array([ps[(radius>=l)&(radius<h)].mean() for l,h in zip(edges,edges[1:])])
    db=10*np.log10(radial)
    return db-db.mean()

def render(exe,params):
    data=''.join(' '.join(map(str,row))+'\n' for row in params)
    out=subprocess.run([exe],input=data.encode(),stdout=subprocess.PIPE,check=True)
    return np.frombuffer(out.stdout,'<f4').reshape(len(params),512,512)

if __name__=='__main__':
    root=Path(sys.argv[1])
    for name,radius,c in [('250d',.96,.4),('500t',1.06,.42)]:
        frames=np.fromfile(root/(name+'.gray'),'<u2').reshape(2,2304,4096)
        refs=np.array([spectrum(a[128:-128,512:-512]) for a in frames])
        print(name,refs.round(2))
        radii=np.r_[radius,np.arange(.4,2.01,.1)]
        imgs=render(root/'field',[(float(sys.argv[2])/(r*24/2.8),.16,c,.5,0,0,0) for r in radii])
        errors=np.array([np.sqrt(((spectrum(a)-refs[0])**2).mean()) for a in imgs])
        i=errors.argmin()
        print('baseline',errors[0],'best',radii[i],errors[i],spectrum(imgs[i]).round(2))
