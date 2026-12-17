#!/usr/bin/env python3
"""Generate the shared, opt-in 48 µm aperture-referenced grain field (GLSL/Metal).
Two broad bands are a *model*, not a recovered crystal-size distribution.
Fixed phases support repeatable crops and tests; no image-dependent seed."""
from pathlib import Path
import math
import sys

ROOT = Path(__file__).resolve().parents[2]
BEGIN = '// BEGIN GENERATED RMS48'
END = '// END GENERATED RMS48'
def waves():
    for i in range(32):
        band=i%2
        f=(15+14*((i*.754877666+.17)%1) if band==0 else 35+33*((i*.569840291+.23)%1))/1000
        angle=math.pi*((i*.61803398875+.19)%1)
        phase=2*math.pi*((i*.41421356+.31*i*i)%1)
        yield 2*math.pi*f*math.cos(angle),2*math.pi*f*math.sin(angle),phase,1. if band==0 else .7

def disk_gain(x):
    # Fourier transform of a uniform disk = 2*J1(x)/x. |x| <= 10.3.
    term=total=1.
    for j in range(1,38):
        term *= -(x/2)**2/(j*(j+1))
        total += term
    return total

def block(metal):
    w=list(waves())
    normalization=math.sqrt(sum((a*disk_gain(24*math.hypot(kx,ky)))**2/2 for kx,ky,_,a in w))
    v2,v4=('float2','float4') if metal else ('vec2','vec4')
    arr='constant float4 rms48Wave[32] = {\n' if metal else 'const vec4 rms48Wave[32] = vec4[32](\n'
    end='};' if metal else ');'
    rows=',\n'.join('    '+v4+'('+', '.join('%.9f'%v for v in (x,y,p,a/normalization))+')' for x,y,p,a in w)
    return (BEGIN+" — regenerate with tools/strategy/grain48.py\n"+arr+rows+'\n'+end+'''
float rms48Sinc(float x) { return abs(x) < 0.0001 ? 1.0 : sin(x) / x; }
// Analytic integral of each plane wave over the *output pixel* in film µm.
float rms48Field(V2 center, V2 footprint) {
    float sum = 0.0;
    for (int i = 0; i < 32; ++i) {
        V4 w = rms48Wave[i];
        V2 halfWidth = 0.5 * w.xy * footprint;
        sum += w.w * sin(dot(w.xy, center) + w.z) * rms48Sinc(halfWidth.x) * rms48Sinc(halfWidth.y);
    }
    return sum;
}
float rms48Residual(float normD, float reference, float amplitude, V2 center, V2 footprint) {
    float d = clamp(normD, 0.0, 1.0);
    // The datasheet constrains one density only. The bounded envelope is modeled.
    float envelope = sqrt(max(d*(1.0-d), 0.0) / max(reference*(1.0-reference), 0.000001));
    return amplitude * envelope * rms48Field(center, footprint);
}
'''.replace('V2',v2).replace('V4',v4)+END)

if __name__ == '__main__':
    for filename,metal in [('app/src/main/resources/silverlab/grain.glsl',False),('ios/SilverLab/Engine/FilmEmulsion.metal',True)]:
        path=ROOT/filename
        old=path.read_text()
        start=old.index(BEGIN); stop=old.index(END,start)+len(END)
        new=old[:start]+block(metal)+old[stop:]
        if '--check' in sys.argv:
            if old!=new: sys.exit('Stale RMS48 source: '+filename)
        else:
            path.write_text(new)

