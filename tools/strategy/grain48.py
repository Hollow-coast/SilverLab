#!/usr/bin/env python3
"""Generate the shared, opt-in 48 µm aperture-referenced grain field (GLSL/Metal).
Two broad bands are a *model*, not a recovered crystal-size distribution.
Legacy fixed phases remain; the V1 block accepts 32 original-container phases."""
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
'''.replace('V2',v2).replace('V4',v4)+seeded_block(metal,v2,v4)+END)

def seeded_block(metal,v2,v4):
    abi='constant float4 *phases' if metal else 'vec4 phases[8]'
    return '''
// V1 deterministic math: some shader drivers use a low-accuracy native sine.
// Reduce to +/- pi/2 with split pi; 3.140625 is 201/64 and its product with
// every reduced integer in this interval is exact in Float32. The Taylor
// remainder (degree 11) is < 5.7e-8 in exact arithmetic over that reduced interval.
// Outside the supported physical scale preserve the ordinary library behavior.
float rms48SinV1(float x) {
    if (!(abs(x) < 65536.0)) return sin(x);
    float period = floor(x * 0.3183098861837907 + 0.5);
    float t = (x - period * 3.140625) - period * 0.0009676535897932385;
    float z = t * t;
    float a = t * (1.0 + z * (-0.16666666666666666 + z * (0.008333333333333333
        + z * (-0.0001984126984126984 + z * (0.0000027557319223985893
        - z * 0.00000002505210838544172)))));
    return ((int(period) & 1) == 0) ? a : -a;
}
float rms48SincV1(float x) { return abs(x) < 0.0001 ? 1.0 : rms48SinV1(x) / x; }

// V1: 32 Float32 values in eight packed vec4s, phase i at phases[i/4][i%4].
// Replaces only phase; w.xy frequencies, w.w weights and pixel/aperture model stay fixed.
float rms48SeededField(V2 center, V2 footprint, PHASES) {
    float sum = 0.0;
    for (int i = 0; i < 32; ++i) {
        V4 w = rms48Wave[i];
        V2 halfWidth = 0.5 * w.xy * footprint;
        float phase = phases[i/4][i%4];
        sum += w.w * rms48SinV1(dot(w.xy, center) + phase) * rms48SincV1(halfWidth.x) * rms48SincV1(halfWidth.y);
    }
    return sum;
}
float rms48SeededResidual(float normD, float reference, float amplitude, V2 center, V2 footprint, PHASES) {
    float d = clamp(normD, 0.0, 1.0);
    float envelope = sqrt(max(d*(1.0-d), 0.0) / max(reference*(1.0-reference), 0.000001));
    return amplitude * envelope * rms48SeededField(center, footprint, phases);
}
'''.replace('V2',v2).replace('V4',v4).replace('PHASES',abi)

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

