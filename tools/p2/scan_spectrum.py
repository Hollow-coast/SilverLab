"""Fit symmetric separable scanner response from first frame, validate on second.
No images or pixel samples are embedded. The NPS is for the scan, not bare film.
"""
from spectrum import spectrum, np, Path, sys

def fit(target):
    f=np.fft.fftfreq(128)
    r=np.hypot(f[:,None],f)
    bins=np.floor((r-.04)/.04).astype(int)
    ok=(bins>=0)&(bins<11)
    idx=bins[ok]
    weights=np.bincount(idx)
    matrix=np.cos(2*np.pi*f[:,None]*np.arange(9))*[1,2,2,2,2,2,2,2,2]
    def objective(t):
        p=(matrix@t)**2
        y=10*np.log10(np.bincount(idx,weights=np.outer(p,p)[ok])/weights)
        return np.mean((y-y.mean()-target)**2)
    taps=np.exp(-np.arange(9)**2/4)
    for step in np.geomspace(.04,.00001,35):
        for i in range(1,len(taps)):
            opts=taps+np.arange(-5,6)[:,None]*step*np.eye(9)[i]
            taps=min(opts,key=objective)
    return taps/np.sqrt(2*taps@taps-1)

if __name__=='__main__':
    root=Path(sys.argv[1])
    for name in ['250d','500t']:
        frames=np.fromfile(root/(name+'.gray'),'<u2').reshape(2,2304,4096)
        refs=np.array([spectrum(a[128:-128,512:-512]) for a in frames])
        w=fit(refs[0])
        kernel=np.r_[w[:0:-1],w]
        # Variance of the spatial average in a 48 um disk at the assumed pitch.
        axis=np.arange(16)-7.5
        disk=(np.hypot(axis[:,None],axis)*3.05<=24).astype(float)
        disk/=disk.sum()
        filtered=np.fft.ifft2(np.fft.fft2(disk,(32,32),axes=(0,1))*np.fft.fft2(np.outer(kernel,kernel),(32,32),axes=(0,1))).real
        print(name,'gain',np.linalg.norm(filtered),'weights',w.round(7))
        print('CDF',np.cumsum(w).round(7))
        if (root/'field').exists():
            from spectrum import render
            params={line.split()[0]:line.split() for line in (root/'params').read_text().splitlines()}
            stock=params['kodak_vision3_'+name]
            span=float(stock[5])-float(stock[4])
            d=1/span
            g=(.009 if name=='250d' else .011)/np.linalg.norm(filtered)/span/np.sqrt(d*(1-d))
            # Separate procedural seeds and a reference frame excluded from the fit.
            fields=render(root/'field',[(1,g,.4,d,offset,0,-1 if name=='250d' else -2)
                                         for offset in (0,581,1347,2194)])
            spec=np.mean([spectrum(a) for a in fields],axis=0)
            err=np.sqrt(np.mean((spec-refs[1])**2))
            samples=np.array([(a.reshape(32,16,32,16).transpose(0,2,1,3)*disk).sum(axis=(2,3)) for a in fields])
            print('held-out radial RMSE (dB)',err,'RMS48 x1000',samples.std()*1000*span)
            print('target',refs[1].round(1),'output',spec.round(1))
