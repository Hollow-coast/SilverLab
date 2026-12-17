#!/usr/bin/env python3
"""Generate a synthetic wedge and compare native GLES & Metal measurements.

The chart CSV is arithmetic over points read at *different* x positions from
the runtime table. It estimates digitization/sampling error, not stock accuracy.
"""
import argparse
import csv
import json
import math
from pathlib import Path
import struct

ROOT=Path(__file__).resolve().parents[2]
T=json.loads((ROOT/'tools/strategy/d76-f4016.json').read_text())
ANCHOR=next(a[0]+(b[0]-a[0])*(1-a[2])/(b[2]-a[2]) for a,b in zip(T['samples'],T['samples'][1:]) if a[2]<=1<=b[2])
TIMES=[6,7.5,8.75,10]
PHOTOMETRIC=(.2126,.7152,.0722)


def cases():
    names,values=[],[]
    def add(name,rgb):
        names.append(name);values.append((*rgb,1))
    def neutral(name,y):
        add(name,(y,y,y))
    neutral('black',0)
    neutral('below graph',.18*10**(-4-ANCHOR))
    for i in range(-16,17):
        ev=i/2
        neutral(f'{ev:+.1f} EV',.18*2**ev)
    for pos,*_ in T['vector_holdout']:
        neutral(f'original logH={pos:+.2f}',.18*10**(pos-ANCHOR))
    add('same Y red',(.18/PHOTOMETRIC[0],0,0))
    add('same Y green',(0,.18/PHOTOMETRIC[1],0))
    add('same Y blue',(0,0,.18/PHOTOMETRIC[2]))
    neutral('above graph',39)
    return names,values


def density(logh,minutes,rows):
    for a,b in zip(rows,rows[1:]):
        if logh<=b[0]:
            u=max(0.,(logh-a[0])/(b[0]-a[0]))
            dd=[(1-u)*x+u*y for x,y in zip(a[1:],b[1:])]
            break
    else:
        dd=rows[-1][1:]
    return at_time(dd,minutes)


def at_time(dd,minutes):
    if minutes<=7.5:
        return dd[0]+(dd[1]-dd[0])*(minutes-6)/1.5
    return dd[1]+(dd[2]-dd[1])*(minutes-7.5)/2.5


def rgba(path,n):
    raw=path.read_bytes()
    assert len(raw)==len(TIMES)*n*16, (path,len(raw))
    return list(struct.iter_unpack('<ffff',raw))


def encoding(d):
    t=10**(-d)
    return 12.92*t if t<.0031308 else 1.055*t**(1/2.4)-.055


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action',choices=['make','check'])
    parser.add_argument('evidence',type=Path)
    a=parser.parse_args()
    names,values=cases()
    a.evidence.mkdir(parents=True,exist_ok=True)
    if a.action=='make':
        (a.evidence/'wedge.f32').write_bytes(b''.join(struct.pack('<ffff',*x) for x in values))
        return
    N=len(names)
    gd,md,gs,ms=(rgba(a.evidence/(gpu+'-'+mode+'.f32'),N) for gpu,mode in [
        ('gles','D'),('metal','D'),('gles','display'),('metal','display')])
    hold={f'original logH={r[0]:+.2f}':r[1:] for r in T['vector_holdout']}
    max_host=max_chart=max_expected=max_display=0.
    with (a.evidence/'measured-density.csv').open('w') as out:
        wr=csv.writer(out)
        wr.writerow(['time_min','sample','logH','expected_linear_table_D','original_holdout_D',
            'GLES_D','Metal_D','GLES_minus_Metal_D','GLES_minus_original_D','Metal_minus_original_D','GLES_sRGB','Metal_sRGB'])
        for ti,t in enumerate(TIMES):
            last=0.
            for i,(name,rgb) in enumerate(zip(names,values)):
                j=ti*N+i
                assert all(math.isfinite(z) for row in [gd[j],md[j],gs[j],ms[j]] for z in row), (t,name,'nonfinite')
                for row in [gd[j],md[j],gs[j],ms[j]]:
                    assert max(row[:3])-min(row[:3])<1e-6 and row[3]==1., (t,name,'non-neutral/nonopaque')
                y=sum(max(0.,x)*k for x,k in zip(rgb,PHOTOMETRIC))
                x=ANCHOR+math.log10(y/.18) if y>0. else -math.inf
                ref=density(x,t,T['samples'])
                measured_hold=at_time(hold[name],t) if name in hold and t!=8.75 else None
                ge,me=gd[j][0],md[j][0]; g,m=gs[j][0],ms[j][0]
                max_host=max(max_host,abs(ge-me))
                max_expected=max(max_expected,abs(ge-ref),abs(me-ref))
                max_display=max(max_display,abs(g-encoding(ge)),abs(m-encoding(me)),abs(m-g))
                if measured_hold is not None: max_chart=max(max_chart,abs(ge-measured_hold),abs(me-measured_hold))
                if name.endswith(' EV'):
                    assert ge+1e-6>=last,(t,name,'nonmonotonic')
                    last=ge
                if name.startswith('same Y'):
                    assert abs(ge-density(ANCHOR,t,T['samples']))<.002, (t,name,'not the same luma')
                wr.writerow([t,name,x,ref,measured_hold,ge,me,ge-me,ge-measured_hold if measured_hold is not None else None,
                    me-measured_hold if measured_hold is not None else None,g,m])
    for i in range(N):
        assert abs(md[2*N+i][0]-(md[N+i][0]+md[3*N+i][0])*.5)<.00001, '8.75 min interpolation error'
    i=names.index('+2.0 EV');assert md[3*N+i][0]-md[i][0]>.25,'times not visually separated'
    assert max_host<.001 and max_expected<.002 and max_chart<.015 and max_display<.002
    print(f'{N} samples × {len(TIMES)} times: max |GLES−Metal| = {max_host:.8g} D, max |GPU−table| = {max_expected:.8g} D')
    print(f'24 off-grid original-graph values: max |GPU−holdout| = {max_chart:.8g} D; max encoded error = {max_display:.8g}')
    print('PASS: measured FP32 density before sRGB, actual shader display, neutral/finite/clamped, monotone wedge, independent 8.75 min check')


if __name__=='__main__':
    main()

