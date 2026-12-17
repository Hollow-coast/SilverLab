// BEGIN GENERATED OPTICS — tools/strategy/optics.py
vec2 slMirror(vec2 p) { return 1.0 - abs(fract(0.5*p)*2.0-1.0); }
vec3 slOptRead(sampler2D t, vec2 at) {
    return texture(t,slMirror(at)).rgb;
}
// Film-plane radii in µm and weights are MODEL parameters, not measured PSFs.
vec3 slOpticalTransfer(sampler2D t, vec2 uv, vec2 uvPerUm, vec3 tint, float strength) {
    vec3 center=slOptRead(t,uv);
    vec3 fraction=clamp(0.65*strength*tint,vec3(0.0),vec3(0.55));
    if (max(fraction.r,max(fraction.g,fraction.b))<=0.0) return center;
    vec3 diffuse=vec3(0.0);
    {
        vec3 ring=vec3(0.0);
        vec2 o0=uvPerUm*vec2(12.0000000,0.0000000); ring+=slOptRead(t,uv+o0)+slOptRead(t,uv-o0);
        vec2 o1=uvPerUm*vec2(8.4852814,8.4852814); ring+=slOptRead(t,uv+o1)+slOptRead(t,uv-o1);
        vec2 o2=uvPerUm*vec2(0.0000000,12.0000000); ring+=slOptRead(t,uv+o2)+slOptRead(t,uv-o2);
        vec2 o3=uvPerUm*vec2(-8.4852814,8.4852814); ring+=slOptRead(t,uv+o3)+slOptRead(t,uv-o3);
        diffuse+=ring*(1.0/8.0)*vec3(0.44,0.54,0.69);
    }
    {
        vec3 ring=vec3(0.0);
        vec2 o0=uvPerUm*vec2(43.4666622,11.6468570); ring+=slOptRead(t,uv+o0)+slOptRead(t,uv-o0);
        vec2 o1=uvPerUm*vec2(22.5000000,38.9711432); ring+=slOptRead(t,uv+o1)+slOptRead(t,uv-o1);
        vec2 o2=uvPerUm*vec2(-11.6468570,43.4666622); ring+=slOptRead(t,uv+o2)+slOptRead(t,uv-o2);
        vec2 o3=uvPerUm*vec2(-38.9711432,22.5000000); ring+=slOptRead(t,uv+o3)+slOptRead(t,uv-o3);
        diffuse+=ring*(1.0/8.0)*vec3(0.34,0.33,0.23);
    }
    {
        vec3 ring=vec3(0.0);
        vec2 o0=uvPerUm*vec2(112.5833025,65.0000000); ring+=slOptRead(t,uv+o0)+slOptRead(t,uv-o0);
        vec2 o1=uvPerUm*vec2(33.6464759,125.5703574); ring+=slOptRead(t,uv+o1)+slOptRead(t,uv-o1);
        vec2 o2=uvPerUm*vec2(-65.0000000,112.5833025); ring+=slOptRead(t,uv+o2)+slOptRead(t,uv-o2);
        vec2 o3=uvPerUm*vec2(-125.5703574,33.6464759); ring+=slOptRead(t,uv+o3)+slOptRead(t,uv-o3);
        diffuse+=ring*(1.0/8.0)*vec3(0.22,0.13,0.08);
    }
    return mix(center,diffuse,fraction);
}
// END GENERATED OPTICS
