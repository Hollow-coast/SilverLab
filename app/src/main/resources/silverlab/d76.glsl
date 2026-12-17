// BEGIN GENERATED D76 — tools/strategy/d76.py; Kodak F-4016 page 8, D-76 only.
const vec3 slD76Table[38] = vec3[38](
    vec3(0.20854, 0.21339, 0.22349),
    vec3(0.20876, 0.21432, 0.22532),
    vec3(0.20911, 0.21526, 0.22762),
    vec3(0.20992, 0.21678, 0.23026),
    vec3(0.21132, 0.21923, 0.23429),
    vec3(0.21354, 0.22354, 0.24100),
    vec3(0.21743, 0.23103, 0.25183),
    vec3(0.22399, 0.24305, 0.26842),
    vec3(0.23557, 0.26161, 0.29280),
    vec3(0.25350, 0.28843, 0.32767),
    vec3(0.27911, 0.32502, 0.37657),
    vec3(0.31267, 0.37225, 0.44132),
    vec3(0.35357, 0.43040, 0.51809),
    vec3(0.40101, 0.49791, 0.60437),
    vec3(0.45474, 0.57195, 0.69827),
    vec3(0.51230, 0.64946, 0.79752),
    vec3(0.57041, 0.72808, 0.89943),
    vec3(0.62702, 0.80605, 1.00090),
    vec3(0.68326, 0.88261, 1.09837),
    vec3(0.73974, 0.95791, 1.19555),
    vec3(0.79705, 1.03260, 1.29262),
    vec3(0.85541, 1.10591, 1.38628),
    vec3(0.91380, 1.17667, 1.47659),
    vec3(0.97122, 1.24422, 1.56364),
    vec3(1.02650, 1.30967, 1.64758),
    vec3(1.08001, 1.37347, 1.72864),
    vec3(1.13360, 1.43674, 1.80704),
    vec3(1.18709, 1.49991, 1.88405),
    vec3(1.23928, 1.56475, 1.96056),
    vec3(1.29074, 1.63074, 2.03368),
    vec3(1.34494, 1.69599, 2.10456),
    vec3(1.40154, 1.75994, 2.17425),
    vec3(1.45822, 1.82332, 2.24372),
    vec3(1.51465, 1.88666, 2.31394),
    vec3(1.57249, 1.95046, 2.38592),
    vec3(1.63216, 2.01403, 2.46079),
    vec3(1.69281, 2.07641, 2.53907),
    vec3(1.75413, 2.13809, 2.61806)
);
float slD76Density(float logH, float minutes) {
    float u = (clamp(logH, -3.1, 0.6) - (-3.1)) / 0.1;
    int i = clamp(int(u), 0, 36);
    vec3 d = mix(slD76Table[i], slD76Table[i+1], clamp(u-float(i),0.0,1.0));
    float t = clamp(minutes, 6.0, 10.0);
    return t <= 7.5 ? mix(d.x,d.y,(t-6.0)/1.5) : mix(d.y,d.z,(t-7.5)/2.5);
}
float slD76DensityFromLinear(vec3 rgb, float exposureEv, float minutes) {
    float y = dot(max(rgb,vec3(0.0)),vec3(0.2126,0.7152,0.0722));
    // Floor is the lowest documented sample, NOT zero density or measured Dmin.
    if (!(y > 0.0)) return slD76Density(-3.1,minutes);
    // 18% relative linear-sRGB neutral maps to total D=1 at 7.5 min; not a phone meter.
    float logH = -1.1436471 + (log2(y / 0.18) + exposureEv) * 0.3010299957;
    return slD76Density(logH,minutes);
}
// END GENERATED D76
