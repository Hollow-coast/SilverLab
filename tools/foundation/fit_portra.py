"""One regularized Gauss-Newton step on training patches only. Refit scanner nuisance matrix at each step."""
import sys, os, json
from pathlib import Path
import numpy as np
root=Path(__file__).resolve().parent
sys.path.insert(0,str(root.parent/'p2'))
from scan_validation import inspect,predict
os.environ['SLFP_SPECTRAL81']='1'
rows,train,test=inspect('Portra400',True)
data=json.loads((root/'calibration.json').read_text())['portra400']

def samples(tag): return np.array(data[tag]['rows'])[:,1:]
M=samples('SENS').T@(samples('BASI')*samples('ILLU'))
M/=M.sum(1,keepdims=True)
os.environ['SLFP_PORTRA_TRIAL']=','.join(map(str,M.flatten()))
rgb=np.array([row[2] for row in rows])[train]
target=np.array([row[3] for row in rows])[train]
# Perturb each layer's red/green weight relative to blue. Preserve exposure of neutral patches.
directions=np.array([np.outer(u,v) for u in np.eye(3)[[0,2]] for v in [[1,0,-1],[0,1,-1]]])
def encode(matrix):
    corrected=rgb@np.linalg.solve(M,matrix).T
    assert corrected.min()>=0
    return ''.join('kodak_portra_400 '+' '.join(map(str,x))+'\n' for x in corrected)
def residual(x):
    return (x@np.linalg.lstsq(x,target,rcond=None)[0]-target).ravel()
eps=.00001
batch=predict(encode(M)+''.join(encode(M+eps*d) for d in directions)).reshape(len(directions)+1,-1,3)
r=residual(batch[0])
J=np.stack([(residual(b)-r)/eps for b in batch[1:]],axis=1)
step=np.linalg.solve(J.T@J+5*np.eye(len(J.T)),-J.T@r)
delta=np.einsum('i,ijk->jk',step,directions)
delta*=min(1,.06/abs(delta).max(),min(-.95*M[delta<0]/delta[delta<0]))
print(json.dumps(dict(n=int(train.sum()),base=M.tolist(),matrix=(M+delta).round(8).tolist(),ridge=5),indent=2))
