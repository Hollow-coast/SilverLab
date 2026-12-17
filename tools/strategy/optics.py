#!/usr/bin/env python3
"""Emit the same three-ring, normalized scattering operator for GLSL and MSL."""
from pathlib import Path
import math,sys
ROOT=Path(__file__).resolve().parents[2]
START='// BEGIN GENERATED OPTICS'
END='// END GENERATED OPTICS'
def shader(msl):
    v2,v3=('float2','float3') if msl else ('vec2','vec3')
    tex='texture2d<float, access::sample>' if msl else 'sampler2D'
    sample=('t.sample(slLinear,slMirror(at)).rgb' if msl else 'texture(t,slMirror(at)).rgb')
    s=START+' — tools/strategy/optics.py\n'
    s+='V2 slMirror(V2 p) { return 1.0 - abs(fract(0.5*p)*2.0-1.0); }\n'
    s+='V3 slOptRead(TEX t, V2 at) {\n'
    if msl:s+='    constexpr sampler slLinear(coord::normalized, filter::linear, address::clamp_to_edge);\n'
    s+='    return '+sample+';\n}\n'
    s+='''// Film-plane radii in µm and weights are MODEL parameters, not measured PSFs.
V3 slOpticalTransfer(TEX t, V2 uv, V2 uvPerUm, V3 tint, float strength) {
    V3 center=slOptRead(t,uv);
    V3 fraction=clamp(0.65*strength*tint,V3(0.0),V3(0.55));
    if (max(fraction.r,max(fraction.g,fraction.b))<=0.0) return center;
    V3 diffuse=V3(0.0);
'''
    for i,(radius,weights) in enumerate([(12.0,(.44,.54,.69)),(45.0,(.34,.33,.23)),(130.0,(.22,.13,.08))]):
        s+='    {\n        V3 ring=V3(0.0);\n'
        # Eight equal directions, explicitly paired for zero centroid.
        for j in range(4):
            theta=j*math.pi/4+i*math.pi/12
            dx,dy=radius*math.cos(theta),radius*math.sin(theta)
            s+=f'        V2 o{j}=uvPerUm*V2({dx:.7f},{dy:.7f}); ring+=slOptRead(t,uv+o{j})+slOptRead(t,uv-o{j});\n'
        s+='        diffuse+=ring*(1.0/8.0)*V3('+','.join(map(str,weights))+');\n    }\n'
    s+='    return mix(center,diffuse,fraction);\n}\n'+END
    return s.replace('V2',v2).replace('V3',v3).replace('TEX',tex)

if __name__=='__main__':
    for rel,msl in [('app/src/main/resources/silverlab/optics.glsl',False),('ios/SilverLab/Engine/FilmEmulsion.metal',True)]:
        path=ROOT/rel; old=path.read_text()
        a=old.index(START);b=old.index(END,a)+len(END)
        new=old[:a]+shader(msl)+old[b:]
        if '--check' in sys.argv:
            if old!=new:sys.exit('Stale shared optics: '+rel)
        else:path.write_text(new)

