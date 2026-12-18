#include <metal_stdlib>
using namespace metal;

struct EmulsionParams {
    float exposureEv;
    float chemicalPush;
    float grainScale;
    float halationScale;
    float printContrast;
    float toeSoftness;
    float shoulderSoftness;
    float dirStrength;
    float grainStrength;
    float crystalRadius;
    float crystalClumping;
    float halationStrength;
    float halationThreshold;
    float dyeSaturation;
    float paperGamma;
    float shoulderRoll;
    float blackCrush;
    float shadowLift;
    float scannerSat;
    float formatScale;
    int isMono;
    int isReversal;
    int viewAsNegative;
    int vintageLens;
    int mcSamples;
    float rms48; // manufacturer SD in optical density; zero selects the legacy field
    int conservativeOptics;
    float d76Minutes; // occupies the existing alignment gap before float3 gamma
    float3 gamma;
    float3 dMin;
    float3 dMax;
    float3 halationTint;
    float3 shadowSplit;
    float3 midWarmth;
    float3 paperWhite;
    float4 cropRect; // minX, minY, spanX, spanY
    float2 rms48FrameUm; // oriented original virtual film extent, never the working texture aspect
    float2 opticalSourceRaster; // original oriented px; inverse virtual film extent for optics only
};
static_assert(__builtin_offsetof(EmulsionParams, cropRect) == 224, "Swift/Metal cropRect ABI");
static_assert(__builtin_offsetof(EmulsionParams, rms48FrameUm) == 240, "Swift/Metal RMS48 extent ABI");
static_assert(__builtin_offsetof(EmulsionParams, opticalSourceRaster) == 248, "Swift/Metal original optics raster ABI");
static_assert(sizeof(EmulsionParams) == 256, "Swift/Metal EmulsionParams stride");

float2 slOpticalUvPerUm(float2 orientedSourceRaster, float formatScale) {
    float shortSide = min(orientedSourceRaster.x, orientedSourceRaster.y);
    return (1.0f / orientedSourceRaster) * (shortSide / (24000.0f * max(formatScale, 0.25f)));
}

struct Lut3DParams {
    int lutSize;
    float strength;
    int hasGrainMat;
    float grainAmt;
    float3 grainRow0;
    float3 grainRow1;
    float3 grainRow2;
};

static inline uint pcgHash(uint v) {
    uint state = v * 747796405u + 2891336453u;
    uint word = ((state >> ((state >> 28u) + 4u)) ^ state) * 277803737u;
    return (word >> 22u) ^ word;
}

static inline float hashUnit(uint2 p, uint salt) {
    uint h = pcgHash(p.x ^ (pcgHash(p.y) + 0x9E3779B9u + salt));
    return float(h & 0x00FFFFFFu) * (1.0f / 16777216.0f);
}

static inline float3 linearToSrgb(float3 c) {
    c = clamp(c, float3(0.0f), float3(1.0f));
    float3 lo = c * 12.92f;
    float3 hi = 1.055f * pow(c, float3(1.0f / 2.4f)) - 0.055f;
    return select(hi, lo, c < float3(0.0031308f));
}

// 10-band smooth spectral reconstruction (410..680 nm) projected onto silver-halide layer sensitivities
static inline float3 spectralEmulsionExposure(float3 linRgb) {
    constexpr float br[10] = {0.01f, 0.02f, 0.03f, 0.05f, 0.09f, 0.19f, 0.48f, 0.82f, 0.94f, 0.98f};
    constexpr float bg[10] = {0.04f, 0.09f, 0.22f, 0.56f, 0.80f, 0.74f, 0.48f, 0.16f, 0.05f, 0.01f};
    constexpr float bb[10] = {0.95f, 0.89f, 0.75f, 0.39f, 0.11f, 0.07f, 0.04f, 0.02f, 0.01f, 0.01f};

    constexpr float sB[10] = {0.26f, 0.34f, 0.24f, 0.11f, 0.04f, 0.01f, 0.00f, 0.00f, 0.00f, 0.00f};
    constexpr float sG[10] = {0.01f, 0.03f, 0.09f, 0.18f, 0.28f, 0.24f, 0.12f, 0.04f, 0.01f, 0.00f};
    constexpr float sR[10] = {0.00f, 0.00f, 0.01f, 0.02f, 0.05f, 0.12f, 0.26f, 0.28f, 0.17f, 0.09f};

    float3 acc = float3(0.0f);
    for (int i = 0; i < 10; i++) {
        float spd = linRgb.r * br[i] + linRgb.g * bg[i] + linRgb.b * bb[i];
        acc.r += spd * sR[i];
        acc.g += spd * sG[i];
        acc.b += spd * sB[i];
    }
    return max(acc, float3(0.0f));
}

static inline float3 hdNormalizedDensity(float3 H, float3 effGamma, float toeSoft, float shoulderSoft) {
    float toeOffset = 0.004f + toeSoft * 0.022f;
    float shoulderFactor = 1.44f - 0.42f * shoulderSoft;
    float3 logH = log2(max(H, float3(0.0f)) + float3(toeOffset));
    float3 x = (logH + float3(2.35f)) * effGamma;
    float3 sig = float3(1.0f) / (float3(1.0f) + exp(-x * shoulderFactor));

    float logZero = log2(toeOffset);
    float3 xZero = (float3(logZero) + float3(2.35f)) * effGamma;
    float3 sigZero = float3(1.0f) / (float3(1.0f) + exp(-xZero * shoulderFactor));
    return clamp((sig - sigZero) / max(float3(1.0f) - sigZero, float3(1e-4f)), float3(0.0f), float3(1.0f));
}

// v0.41: exposure-domain interlayer interimage (DIR) inhibition, mirroring Sensitometry.interlayerInhibition().
static inline float3 interlayerInhibitedExposure(float3 H, float3 normD, float dirStrength, int reversal) {
    float3 src = (reversal == 1) ? (float3(1.0f) - normD) : normD;
    float k = dirStrength * 6.0f;
    float3 inh = k * float3(
        0.69f * src.g + 0.31f * src.b,
        0.69f * src.r + 0.31f * src.b,
        0.31f * src.r + 0.69f * src.g
    );
    inh -= float3((inh.r + inh.g + inh.b) * 0.333333f);
    float dirSign = (reversal == 1) ? 1.0f : -1.0f;
    return H * exp(dirSign * inh);
}

// v0.41: spectral dye unmix in optical-density domain (Beer-Lambert), row sums = 1.0.
static inline float3 dyeUnmixDensity(float3 d) {
    const float3x3 DYE_UNMIX = float3x3(
        float3( 1.19866f, -0.11224f, -0.00290f),
        float3(-0.19760f,  1.23953f, -0.10866f),
        float3(-0.00106f, -0.12729f,  1.11155f)
    );
    float3 u = DYE_UNMIX * d;
    return clamp(mix(d, u, 0.60f), float3(0.0f), float3(1.0f));
}

static inline float3 densityToPrint(float3 dn, float3 dWhite, float3 dMin, float3 dMax, float ge, float crush, float roll, float lift, int reversal) {
    float3 p;
    if (reversal == 1) {
        p = pow(float3(10.0f), -(ge * 0.65f) * (float3(1.0f) - dn) * (dMax - dMin));
    } else {
        p = pow(float3(10.0f), ge * (dn - dWhite) * (dMax - dMin));
    }
    p = max(p - float3(crush), float3(0.0f)) / max(1.0f - crush, 1e-3f);
    constexpr float knee = 0.75f;
    float k = 1.0f + 4.0f * (1.0f - roll);
    float3 over = max(p - float3(knee), float3(0.0f));
    float3 compressed = float3(knee) + (1.0f - knee) * (float3(1.0f) - exp(-over / (1.0f - knee) * k));
    p = select(p, compressed, p > float3(knee));
    return p + lift * (float3(1.0f) - p) * (float3(1.0f) - p);
}

// SLM1: sampled flag, row-major matrix, min/max/white triplets, 3 x 512 LUT.
static inline float3 tripleAt(constant float *table, int i) {
    return float3(table[i], table[i + 1], table[i + 2]);
}

static inline float3 develop(float3 H, float3 gamma, constant EmulsionParams& p,
                             constant float *table, float scale) {
    if (table[0] == 0.0f) return hdNormalizedDensity(H, gamma, p.toeSoftness, p.shoulderSoftness);
    if (!p.isReversal) H = pow(H, float3(scale));
    float3 u = clamp((log10(max(H, float3(1e-9f)) / 0.18f) + 4.0f) * 0.125f, 0.0f, 1.0f) * 511.0f;
    float3 d;
    for (int c = 0; c < 3; ++c) {
        int base = 19 + 512 * c;
        int i = int(u[c]);
        d[c] = mix(table[base + i], table[base + min(i + 1, 511)], u[c] - float(i));
    }
    return p.isReversal ? saturate(d * scale) : d;
}

// One candidate per lattice cell. Overlap adds optical density, so the
// expectation is active probability times mean disc area, including overlaps.
static inline float sampleGrainCount(float2 pos, float normD, float sigmaR, uint salt) {
    int2 cell = int2(floor(pos));
    float2 fracP = pos - float2(cell);
    float mu = clamp(normD * 2.8f, 0.05f, 3.6f);
    float hit = 0.0f;
    for (int dy = -1; dy <= 1; dy++) {
        for (int dx = -1; dx <= 1; dx++) {
            int2 nc = cell + int2(dx, dy);
            uint h = pcgHash(uint(nc.x) ^ (pcgHash(uint(nc.y)) + salt));
            float2 center = float2(dx, dy) + float2(float(h & 0xFFFFu), float(h >> 16u)) / 65535.0f;
            float r = sigmaR * (0.65f + 0.70f * float(pcgHash(h) & 0xFFFFu) / 65535.0f);
            float dist = length(fracP - center);
            if (dist < r && (float(pcgHash(h ^ 0x517CC1B7u) & 0xFFFFu) / 65535.0f) < (mu * 0.30f)) {
                hit += 1.0f;
            }
        }
    }
    return hit;
}

// BEGIN GENERATED OPTICS — tools/strategy/optics.py
float2 slMirror(float2 p) { return 1.0 - abs(fract(0.5*p)*2.0-1.0); }
float3 slOptRead(texture2d<float, access::sample> t, float2 at) {
    constexpr sampler slLinear(coord::normalized, filter::linear, address::clamp_to_edge);
    return t.sample(slLinear,slMirror(at)).rgb;
}
// Film-plane radii in µm and weights are MODEL parameters, not measured PSFs.
float3 slOpticalTransfer(texture2d<float, access::sample> t, float2 uv, float2 uvPerUm, float3 tint, float strength) {
    float3 center=slOptRead(t,uv);
    float3 fraction=clamp(0.65*strength*tint,float3(0.0),float3(0.55));
    if (max(fraction.r,max(fraction.g,fraction.b))<=0.0) return center;
    float3 diffuse=float3(0.0);
    {
        float3 ring=float3(0.0);
        float2 o0=uvPerUm*float2(12.0000000,0.0000000); ring+=slOptRead(t,uv+o0)+slOptRead(t,uv-o0);
        float2 o1=uvPerUm*float2(8.4852814,8.4852814); ring+=slOptRead(t,uv+o1)+slOptRead(t,uv-o1);
        float2 o2=uvPerUm*float2(0.0000000,12.0000000); ring+=slOptRead(t,uv+o2)+slOptRead(t,uv-o2);
        float2 o3=uvPerUm*float2(-8.4852814,8.4852814); ring+=slOptRead(t,uv+o3)+slOptRead(t,uv-o3);
        diffuse+=ring*(1.0/8.0)*float3(0.44,0.54,0.69);
    }
    {
        float3 ring=float3(0.0);
        float2 o0=uvPerUm*float2(43.4666622,11.6468570); ring+=slOptRead(t,uv+o0)+slOptRead(t,uv-o0);
        float2 o1=uvPerUm*float2(22.5000000,38.9711432); ring+=slOptRead(t,uv+o1)+slOptRead(t,uv-o1);
        float2 o2=uvPerUm*float2(-11.6468570,43.4666622); ring+=slOptRead(t,uv+o2)+slOptRead(t,uv-o2);
        float2 o3=uvPerUm*float2(-38.9711432,22.5000000); ring+=slOptRead(t,uv+o3)+slOptRead(t,uv-o3);
        diffuse+=ring*(1.0/8.0)*float3(0.34,0.33,0.23);
    }
    {
        float3 ring=float3(0.0);
        float2 o0=uvPerUm*float2(112.5833025,65.0000000); ring+=slOptRead(t,uv+o0)+slOptRead(t,uv-o0);
        float2 o1=uvPerUm*float2(33.6464759,125.5703574); ring+=slOptRead(t,uv+o1)+slOptRead(t,uv-o1);
        float2 o2=uvPerUm*float2(-65.0000000,112.5833025); ring+=slOptRead(t,uv+o2)+slOptRead(t,uv-o2);
        float2 o3=uvPerUm*float2(-125.5703574,33.6464759); ring+=slOptRead(t,uv+o3)+slOptRead(t,uv-o3);
        diffuse+=ring*(1.0/8.0)*float3(0.22,0.13,0.08);
    }
    return mix(center,diffuse,fraction);
}
// END GENERATED OPTICS

// BEGIN GENERATED RMS48 — regenerate with tools/strategy/grain48.py
constant float4 rms48Wave[32] = {
    float4(0.090318655, 0.061380494, 0.000000000, 1.597614001),
    float4(-0.317704739, 0.218792606, 4.550367999, 1.118329800),
    float4(0.035457677, 0.149905793, 0.429940275, 1.597614001),
    float4(0.410742418, 0.057275493, 0.205087441, 1.118329800),
    float4(-0.054086179, 0.096837440, 3.875809497, 1.597614001),
    float4(0.150547413, 0.182178510, 5.158921137, 1.118329800),
    float4(-0.147861127, 0.048967085, 4.054422360, 1.597614001),
    float4(-0.013527638, 0.264950490, 0.562313166, 1.118329800),
    float4(0.102760982, 0.046115683, 0.965778863, 1.597614001),
    float4(-0.209573449, 0.206558853, 5.264819450, 1.118329800),
    float4(0.062386380, 0.144589811, 0.893064314, 1.597614001),
    float4(-0.323004209, 0.011802831, 0.416884067, 1.118329800),
    float4(-0.037518253, 0.108020453, 3.836278711, 1.597614001),
    float4(0.268201840, 0.228253893, 4.868062939, 1.118329800),
    float4(-0.140092353, 0.075603460, 3.512236750, 1.597614001),
    float4(0.047164285, 0.378214546, 6.051985451, 1.118329800),
    float4(0.112551172, 0.028350035, 6.204123735, 1.597614001),
    float4(-0.237473379, 0.334355136, 3.968651603, 1.118329800),
    float4(0.088505661, 0.134379560, 5.628754361, 1.597614001),
    float4(-0.226554714, 0.048667393, 4.901246702, 1.118329800),
    float4(-0.018673716, 0.116293281, 1.786128627, 1.597614001),
    float4(0.224917001, 0.131791737, 2.566585442, 1.118329800),
    float4(-0.127472638, 0.100980707, 0.959431841, 1.597614001),
    float4(0.085357757, 0.276784291, 3.247853130, 1.118329800),
    float4(0.119192402, 0.008558102, 3.148664002, 1.597614001),
    float4(-0.136426316, 0.287923126, 0.661864457, 1.118329800),
    float4(0.112917677, 0.119403202, 2.070639803, 1.597614001),
    float4(-0.321909562, 0.131072807, 1.091804732, 1.118329800),
    float4(0.001922367, 0.121200250, 4.008544552, 1.597614001),
    float4(0.353061154, 0.130863496, 4.537673955, 1.118329800),
    float4(-0.110213195, 0.124207965, 2.679192941, 1.597614001),
    float4(0.185164460, 0.360750254, 4.716286817, 1.118329800)
};
float rms48Sinc(float x) { return abs(x) < 0.0001 ? 1.0 : sin(x) / x; }
// Analytic integral of each plane wave over the *output pixel* in film µm.
float rms48Field(float2 center, float2 footprint) {
    float sum = 0.0;
    for (int i = 0; i < 32; ++i) {
        float4 w = rms48Wave[i];
        float2 halfWidth = 0.5 * w.xy * footprint;
        sum += w.w * sin(dot(w.xy, center) + w.z) * rms48Sinc(halfWidth.x) * rms48Sinc(halfWidth.y);
    }
    return sum;
}
float rms48Residual(float normD, float reference, float amplitude, float2 center, float2 footprint) {
    float d = clamp(normD, 0.0, 1.0);
    // The datasheet constrains one density only. The bounded envelope is modeled.
    float envelope = sqrt(max(d*(1.0-d), 0.0) / max(reference*(1.0-reference), 0.000001));
    return amplitude * envelope * rms48Field(center, footprint);
}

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
float rms48SeededField(float2 center, float2 footprint, constant float4 *phases) {
    float sum = 0.0;
    for (int i = 0; i < 32; ++i) {
        float4 w = rms48Wave[i];
        float2 halfWidth = 0.5 * w.xy * footprint;
        float phase = phases[i/4][i%4];
        sum += w.w * rms48SinV1(dot(w.xy, center) + phase) * rms48SincV1(halfWidth.x) * rms48SincV1(halfWidth.y);
    }
    return sum;
}
float rms48SeededResidual(float normD, float reference, float amplitude, float2 center, float2 footprint, constant float4 *phases) {
    float d = clamp(normD, 0.0, 1.0);
    float envelope = sqrt(max(d*(1.0-d), 0.0) / max(reference*(1.0-reference), 0.000001));
    return amplitude * envelope * rms48SeededField(center, footprint, phases);
}
// END GENERATED RMS48

// BEGIN GENERATED D76 — tools/strategy/d76.py; Kodak F-4016 page 8, D-76 only.
constant float3 slD76Table[38] = {
    float3(0.20854, 0.21339, 0.22349),
    float3(0.20876, 0.21432, 0.22532),
    float3(0.20911, 0.21526, 0.22762),
    float3(0.20992, 0.21678, 0.23026),
    float3(0.21132, 0.21923, 0.23429),
    float3(0.21354, 0.22354, 0.24100),
    float3(0.21743, 0.23103, 0.25183),
    float3(0.22399, 0.24305, 0.26842),
    float3(0.23557, 0.26161, 0.29280),
    float3(0.25350, 0.28843, 0.32767),
    float3(0.27911, 0.32502, 0.37657),
    float3(0.31267, 0.37225, 0.44132),
    float3(0.35357, 0.43040, 0.51809),
    float3(0.40101, 0.49791, 0.60437),
    float3(0.45474, 0.57195, 0.69827),
    float3(0.51230, 0.64946, 0.79752),
    float3(0.57041, 0.72808, 0.89943),
    float3(0.62702, 0.80605, 1.00090),
    float3(0.68326, 0.88261, 1.09837),
    float3(0.73974, 0.95791, 1.19555),
    float3(0.79705, 1.03260, 1.29262),
    float3(0.85541, 1.10591, 1.38628),
    float3(0.91380, 1.17667, 1.47659),
    float3(0.97122, 1.24422, 1.56364),
    float3(1.02650, 1.30967, 1.64758),
    float3(1.08001, 1.37347, 1.72864),
    float3(1.13360, 1.43674, 1.80704),
    float3(1.18709, 1.49991, 1.88405),
    float3(1.23928, 1.56475, 1.96056),
    float3(1.29074, 1.63074, 2.03368),
    float3(1.34494, 1.69599, 2.10456),
    float3(1.40154, 1.75994, 2.17425),
    float3(1.45822, 1.82332, 2.24372),
    float3(1.51465, 1.88666, 2.31394),
    float3(1.57249, 1.95046, 2.38592),
    float3(1.63216, 2.01403, 2.46079),
    float3(1.69281, 2.07641, 2.53907),
    float3(1.75413, 2.13809, 2.61806)
};
float slD76Density(float logH, float minutes) {
    float u = (clamp(logH, -3.1, 0.6) - (-3.1)) / 0.1;
    int i = clamp(int(u), 0, 36);
    float3 d = mix(slD76Table[i], slD76Table[i+1], clamp(u-float(i),0.0,1.0));
    float t = clamp(minutes, 6.0, 10.0);
    return t <= 7.5 ? mix(d.x,d.y,(t-6.0)/1.5) : mix(d.y,d.z,(t-7.5)/2.5);
}
float slD76DensityFromLinear(float3 rgb, float exposureEv, float minutes) {
    float y = dot(max(rgb,float3(0.0)),float3(0.2126,0.7152,0.0722));
    // Floor is the lowest documented sample, NOT zero density or measured Dmin.
    if (!(y > 0.0)) return slD76Density(-3.1,minutes);
    // 18% relative linear-sRGB neutral maps to total D=1 at 7.5 min; not a phone meter.
    float logH = -1.1436471 + (log2(y / 0.18) + exposureEv) * 0.3010299957;
    return slD76Density(logH,minutes);
}
// END GENERATED D76

// Archive only: write the same modeled absolute visual D directly, not a
// transfer-encoded RGB display value. Metal R32Float stores the first component.
kernel void d76ArchiveDensityKernel(
    texture2d<float,access::sample> source [[texture(0)]],
    texture2d<float,access::write> density [[texture(1)]],
    constant float2& exposureAndTime [[buffer(0)]],
    uint2 gid [[thread_position_in_grid]]
) {
    uint w=density.get_width(),h=density.get_height();
    if (gid.x>=w || gid.y>=h) return;
    constexpr sampler s(mag_filter::linear,min_filter::linear,address::clamp_to_edge);
    float2 uv=(float2(gid)+0.5f)/float2(w,h);
    float D=slD76DensityFromLinear(source.sample(s,uv).rgb,exposureAndTime.x,exposureAndTime.y);
    density.write(float4(D,0,0,1),gid);
}

struct DevelopedState {
    float3 density, dMin, dMax, gamma;
};

// Same negative formation, independent of the subsequent scan/print choice.
static inline DevelopedState developNegative(
    texture2d<float, access::sample> inLinear, const constant EmulsionParams& P,
    const constant float *table, uint2 gid, uint outW, uint outH, constant float4 *rms48V1
) {
    constexpr sampler linSampler(mag_filter::linear, min_filter::linear, address::clamp_to_edge);
    float2 vUv = (float2(gid) + 0.5f) / float2(outW, outH);
    float2 uv = clamp(P.cropRect.xy + vUv * P.cropRect.zw, float2(0.0f), float2(1.0f));
    float2 texel = 1.0f / float2(inLinear.get_width(), inLinear.get_height());
    float expMult = exp2(P.exposureEv);

    // Depth-dependent optical turbidity (3-layer R/G/B lateral scattering)
    float3 c0 = inLinear.sample(linSampler, uv).rgb;
    float3 r1 = 0.25f * (
        inLinear.sample(linSampler, uv + float2( texel.x, 0.0f)).rgb +
        inLinear.sample(linSampler, uv + float2(-texel.x, 0.0f)).rgb +
        inLinear.sample(linSampler, uv + float2(0.0f,  texel.y)).rgb +
        inLinear.sample(linSampler, uv + float2(0.0f, -texel.y)).rgb
    );
    float3 linScattered = float3(
        mix(c0.r, r1.r, 0.36f),
        mix(c0.g, r1.g, 0.24f),
        mix(c0.b, r1.b, 0.10f)
    ) * expMult;

    if (P.conservativeOptics != 0) {
        float2 uvPerUm=slOpticalUvPerUm(P.opticalSourceRaster,P.formatScale);
        linScattered=slOpticalTransfer(inLinear,uv,uvPerUm,P.halationTint,P.halationStrength*P.halationScale)*expMult;
    }

    // Optional Vintage 35mm Lens Simulation (cos^4 vignette + corner softness + lateral CA)
    if (P.vintageLens == 1) {
        float2 centered = (uv - 0.5f) * 2.0f;
        float r2 = dot(centered, centered);
        float r = sqrt(r2);
        float2 caDir = centered * (0.0017f * r2);
        float rCa = inLinear.sample(linSampler, clamp(uv + caDir, float2(0.0f), float2(1.0f))).r * expMult;
        float bCa = inLinear.sample(linSampler, clamp(uv - caDir * 0.85f, float2(0.0f), float2(1.0f))).b * expMult;
        linScattered.r = mix(linScattered.r, rCa, smoothstep(0.18f, 0.95f, r));
        linScattered.b = mix(linScattered.b, bCa, smoothstep(0.18f, 0.95f, r));

        float edgeSoft = smoothstep(0.45f, 1.35f, r) * 0.55f;
        if (edgeSoft > 0.01f) {
            float2 off = texel * (2.2f + 2.0f * edgeSoft);
            float3 softRgb = 0.25f * (
                inLinear.sample(linSampler, clamp(uv + float2( off.x,  off.y), float2(0.0f), float2(1.0f))).rgb +
                inLinear.sample(linSampler, clamp(uv + float2(-off.x,  off.y), float2(0.0f), float2(1.0f))).rgb +
                inLinear.sample(linSampler, clamp(uv + float2( off.x, -off.y), float2(0.0f), float2(1.0f))).rgb +
                inLinear.sample(linSampler, clamp(uv + float2(-off.x, -off.y), float2(0.0f), float2(1.0f))).rgb
            ) * expMult;
            linScattered = mix(linScattered, softRgb, edgeSoft);
        }
        float cosTheta = cos(min(r * 0.52f, 0.95f));
        linScattered *= (cosTheta * cosTheta * cosTheta * cosTheta);
    }

    // 8-tap wide 630nm anti-halation base bounce
    if (P.conservativeOptics == 0 && P.halationStrength * P.halationScale > 0.04f) {
        float2 h1 = texel * 10.0f;
        float2 h2 = texel * 24.0f;
        float3 hSum =
            inLinear.sample(linSampler, uv + float2( h1.x, 0.0f)).rgb +
            inLinear.sample(linSampler, uv + float2(-h1.x, 0.0f)).rgb +
            inLinear.sample(linSampler, uv + float2(0.0f,  h1.y)).rgb +
            inLinear.sample(linSampler, uv + float2(0.0f, -h1.y)).rgb +
            0.7f * (
                inLinear.sample(linSampler, uv + float2( h2.x,  h2.y)).rgb +
                inLinear.sample(linSampler, uv + float2(-h2.x,  h2.y)).rgb +
                inLinear.sample(linSampler, uv + float2( h2.x, -h2.y)).rgb +
                inLinear.sample(linSampler, uv + float2(-h2.x, -h2.y)).rgb
            );
        float3 hAvg = (hSum / 6.8f) * expMult;
        float hLum = dot(hAvg, float3(0.2126f, 0.7152f, 0.0722f));
        float ex = max(hLum - P.halationThreshold, 0.0f);
        float weight = ex / (ex + 0.45f);
        linScattered += hAvg * weight * P.halationTint * P.halationStrength * P.halationScale * 0.90f;
    }

    // Developer tank chemistry (push/pull alters gamma, Dmin, Dmax, clumping — never exposure)
    float scale = max(1.0f + 0.20f * P.chemicalPush, 0.55f);
    float3 effGamma = P.gamma * scale;
    float fog = 0.025f * max(P.chemicalPush, 0.0f);
    float peak = 0.12f * P.chemicalPush;
    float3 effDMin = P.dMin + fog;
    float3 effDMax = P.dMax + peak;
    float effClumping = clamp(P.crystalClumping + 0.11f * P.chemicalPush, 0.05f, 0.95f);
    float sigmaR = 0.18f + 0.22f * effClumping;

    float3 specLin = P.isMono ? linScattered : mix(linScattered, spectralEmulsionExposure(linScattered), 0.50f);
    float3 H = max(float3(dot(tripleAt(table, 1), specLin), dot(tripleAt(table, 4), specLin),
                          dot(tripleAt(table, 7), specLin)), float3(0.0f));
    float3 normD = develop(H, effGamma, P, table, scale);
    if (P.isMono) {
        normD = normD.rrr;
    } else {
        H = interlayerInhibitedExposure(H, normD, P.dirStrength, P.isReversal);
        normD = develop(H, effGamma, P, table, scale);
    }

    float3 developedD = normD;
    if (P.rms48 > 0.0f && P.grainScale > 0.02f && table[0] != 0.0f) {
        float lo=table[11], span=table[14]-lo;
        float ref=P.isReversal ? 1.0f-(1.0f-lo)/span : 1.0f/span;
        if (span>0.0f && ref>=0.001f && ref<=0.999f) {
            float2 frame=P.rms48FrameUm;
            float2 footprint=frame*P.cropRect.zw/float2(outW,outH);
            float delta = rms48V1
                ? rms48SeededResidual(normD.g,ref,P.rms48*P.grainScale/span,uv*frame,footprint,rms48V1)
                : rms48Residual(normD.g,ref,P.rms48*P.grainScale/span,uv*frame,footprint);
            developedD=saturate(normD+delta);
        }
    } else if (P.grainScale > 0.02f) {
        float shortSide = float(min(inLinear.get_width(), inLinear.get_height()));
        float2 aspect = float2(inLinear.get_width(), inLinear.get_height()) / max(shortSide, 1.0f);
        float cells = 2800.0f * max(P.formatScale, 0.25f) / max(P.crystalRadius, 0.05f);
        float2 pos = uv * aspect * cells;
        int samples = clamp(P.mcSamples, 1, 16);
        float3 gSum = float3(0.0f);
        for (int s = 0; s < samples; s++) {
            float2 jitter = float2(hashUnit(gid, uint(s * 17 + 1)), hashUnit(gid, uint(s * 31 + 7))) - 0.5f;
            float2 jp = pos + jitter * P.cropRect.zw * (cells / shortSide);
            if (P.isMono == 1) {
                float g = sampleGrainCount(jp, normD.r, sigmaR, 0x9E3779B9u);
                gSum += float3(g);
            } else {
                gSum.r += sampleGrainCount(jp, normD.r, sigmaR, 0x13579BDFu);
                gSum.g += sampleGrainCount(jp, normD.g, sigmaR, 0x2468ACE0u);
                gSum.b += sampleGrainCount(jp, normD.b, sigmaR, 0x7F4A7C15u);
            }
        }
        float meanArea = M_PI_F * sigmaR * sigmaR * (1.0f + 0.35f * 0.35f / 3.0f);
        float3 expected = meanArea * saturate(0.30f * max(normD * 2.8f, float3(0.05f)));
        float2 footprint = P.cropRect.zw * (cells / shortSide);
        float filterGain = rsqrt(1.0f + footprint.x * footprint.y / (0.25f * float(samples)));
        float3 fluct = filterGain * (gSum / float(samples) - expected);
        float amp = clamp(P.grainStrength * 0.34f * min(P.grainScale, 2.0f), 0.0f, 0.22f);
        if (P.isMono == 1) {
            developedD = clamp(normD + amp * fluct, float3(0.0f), float3(1.0f));
        } else {
            float lumaF = dot(fluct, float3(0.2126f, 0.7152f, 0.0722f));
            float3 chromaF = fluct - float3(lumaF);
            float meanD = (normD.r + normD.g + normD.b) * 0.333333f;
            float chromaKeep = mix(0.22f, 0.38f, smoothstep(0.08f, 0.45f, meanD));
            developedD = clamp(normD + amp * (float3(lumaF) + chromaF * chromaKeep), float3(0.0f), float3(1.0f));
        }
    }

    return {developedD,effDMin,effDMax,effGamma};
}

static inline void emulsionOutput(
    texture2d<float, access::sample> inLinear,
    texture2d<float, access::write> outSrgb,
    constant EmulsionParams& P,
    constant float *table,
    uint2 gid, constant float4 *rms48V1
) {
    uint outW = outSrgb.get_width();
    uint outH = outSrgb.get_height();
    if (gid.x >= outW || gid.y >= outH) return;

    if (P.d76Minutes > 0.0f) {
        constexpr sampler linSampler(mag_filter::linear, min_filter::linear, address::clamp_to_edge);
        float2 vUv = (float2(gid) + 0.5f) / float2(outW, outH);
        float2 uv = clamp(P.cropRect.xy + vUv * P.cropRect.zw, float2(0), float2(1));
        float d = slD76DensityFromLinear(inLinear.sample(linSampler,uv).rgb,P.exposureEv,P.d76Minutes);
        outSrgb.write(float4(linearToSrgb(float3(pow(10.0f,-d))),1.0f),gid);
        return;
    }
    DevelopedState negative=developNegative(inLinear,P,table,gid,outW,outH,rms48V1);
    float3 developedD=negative.density, effDMin=negative.dMin, effDMax=negative.dMax, effGamma=negative.gamma;
    float fog = 0.025f * max(P.chemicalPush, 0.0f);
    float peak = 0.12f * P.chemicalPush;
    float3 outCol;
    if (P.viewAsNegative == 1) {
        float3 lo = table[0] ? tripleAt(table, 10) + fog : effDMin;
        float3 hi = table[0] ? tripleAt(table, 13) + peak : effDMax;
        float3 filmD = mix(lo, hi, P.isReversal ? 1.0f - developedD : developedD);
        if (P.isMono) filmD = filmD.rrr;
        outCol = linearToSrgb(pow(float3(10.0f), -filmD));
    } else {
        float3 dWhite = hdNormalizedDensity(float3(1.0f), effGamma, P.toeSoftness, P.shoulderSoftness);
        if (table[0] && !P.isReversal) {
            developedD = saturate(developedD / max(tripleAt(table, 16), float3(1e-4f)));
            dWhite = float3(1.0f);
        }
        float ge = 0.85f * max(P.paperGamma * P.printContrast, 0.45f);
        float3 printD = P.isMono ? developedD : dyeUnmixDensity(developedD);
        float crush = clamp(P.blackCrush, 0.0f, 0.6f) * (P.isReversal ? 0.35f : 1.0f);
        float lift = clamp(P.shadowLift + (P.isReversal ? 0.022f : 0.0f), 0.0f, 0.25f);
        float3 p = densityToPrint(printD, dWhite, effDMin, effDMax, ge, crush, P.shoulderRoll, lift, P.isReversal);
        if (P.isMono) p = p.rrr;
        float luma = dot(p, float3(0.2126f, 0.7152f, 0.0722f));
        p *= P.paperWhite;
        float shadowMask = (1.0f - luma) * (1.0f - luma) * smoothstep(0.0f, 0.12f, luma);
        p += P.shadowSplit * shadowMask;
        p += P.midWarmth * 4.0f * luma * (1.0f - luma);
        if (P.isMono == 0) {
            float newL = dot(p, float3(0.2126f, 0.7152f, 0.0722f));
            p = mix(float3(newL), p, P.dyeSaturation * P.scannerSat);
        }
        outCol = linearToSrgb(p);
    }

    outSrgb.write(float4(clamp(outCol, float3(0.0f), float3(1.0f)), 1.0f), gid);
}

kernel void emulsionKernel(
    texture2d<float, access::sample> inLinear [[texture(0)]],
    texture2d<float, access::write> outSrgb [[texture(1)]],
    constant EmulsionParams& P [[buffer(0)]],
    constant float *table [[buffer(1)]],
    uint2 gid [[thread_position_in_grid]]
) {
    emulsionOutput(inLinear,outSrgb,P,table,gid,nullptr);
}

// V1 phase data is bound only by the deliberately seeded entry point.
// The historical emulsion and unchanged paper paths keep their exact ABI.
kernel void emulsionRms48V1Kernel(
    texture2d<float, access::sample> inLinear [[texture(0)]],
    texture2d<float, access::write> outSrgb [[texture(1)]],
    constant EmulsionParams& P [[buffer(0)]],
    constant float *table [[buffer(1)]],
    constant float4 *phases [[buffer(2)]],
    uint2 gid [[thread_position_in_grid]]
) {
    emulsionOutput(inLinear,outSrgb,P,table,gid,phases);
}

// Stock-matched pre-sRGB paper stage, separate from the existing output 3D LUT.
struct EnduraPaperParams {
    float3 c1Lo, c1Hi, c2Lo, c2Hi;
    float3 densityScale, printerBias, floor, midLogH;
};
static_assert(sizeof(EnduraPaperParams)==128, "Endura Paper parameter stride");
static_assert(__builtin_offsetof(EnduraPaperParams, densityScale)==64, "Endura Paper domain ABI");
static_assert(__builtin_offsetof(EnduraPaperParams, midLogH)==112, "Endura Paper timing ABI");

static inline float3 enduraTrilinear(texture3d<float, access::read> tex, float3 rgb, float3 lo, float3 hi) {
    // Transfer in physically ordered RGB but index the raw SLL1 B-fastest storage.
    float n=float(tex.get_width()-1);
    float3 cell=saturate((rgb-lo)/(hi-lo)).bgr*n;
    uint3 a=uint3(floor(cell)),b=min(a+1,uint3(uint(n)));
    float3 t=cell-float3(a);
    float3 u0=mix(tex.read(a).rgb,tex.read(uint3(b.x,a.y,a.z)).rgb,t.x);
    float3 u1=mix(tex.read(uint3(a.x,b.y,a.z)).rgb,tex.read(uint3(b.x,b.y,a.z)).rgb,t.x);
    float3 v0=mix(tex.read(uint3(a.x,a.y,b.z)).rgb,tex.read(uint3(b.x,a.y,b.z)).rgb,t.x);
    float3 v1=mix(tex.read(uint3(a.x,b.y,b.z)).rgb,tex.read(b).rgb,t.x);
    return mix(mix(u0,u1,t.y),mix(v0,v1,t.y),t.z);
}

struct EnduraPaperStages {float3 netD,rawLogH,paperLogH,rawReflection,linearReflection;};
static inline EnduraPaperStages enduraPaper(
    float3 normalizedDensity, float contrast,
    texture3d<float, access::read> c1, texture3d<float, access::read> c2,
    const constant EnduraPaperParams& p
) {
    float3 net = saturate(normalizedDensity)*p.densityScale;
    float3 raw = enduraTrilinear(c1,net,p.c1Lo,p.c1Hi);
    float3 logH = p.midLogH+contrast*(raw+p.printerBias-p.midLogH);
    float3 reflected = max(enduraTrilinear(c2,logH,p.c2Lo,p.c2Hi),0.0f);
    float3 linear = saturate((reflected-p.floor)/max(float3(1)-p.floor,float3(0.1f)));
    return {net,raw,logH,reflected,linear};
}

kernel void emulsionEnduraPaperKernel(
    texture2d<float, access::sample> inLinear [[texture(0)]],
    texture2d<float, access::write> outSrgb [[texture(1)]],
    texture3d<float, access::read> c1 [[texture(2)]],
    texture3d<float, access::read> c2 [[texture(3)]],
    constant EmulsionParams& p [[buffer(0)]], constant float *table [[buffer(1)]],
    constant EnduraPaperParams& paper [[buffer(2)]], uint2 gid [[thread_position_in_grid]]
) {
    uint outW=outSrgb.get_width(),outH=outSrgb.get_height();
    if (gid.x>=outW || gid.y>=outH) return;
    DevelopedState negative=developNegative(inLinear,p,table,gid,outW,outH,nullptr);
    EnduraPaperStages print=enduraPaper(negative.density,p.printContrast,c1,c2,paper);
    // No analytic scanner response/white/print envelope is applied after C2.
    outSrgb.write(float4(saturate(linearToSrgb(print.linearReflection)),1.0f),gid);
}

// Non-image runtime target qualification. The production emulsion and LUT
// arithmetic are unchanged; these two tiny dispatches verify write/read precision.
kernel void colorMasterProbeWrite(texture2d<float,access::write> out [[texture(0)]],uint i [[thread_position_in_grid]]) {
    float2 code=float2((i*487u+19u)%65536u,(i*137u+431u)%65536u)/65535.0f;
    out.write(float4(code,1.0f-code.x,1.0f),uint2(i,0));
}
kernel void colorMasterProbeCopy(texture2d<float,access::read> source [[texture(0)]],
                                 texture2d<float,access::write> out [[texture(1)]],uint i [[thread_position_in_grid]]) {
    out.write(source.read(uint2(i,0)),uint2(i,0));
}

// Exact 6-tetrahedron tetrahedral interpolation on Metal texture3d (post-sRGB Output 3D LUT)
static inline float3 sampleTetrahedral3D(texture3d<float, access::read> lut, float3 rgb, int size) {
    float n1 = float(size - 1);
    float3 p = clamp(rgb, float3(0.0f), float3(1.0f)) * n1;
    uint3 c0 = clamp(uint3(floor(p)), uint3(0), uint3(size - 1));
    uint3 c1 = min(c0 + uint3(1), uint3(size - 1));
    float3 f = p - float3(c0);

    float3 v000 = lut.read(c0).rgb;
    float3 v111 = lut.read(c1).rgb;
    float3 vA, vB;
    float w0, wA, wB, w1;

    if (f.r >= f.g) {
        if (f.g >= f.b) {
            vA = lut.read(uint3(c1.r, c0.g, c0.b)).rgb;
            vB = lut.read(uint3(c1.r, c1.g, c0.b)).rgb;
            w0 = 1.0f - f.r; wA = f.r - f.g; wB = f.g - f.b; w1 = f.b;
        } else if (f.r >= f.b) {
            vA = lut.read(uint3(c1.r, c0.g, c0.b)).rgb;
            vB = lut.read(uint3(c1.r, c0.g, c1.b)).rgb;
            w0 = 1.0f - f.r; wA = f.r - f.b; wB = f.b - f.g; w1 = f.g;
        } else {
            vA = lut.read(uint3(c0.r, c0.g, c1.b)).rgb;
            vB = lut.read(uint3(c1.r, c0.g, c1.b)).rgb;
            w0 = 1.0f - f.b; wA = f.b - f.r; wB = f.r - f.g; w1 = f.g;
        }
    } else {
        if (f.b > f.g) {
            vA = lut.read(uint3(c0.r, c0.g, c1.b)).rgb;
            vB = lut.read(uint3(c0.r, c1.g, c1.b)).rgb;
            w0 = 1.0f - f.b; wA = f.b - f.g; wB = f.g - f.r; w1 = f.r;
        } else if (f.b > f.r) {
            vA = lut.read(uint3(c0.r, c1.g, c0.b)).rgb;
            vB = lut.read(uint3(c0.r, c1.g, c1.b)).rgb;
            w0 = 1.0f - f.g; wA = f.g - f.b; wB = f.b - f.r; w1 = f.r;
        } else {
            vA = lut.read(uint3(c0.r, c1.g, c0.b)).rgb;
            vB = lut.read(uint3(c1.r, c1.g, c0.b)).rgb;
            w0 = 1.0f - f.g; wA = f.g - f.r; wB = f.r - f.b; w1 = f.b;
        }
    }
    return w0 * v000 + wA * vA + wB * vB + w1 * v111;
}

kernel void outputLut3dKernel(
    texture2d<float, access::read> inSrgb [[texture(0)]],
    texture3d<float, access::read> lut3d [[texture(1)]],
    texture2d<float, access::write> outSrgb [[texture(2)]],
    constant Lut3DParams& P [[buffer(0)]],
    uint2 gid [[thread_position_in_grid]]
) {
    if (gid.x >= outSrgb.get_width() || gid.y >= outSrgb.get_height()) return;
    float3 src = inSrgb.read(gid).rgb;
    float3 outCol = src;
    if (P.strength > 0.0001f && P.lutSize >= 2) {
        float3 mapped = sampleTetrahedral3D(lut3d, src, P.lutSize);
        outCol = mix(src, mapped, P.strength);
    }
    if (P.hasGrainMat == 1 && P.grainAmt > 0.001f) {
        float3 n = float3(
            hashUnit(gid, 11u) + hashUnit(gid, 23u) - 1.0f,
            hashUnit(gid, 37u) + hashUnit(gid, 53u) - 1.0f,
            hashUnit(gid, 71u) + hashUnit(gid, 89u) - 1.0f
        );
        float3 delta = float3(dot(P.grainRow0, n), dot(P.grainRow1, n), dot(P.grainRow2, n)) * P.grainAmt;
        outCol = clamp(outCol + delta, float3(0.0f), float3(1.0f));
    }
    outSrgb.write(float4(clamp(outCol, float3(0.0f), float3(1.0f)), 1.0f), gid);
}
