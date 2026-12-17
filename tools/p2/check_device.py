"""Read the last complete P2Probe run and compare display values to IT8 references."""
import re, json, sys
from pathlib import Path
import numpy as np

log=Path(sys.argv[1]).read_text().split('P1Probe : PASS')[-1]
assert 'P2Probe : DONE' in log
root=Path(sys.argv[2])
for stock in ['Portra400','Portra160','Ektar100']:
    value=re.findall('P2IT8 +: '+stock+' ([0-9a-f]+)',log)[-1]
    a=np.frombuffer(bytes.fromhex(value),'u1').reshape(-1,3)
    b,c=np.hsplit(np.loadtxt(root/(stock+'-display.txt')),2)
    assert a.shape==b.shape==(128,3)
    assert abs(a-b).max() <= 1
    print(stock,'engine mean/max',np.mean(abs(a-b)),abs(a-b).max(),
          'scans mean/p95/max',np.mean(abs(a-c)),np.percentile(abs(a-c),95),abs(a-c).max())
bins=json.loads(Path(sys.argv[3]).read_text())['per_bin'][:22]
samples=re.findall(r'HP5 h=.* D=(\S+) sigma=(\S+) x=(\S+) y=(\S+)',log)
assert len(samples)==4
for entry in samples:
    d,sd,x,y=map(float,entry)
    def lookup(func):
        return np.interp(d,[r['d_mid'] for r in bins],[func(r) for r in bins])
    target=lookup(lambda r:r['sigma_grain_common'])
    print('HP5',d,'SD observed/target',sd,target,'relative error',sd/target-1,
          'ACF1 error',x-lookup(lambda r:r['autocorr_x'][1]),y-lookup(lambda r:r['autocorr_y'][1]))
    assert abs(sd/target-1)<0.03
