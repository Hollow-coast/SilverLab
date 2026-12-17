"""Extract numerical Status M data from Kodak E-4051 rev 1-25, page 4.
Run from project root with PyMuPDF and numpy, passing the downloaded PDF.
"""
from pathlib import Path
import fitz, hashlib, json, struct, sys
import numpy as np
url='https://www.kodakprofessional.com/sites/default/files/2025-07/e4051.pdf'
pdf=Path(sys.argv[1])
digest=hashlib.sha256(pdf.read_bytes()).hexdigest()
if digest!='1f3430cd8e1b4ad370d8bbf8c648f6f5871a9911dfd5794613e9bbf3bbf9cb82':
    raise ValueError('Recheck graph axes and path indices for this PDF edition')
doc=fitz.open(pdf)
page=doc[3]
assert 'Log H Ref: -1.051' in page.get_text()
paths=page.get_drawings()
n=401
blob=bytearray(struct.pack('<4s4I',b'SLFP',1,0,3,n))
for idx in (33,32,31):
    t=np.linspace(0,1,65)[:,None]
    pts=[]
    for op,a,b,c,d in paths[idx]['items']:
        assert op=='c'
        pts.extend((1-t)**3*list(a)+3*t*(1-t)**2*list(b)+3*t*t*(1-t)*list(c)+t**3*list(d))
    x,y=np.array(pts).T
    assert np.all(np.diff(x)>=-1e-4)
    # Use labelled ticks (log H -3 and 0, D 1 and 3).
    h=(x-229.122)*3/(229.122-118.380)
    density=1+(241.323-y)*2/(241.323-148.520)
    grid=np.linspace(h[0],h[-1],n)
    values=np.maximum.accumulate(np.interp(grid,h,density))
    blob.extend(np.array([grid+1.051,values],dtype='<f4').tobytes())
    print(values[0],np.interp(-1.051,grid,values),values[-1])
# No fabricated spectra, H&D coefficients, grain or paper data.
blob.extend(bytes(4*(3+9+3+3+81+3)))
root=Path('app/src/main/assets/filmprofiles')
(root/'portra160.slfp').write_bytes(blob)
p=root/'manifest.json'
m=json.loads(p.read_text())
m['notes']=[s for s in m['notes'] if 'Portra 160' not in s]+['Portra 160 uses separate Kodak E-4051 measurements. Fotufilm attribution and licence apply only to Fotufilm data.']
m['files']=[r for r in m['files'] if r['id']!='portra160']
m['files'].append(dict(id='portra160',asset='portra160.slfp',sourceFile=url,sourceSha256=digest,
    sha256=hashlib.sha256(blob).hexdigest(),bytes=len(blob),monochrome=False,reversal=False,curveCount=3,sampleCounts=[n]*3,
    source='Kodak E-4051, p. 4, Status M, daylight. Digitized numerical data.',license='See original publication'))
p.write_text(json.dumps(m,indent=2,ensure_ascii=False)+'\n')
