"""Secondary D65 check, excluding the two EVs used to compare candidate corrections."""
import json, os, sys
from pathlib import Path
import numpy as np
root=Path(__file__).resolve().parent
sys.path.insert(0,str(root.parent/'p2'))
from scan_validation import inspect,predict
rows,train,primary=inspect('Portra400',True)
novel={x[1] for x,flag in zip(rows,primary) if flag}
control=np.array([row[1] in novel and row[0] not in [-2,2] for row in rows])
assert not ((primary|train)&control).any()
data=json.loads((root/'calibration.json').read_text())['portra400']
def values(tag): return np.array(data[tag]['rows'])[:,1:]
proj=values('SENS').T@(values('BASI')*values('ILLU'))
proj/=proj.sum(1,keepdims=True)
raw=''.join('kodak_portra_400 '+' '.join(map(str,row[2]))+'\n' for row in rows)
target=np.array([row[3] for row in rows])
report={}
for option in ['legacy','spectral','corrected']:
    os.environ['SLFP_SPECTRAL81']='0' if option=='legacy' else '1'
    os.environ.pop('SLFP_PORTRA_TRIAL',None)
    if option=='spectral': os.environ['SLFP_PORTRA_TRIAL']=','.join(map(str,proj.flatten()))
    model=predict(raw)
    matrix=np.linalg.lstsq(model[train],target[train],rcond=None)[0]
    diff=abs((model@matrix-target)[control])
    report[option]=dict(n=len(diff),mae=float(diff.mean()),rgb=diff.mean(0).tolist(),
                        p95=float(np.percentile(diff,95)))
print(json.dumps(report,indent=2))
