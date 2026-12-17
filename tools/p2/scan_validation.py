"""Measure density transfer against negicc's flat-fielded D65 / A7R4 IT8 brackets.
Run after :app:assembleDebug. Requires Python numpy, Java 17 and a directory
with the three unmodified <stock>.json bundles specified in README.md.
"""
import json, sys, subprocess, os
from pathlib import Path
from fractions import Fraction
import numpy as np

def linear_rgb(lab):
    # Reference Lab D50 -> XYZ D50 -> Bradford-adapted linear sRGB.
    l,a,b = lab
    fy = (l+16)/116
    t = np.array([fy+a/500,fy,fy-b/200])
    xyz = np.where(t>6/29,t**3,3*(6/29)**2*(t-4/29))*[0.96422,1,0.82521]
    return np.array([[3.1338561,-1.6168667,-0.4906146],[-0.9787684,1.9161415,0.033454],
                     [0.0719453,-0.2289914,1.4052427]]) @ xyz

def predict(raw):
    stdlib=sorted((Path.home()/'.gradle/caches/modules-2/files-2.1/org.jetbrains.kotlin/kotlin-stdlib').glob('*/*/kotlin-stdlib-*.jar'))[-1]
    cp=os.pathsep.join(['app/build/tmp/kotlin-classes/debug','app/src/main/resources',str(stdlib)])
    result=subprocess.run(['java','-cp',cp,'tools/p2/DensityReference.java'],input=raw,text=True,stdout=subprocess.PIPE,check=True)
    return np.fromstring(result.stdout,sep=' ').reshape(-1,3)

def inspect(name, calibration=False):
    data=json.loads((Path(sys.argv[1])/(name+'.json')).read_text())
    assert data['flat_corrected'] and data['input_space']=='rec2020_linear'
    assert len(data['targets'])==7
    base=data['film_base']
    white=np.array([base[c]['avg'] for c in 'rgb'])/float(Fraction(base['shutter'].rstrip('s')))
    rows=[]
    for ev,target in enumerate(data['targets'],-3):
        shutter=float(Fraction(target['shutter'].rstrip('s')))
        for line in target['profcheck_output'].splitlines():
            if 'should be' not in line: continue
            patch=line.split(':')[0].split()[-1]
            rgb=linear_rgb(list(map(float,line.split('should be')[1].split())))
            counts=np.array([target['patches'][patch][c] for c in 'rgb'])
            if rgb.min()<0 or counts.min()<=0: continue
            rows.append((ev,patch,rgb*2.**ev,-np.log10(counts/shutter/white)))
    labels=sorted(set(r[1] for r in rows))
    unseen=set(labels[::4])
    train=np.array([ev not in (-2,2) and k not in unseen for ev,k,*_ in rows])
    test=np.array([ev in (-2,2) and k in unseen for ev,k,*_ in rows])
    if calibration: return rows,train,test
    if len(sys.argv)>2:
        # Optional synthetic input field for the device test. Only patch colours
        # are sent. Scan readings, expected outputs and source images stay off-device.
        path=Path(sys.argv[2])/(name+'.txt')
        path.write_text(''.join(f"{ev+1} "+" ".join(map(str,x/2.**(ev+1)))+"\n"
                                for (ev,_,x,_),keep in zip(rows,test) if keep))
    raw=''.join('kodak_'+name[:-3].lower()+'_'+name[-3:]+' '+' '.join(map(str,x))+'\n' for _,_,x,_ in rows)
    predicted=predict(raw)
    measured=np.array([v[3] for v in rows])
    # Zero intercept keeps open base at zero net density. No per-image correction.
    matrix=np.linalg.lstsq(predicted[train],measured[train],rcond=None)[0]
    def metrics(p):
        diff=abs((p-measured)[test])
        return dict(mae=float(diff.mean()),p95=float(np.percentile(diff,95)),maximum=float(diff.max()))
    if len(sys.argv)>2:
        # Display conversion and clipping are separate from scanner-space fit metrics.
        mat=np.array([[1.660491,-.587641,-.07285],[-.12455,1.1329,-.008349],[-.018151,-.100579,1.11873]])
        def display(d):
            rgb=np.clip(10.**(-d) @ mat.T,0,1)
            return np.rint(255*np.where(rgb<.0031308,12.92*rgb,1.055*rgb**(1/2.4)-.055))
        np.savetxt(Path(sys.argv[2]).parent/(name+'-display.txt'), np.hstack(
            (display(predicted[test]@matrix),display(measured[test]))),fmt='%d')
    return dict(stock=name,total=len(rows),train=int(train.sum()),test=int(test.sum()),
                direct=metrics(predicted),fitted=metrics(predicted@matrix),matrix=matrix.T.tolist())

if __name__ == "__main__":
    print(json.dumps([inspect(n) for n in ('Portra400','Portra160','Ektar100')],indent=2))
