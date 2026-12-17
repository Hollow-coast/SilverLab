"""Simulated green-channel spectra at a common pitch. No stock scans implied."""
from spectrum import spectrum, render, np, Path, sys
import csv
root=Path(sys.argv[1])
rows=[]
params=[]
for line in (root/'params').read_text().splitlines():
    key,*args=line.split()
    r,c,g,mn,mx,mono,slide,target=map(float,args)
    span=mx-mn
    d=(1-(1-mn)/span) if slide else 1/span
    rows.append((key,span,target))
    params.append((6/(r*24/2.8),g,c,d,234.25,int(mono),0))
fields=render(root/'field',params)
axis=np.arange(8)-3.5
aperture=(np.hypot(axis[:,None],axis)<=4).astype(float)
aperture/=aperture.sum()
out=csv.writer(sys.stdout)
out.writerow(['stock','RMS48_target','RMS48_simulated']+[f'{f:.2f} cyc/px dB' for f in np.arange(.06,.48,.04)])
for (name,span,target),field in zip(rows,fields):
    # Aperture averages transmission. No JPEG or 8-bit display transform.
    t=10**(-span*field.reshape(64,8,64,8).transpose(0,2,1,3))
    rms=np.std(-np.log10((t*aperture).sum(axis=(2,3))))*1000
    out.writerow([name,int(target),round(rms,3),*spectrum(field).round(3)])
