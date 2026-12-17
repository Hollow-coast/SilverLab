"""Run after :app:testDebugUnitTest --rerun. Guard changes to the six curve comparisons."""
import csv, json, math, sys
from pathlib import Path
root = Path(__file__).resolve().parent
refs = json.loads((root/'reference.json').read_text())
expected = {(k,c,float(row[0])):row[i+1] for k,r in refs.items()
            for i,c in enumerate(r['channels']) for row in r['HREF']}
errors = {k:[] for k in refs}
with open(root.parents[1]/'app/build/reports/foundation/density.csv') as stream:
    for row in csv.DictReader(stream):
        k = row['profile']
        d = expected.pop((k,row['channel'],float(row['EV'])))
        diff = float(row['model_D'])-d
        if not math.isfinite(diff) or abs(float(row['reference_D'])-d)>1e-6 or abs(diff-float(row['residual_D']))>1e-6:
            raise ValueError(row)
        errors[k].append(diff)
if expected or len(errors)!=6:
    raise ValueError('Incomplete reference set')
summary = {k:dict(n=len(e),mae=sum(map(abs,e))/len(e),max_abs=max(map(abs,e)),
                  bias=sum(e)/len(e),rmse=math.sqrt(sum(x*x for x in e)/len(e))) for k,e in errors.items()}
print(json.dumps(summary,indent=2,sort_keys=True))
if '--initial' not in sys.argv:
    baseline = json.loads((root/'baseline.json').read_text())
    for k,v in summary.items():
        if v['n']!=baseline[k]['n'] or any(v[m]>baseline[k][m]+.0001 for m in ['mae','max_abs','rmse']):
            raise ValueError(f'Investigate density regression: {k}')
