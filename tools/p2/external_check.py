"""HP5 sheet test and TriLED cross-light check. No fitting."""
import json, sys
from pathlib import Path
from fractions import Fraction
import numpy as np
from scan_validation import linear_rgb, predict

# Approximate hand readings, Otto Beyer HP5-PLUS-Test-3, Fig.1 orange N curve.
# Zone V mapped to 18% scene grey. Relative contrast removes unknown fog.
reference=np.array([.10,.22,.40,.58,.76,.94,1.12,1.30,1.46,1.64])
d=predict(''.join(f'ilford_hp5_400 {x} {x} {x}\n' for x in .18*2.**np.arange(-4,6)))[:,0]
print('HP5',d.round(3),'MAE relative to V',abs((d-d[4])-(reference-reference[4])).mean(),
      'III-VII slope', (d[6]-d[2])/4,'reference',(reference[6]-reference[2])/4)
# Raw RGB is not D65 Rec.2020. Test relative exposure response of each patch.
for name in ['Portra400','Portra160','Ektar100']:
    data=json.loads((Path(sys.argv[1])/(name+'.json')).read_text())
    assert data['input_space']=='camera_raw_rgb' and len(data['targets'])==7
    targets=data['targets']
    samples={}
    for line in targets[3]['profcheck_output'].splitlines():
        if 'should be' not in line: continue
        rgb=linear_rgb(list(map(float,line.split('should be')[1].split())))
        if rgb.min()>0: samples[line.split(':')[0].split()[-1]]=rgb
    keys=sorted(samples)[::4]
    stock='kodak_'+name[:-3].lower()+'_'+name[-3:]
    raw=''.join(stock+' '+' '.join(map(str,samples[k]*2.**ev))+'\n' for ev in range(-3,4) for k in keys)
    pred=predict(raw).reshape(7,-1,3)
    g=np.array([[t['patches'][k]['g']/float(Fraction(t['shutter'].rstrip('s'))) for k in keys] for t in targets])
    assert np.all(g>0)
    response=-np.log10(g/g[3])
    diff=abs((pred[:,:,1]-pred[3,:,1])-response)
    print(name,len(keys),'green delta D error by EV',diff.mean(axis=1).round(4),
          'MAE +/-2',diff[[1,5]].mean(),'measured reversals',np.sum(np.diff(response,axis=0)<0))
