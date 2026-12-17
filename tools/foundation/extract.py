"""Reproduce the six external H&D references. Requires PyMuPDF and numpy.
Pass a directory of original datasheets. Missing files are fetched by URL.
"""
import fitz, sys, json, hashlib, urllib.request
from pathlib import Path
import numpy as np
root=Path(__file__).resolve().parent
cache=Path(sys.argv[1])
cache.mkdir(parents=True,exist_ok=True)
pins={name:h for h,name in (r.split() for r in (root/'PDF.sha256').read_text().splitlines())}
refs={}
for line in (root/'sources.tsv').read_text().splitlines():
    key,url=line.split()
    f=cache/(key+'.pdf')
    if not f.exists():
        f.write_bytes(urllib.request.urlopen(url,timeout=45).read())
    digest=hashlib.sha256(f.read_bytes()).hexdigest()
    if digest!=pins[f.name]:
        raise ValueError(f'{key}: changed PDF, recheck chart axes before importing')
    doc=fitz.open(f)
    page={'vision500t':3,'tmax100':8,'velvia50':8}.get(key,4)
    graphs=doc[page-1].get_drawings()
    def curve(index):
        points=[]
        for op,*p in graphs[index]['items']:
            if op=='l':
                points.extend([tuple(a) for a in p])
            elif op=='c':
                t=np.linspace(0,1,128)[:,None]
                points.extend((1-t)**3*list(p[0])+3*(1-t)**2*t*list(p[1])+3*(1-t)*t*t*list(p[2])+t**3*list(p[3]))
            else: raise ValueError(op)
        return np.array(sorted(points,key=lambda p:p[0])).T
    def read(index,x):
        u,v=curve(index)
        assert min(x)>=u.min() and max(x)<=u.max()
        return np.interp(x,u,v)
    info=refs[key]=dict(url=url,sha256=digest,page=page)
    ev=np.arange(-4,5,dtype=float)
    channels='RGB'
    extraction='vector'
    freq=np.array([3,5,10,20,30,40,50,60])
    mtf=None
    if key in ['portra400','ektar100']:
        # PDF axis coordinates in points. MTF is log-log, density is linear.
        portra=key=='portra400'
        h0,x0,y0,j,m,x1,y1,dec=( -1.44,228.74,287.37,36,117,348.43,367.12,72.09) if portra else (-.84,191.91,292.4,33,114,347.58,378.19,66.56)
        protocol='Daylight C-41 Status M, log H ref '+str(h0)
        hd=[(y0-read(i,x0+36.9*(h0+ev*np.log10(2))))/46.12 for i in [j,j-1,j-2]]
        mtf=[100*10**((y1-read(i,x1+72.9*np.log10(freq)))/dec) for i in [m,m-1,m-2]]
    elif key in ['hp5plus400','tmax100']:
        # No stated scene grey. Use D=1.00 as an explicit alignment point.
        hp=key=='hp5plus400'
        protocol='ID-11 stock 7.5 min 20C intermittent' if hp else 'D-76 small tank 6 min 20C daylight diffuse visual'
        j,y0,step,dy=(48,655.32,37,36.4) if hp else (114,241.5,36.89,46.12)
        u,v=curve(j)
        x0=np.interp(1.,(y0-v)/dy,u)
        hd=[(y0-read(j,x0+ev*np.log10(2)*step))/dy]
        channels='Y'
        if not hp:
            mtf=[100*10**((279.37-read(35,71.15+72.9*np.log10(freq)))/66.56)]
    elif key=='vision500t':
        # Read line centres at the camera-stop ticks on a 3x page crop
        # (350,500,563,731). D=0 at y=628 and D=3 at y=94.
        extraction='manual raster'
        protocol='ECN-2 3200K 1/50 s, camera stops'
        hd=(628-np.array([[564,542.5,517,492.5,466.5,441.5,415.5,390.5,365.5],
                          [491,465.5,435,405.5,375.5,346,316,286.5,256.5],
                          [449,422.5,392,363.5,334.5,306.5,277.5,248,219]]))/178
        # Green trace of the independent Status M MTF plot, percent.
        mtf=[[102,103,103,98,83,68,59,48]]
    else:
        # Green dashed trace, daylight. Report approximate densities at
        # log H -1.8 to -0.2, with no attempt to infer an ISO speed point.
        extraction='manual raster'
        protocol='E-6 daylight Status A green trace'
        channels='G'
        h=np.arange(-1.8,-.19,.2)
        hd=[[3.43,3.02,2.50,1.96,1.53,1.17,.87,.61,.45]]
        # Align the decreasing G trace at D=1 just as for monochrome.
        ev=(h-np.interp(1.,hd[0][::-1],h[::-1]))/np.log10(2)
        mtf=[[108,116,122,105,82,62,47,37]]
    align='D1' if key in ['hp5plus400','velvia50','tmax100'] else 'grey'
    info.update(protocol=protocol,alignment=align,extraction=extraction,channels=channels,
                HREF=np.column_stack([ev,*hd]).round(5).tolist())
    if mtf is not None:
        info.update(mtfChannels='RGB' if len(mtf)==3 else ('G' if key=='vision500t' else 'Y'),
                    MTFR=np.column_stack([freq,*mtf]).round(3).tolist())
(root/'reference.json').write_text(json.dumps(refs,indent=2)+'\n')
