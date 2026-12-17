#!/usr/bin/env python3
"""Digitize, then generate the shared opt-in F-4016 D-76 material kernel.

Normal generation uses small published numerical samples and needs only stdlib.
Optional --pdf verifies the exact primary PDF with PyMuPDF (no network).
"""
import argparse
import bisect
import hashlib
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
TABLE = ROOT/'tools/strategy/d76-f4016.json'
GLSL = ROOT/'app/src/main/resources/silverlab/d76.glsl'
METAL = ROOT/'ios/SilverLab/Engine/FilmEmulsion.metal'
PIN = '00518d7d1e296d6065f6e41ea3db999e5d8714679fb3d2b76d9a49eb207113be'
URL = 'https://www.kodakprofessional.com/sites/default/files/wysiwyg/pro/resources/f4016_TMax_100.pdf#page=8'
BEGIN = '// BEGIN GENERATED D76'
END = '// END GENERATED D76'


def extract(path):
    import fitz
    if hashlib.sha256(path.read_bytes()).hexdigest() != PIN:
        raise ValueError('Different Kodak revision; visually recheck graph and axes')
    page = fitz.open(path)[7]
    graphs = page.get_drawings()
    # Coordinates read from the graph's own vector tick strokes. PDF y points down.
    x0 = graphs[116]['rect'].x0
    dx = (x0-graphs[123]['rect'].x0)/3
    y1 = graphs[122]['rect'].y0
    dy = (y1-graphs[120]['rect'].y0)/2
    assert abs(x0-503.156)<.002 and abs(dx-36.888)<.002 and abs(dy-46.1185)<.002
    # Cross-check label swatches against the matching trace dash patterns.
    ids = [114,112,113]
    assert [graphs[i]['dashes'] for i in ids] == [graphs[i]['dashes'] for i in [110,109,108]]

    def samples(index):
        xy = []
        for op,*p in graphs[index]['items']:
            if op == 'l':
                xy.extend((q.x,q.y) for q in p)
            elif op == 'c':
                for n in range(257):
                    t = n/256
                    b = ((1-t)**3,3*t*(1-t)**2,3*t*t*(1-t),t**3)
                    xy.append((sum(k*q.x for k,q in zip(b,p)),sum(k*q.y for k,q in zip(b,p))))
            else:
                raise ValueError(op)
        xs, ys = zip(*sorted(set(xy)))
        return xs,ys

    curves = [samples(i) for i in ids]
    def digitized(log_h,col):
        x = x0 + dx*log_h
        xs,ys = curves[col]
        j = bisect.bisect_right(xs,x)
        assert 0<j<len(xs)
        y = ys[j-1] + (ys[j]-ys[j-1])*(x-xs[j-1])/(xs[j]-xs[j-1])
        return round(1+(y1-y)/dy,5)

    grid = [i/10 for i in range(-31,7)]
    data = [[x,*[digitized(x,i) for i in range(3)]] for x in grid]
    probes = [-2.96,-2.53,-1.87,-1.41,-.77,-.34,.17,.55]
    holdout = [[x,*[digitized(x,i) for i in range(3)]] for x in probes]
    return {
        'stock':'tmax100','process':'Kodak D-76, small tank, 20 °C, daylight, diffuse visual',
        'source':URL,'pdf_sha256':PIN,'page':8,'figure':'Characteristic Curves, upper right',
        'exposure_unit':'log10(H / (1 lx s))','density_unit':'absolute diffuse visual OD',
        'minutes':[6,7.5,10],
        'digitization':'vector line centres via x/y tick calibration; cubic chord subdivision 256; stroke half-width ≈0.0078 D; five decimals are computational resolution only',
        'samples':data,'vector_holdout':holdout,
    }


def metadata(data):
    t=data['samples']
    assert data['minutes']==[6,7.5,10] and len(t)==38
    step=t[1][0]-t[0][0]
    assert all(abs((b[0]-a[0])-step)<1e-8 for a,b in zip(t,t[1:]))
    assert all(0<min(row[1:])<=max(row[1:])<4 for row in t)
    assert all(a[i]<=b[i] for a,b in zip(t,t[1:]) for i in [1,2,3])
    assert all(row[1]<=row[2]+0.002 and row[2]<=row[3]+0.002 for row in t)
    for a,b in zip(t,t[1:]):
        if a[2]<=1<=b[2]:
            return (t[0][0],t[-1][0],step,a[0]+(b[0]-a[0])*(1-a[2])/(b[2]-a[2]))
    raise ValueError('No 7.5 min D=1 anchor')


def shader(data,metal):
    low,high,step,anchor=metadata(data)
    t=data['samples']
    n=len(t)
    v3='float3' if metal else 'vec3'
    decl=f'constant float3 slD76Table[{n}] = {{' if metal else f'const vec3 slD76Table[{n}] = vec3[{n}]('
    rows=',\n'.join('    '+v3+'('+', '.join(f'{d:.5f}' for d in row[1:])+')' for row in t)
    return f"""{BEGIN} — tools/strategy/d76.py; Kodak F-4016 page 8, D-76 only.
{decl}
{rows}
{'};' if metal else ');'}
float slD76Density(float logH, float minutes) {{
    float u = (clamp(logH, {low:.1f}, {high:.1f}) - ({low:.1f})) / {step:.1f};
    int i = clamp(int(u), 0, {n-2});
    {v3} d = mix(slD76Table[i], slD76Table[i+1], clamp(u-float(i),0.0,1.0));
    float t = clamp(minutes, 6.0, 10.0);
    return t <= 7.5 ? mix(d.x,d.y,(t-6.0)/1.5) : mix(d.y,d.z,(t-7.5)/2.5);
}}
float slD76DensityFromLinear({v3} rgb, float exposureEv, float minutes) {{
    float y = dot(max(rgb,{v3}(0.0)),{v3}(0.2126,0.7152,0.0722));
    // Floor is the lowest documented sample, NOT zero density or measured Dmin.
    if (!(y > 0.0)) return slD76Density({low:.1f},minutes);
    // 18% relative linear-sRGB neutral maps to total D=1 at 7.5 min; not a phone meter.
    float logH = {anchor:.7f} + (log2(y / 0.18) + exposureEv) * 0.3010299957;
    return slD76Density(logH,minutes);
}}
{END}"""


def main():
    w=argparse.ArgumentParser(description=__doc__)
    w.add_argument('--pdf',type=Path)
    w.add_argument('--check',action='store_true')
    a=w.parse_args()
    if a.pdf:
        expected=json.dumps(extract(a.pdf),indent=2,ensure_ascii=False)+'\n'
        if a.check:
            if TABLE.read_text()!=expected: raise SystemExit('Stale Kodak D-76 numeric data')
        else:
            TABLE.write_text(expected)
    data=json.loads(TABLE.read_text())
    low,high,step,anchor=metadata(data)
    gl=shader(data,False)+'\n'
    metal=METAL.read_text()
    start=metal.index(BEGIN)
    end=metal.index(END,start)+len(END)
    ms=metal[:start]+shader(data,True)+metal[end:]
    for path,expected in [(GLSL,gl),(METAL,ms)]:
        if a.check:
            if path.read_text()!=expected: raise SystemExit('Stale generated D-76: '+str(path))
        else:
            path.write_text(expected)
    print(f'Kodak F-4016: {low:.1f} ≤ logH ≤ {high:.1f} at {step:.1f}; 7.5 min D=1 at {anchor:.7f}')


if __name__=='__main__':
    main()

