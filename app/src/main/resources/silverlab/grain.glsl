const int GRAIN_K_MAX = 7;          // max grains sampled per lattice cell (inverse-CDF truncation)
const float GRAIN_K_MAX_F = 7.0;
const float GRAIN_MU_MAX = 5.0;     // Poisson mean clamp per cell (keeps the sampler bounded)
const float MONO_R0 = 0.28;         // mean crystal radius in cell units
const float MONO_STRATA_AREA = 0.78;
const float DYE_R0 = 0.31;          // mean dye-cloud radius in cell units
const float DYE_KAPPA = 0.65;       // dye-cloud peak optical density
const float DYE_EIN_KAPPA = 0.5578; // integral_0^1 (1 - exp(-kappa s)) / s ds


// ============================================================================
// Exact 32-bit Integer PCG Spatial PRNG (artifact-free at any zoom / resolution)
// ============================================================================
uint pcgHash(uint v) {
    uint state = v * 747796405u + 2891336453u;
    uint word = ((state >> ((state >> 28u) + 4u)) ^ state) * 277803737u;
    return (word >> 22u) ^ word;
}

uint cellSeed(ivec2 cell, uint stratumSalt) {
    uint ux = uint(cell.x + 65536);
    uint uy = uint(cell.y + 65536);
    return pcgHash(ux ^ (pcgHash(uy) + 0x9E3779B9u + (stratumSalt << 6u)));
}

float uintToUnitFloat(uint h) {
    return float(h & 0x00FFFFFFu) * (1.0 / 16777216.0);
}

// Keep log/exp implementation differences away from discrete Poisson thresholds.
// Apply the same 1/8192-grain resolution to the expectation and the sampler.
float stableMean(float mu) { return roundEven(mu * 8192.0) * (1.0 / 8192.0); }

/**
 * Exact inverse-CDF Poisson(mu) variate, truncated at K_MAX = 7 grains per cell and stratum.
 */
int samplePoisson(float rawMu, uint uRand) {
    float mu = stableMean(rawMu);
    if (mu <= 1e-4) return 0;
    float u = uintToUnitFloat(uRand);
    float p = exp(-mu);
    float cdf = p;
    if (u <= cdf) return 0;
    for (int k = 1; k <= 6; k++) {
        p *= mu / float(k);
        cdf += p;
        if (u <= cdf) return k;
    }
    return GRAIN_K_MAX;
}

/** Exact expectation of samplePoisson(mu): E[min(Poisson(mu), 7)]. */
float expectedGrainCount(float rawMu) {
    float mu = stableMean(rawMu);
    float p = exp(-mu);
    float cdf = p;
    float ek = 0.0;
    for (int k = 1; k <= 6; k++) {
        p *= mu / float(k);
        cdf += p;
        ek += float(k) * p;
    }
    ek += GRAIN_K_MAX_F * max(1.0 - cdf, 0.0);
    return ek;
}

float monoTauPerDensity(float normD, float sigmaR, float clumping) {
    float u = clamp(normD * 0.988, 0.0, 0.988);
    float tauTotal = -log(1.0 - u);
    float wFast = clamp(0.28 + 0.30 * clumping, 0.15, 0.60);
    float wSlow = clamp(0.38 - 0.22 * clumping, 0.12, 0.50);
    float wMed = 1.0 - wFast - wSlow;
    float A = 3.14159265 * MONO_R0 * MONO_R0 * exp(sigmaR * sigmaR) * MONO_STRATA_AREA;
    float mu0 = clamp(wFast * tauTotal / A, 0.0, GRAIN_MU_MAX);
    float mu1 = clamp(wMed * tauTotal / A, 0.0, GRAIN_MU_MAX);
    float mu2 = clamp(wSlow * tauTotal / A, 0.0, GRAIN_MU_MAX);
    return (expectedGrainCount(mu0) + expectedGrainCount(mu1) + expectedGrainCount(mu2)) * A;
}

/**
 * Expected developed density of traceSilverHalideBooleanRay() and a variance-restoring gain
 * (compensates the variance lost where mu hits GRAIN_MU_MAX, mean stays exact).
 */
float expectedMonoGrainD(float normD, float sigmaR, float clumping, out float gain) {
    float u = clamp(normD * 0.988, 0.0, 0.988);
    float tauTotal = -log(1.0 - u);
    float tauTraced = monoTauPerDensity(normD, sigmaR, clumping);
    float c = 0.983 - 0.47 * sigmaR; // calibrated against the Boolean trace (see unit tests / audit)
    gain = sqrt(clamp(tauTotal / max(tauTraced, 1e-4), 1.0, 2.6));
    return 1.0 - exp(-c * tauTraced);
}

float dyeAreaPerGrain(float sigmaR) {
    return 3.14159265 * DYE_R0 * DYE_R0 * exp(sigmaR * sigmaR) * DYE_EIN_KAPPA;
}

/**
 * Expected developed dye density of traceColorDyeCloudRay() per channel, plus variance gain.
 */
vec3 expectedColorGrainD(vec3 normD, float sigmaR, float clumping, out vec3 gain) {
    vec3 u = clamp(normD * 0.988, vec3(0.0), vec3(0.988));
    vec3 tauTotal = -log(vec3(1.0) - u);
    float wFast = clamp(0.36 + 0.28 * clumping, 0.20, 0.68);
    float A = dyeAreaPerGrain(sigmaR);
    vec3 muF = clamp((tauTotal * wFast) / A, vec3(0.0), vec3(GRAIN_MU_MAX));
    vec3 muS = clamp((tauTotal * (1.0 - wFast)) / A, vec3(0.0), vec3(GRAIN_MU_MAX));
    vec3 eK = vec3(expectedGrainCount(muF.r), expectedGrainCount(muF.g), expectedGrainCount(muF.b))
            + vec3(expectedGrainCount(muS.r), expectedGrainCount(muS.g), expectedGrainCount(muS.b));
    vec3 tauTraced = eK * A;
    float c = 1.072 - 0.56 * sigmaR; // calibrated against the Boolean trace
    gain = sqrt(clamp(tauTotal / max(tauTraced, vec3(1e-4)), vec3(1.0), vec3(2.6)));
    return 1.0 - exp(-c * tauTraced);
}

// Keep ray positions in 1/16384 cell units until the lattice index is known.
// The split product avoids overflow at large gates and avoids subtracting two
// large FP32 film coordinates when computing a sub-micron cloud distance.
ivec2 layerPosition(ivec2 point, int hundredths) {
    return (point / 100) * hundredths + ((point % 100) * hundredths + 50) / 100;
}

/**
 * Monte-Carlo ray through a 3D multi-strata Boolean Poisson silver-halide emulsion (B&W).
 * Returns ray transmittance T in [0, 1] across 3 stacked depth strata (fast / medium / slow).
 */
float traceSilverHalideBooleanRay(ivec2 basePos, float normD, float sigmaR, float clumping) {
    float u = clamp(normD * 0.988, 0.0, 0.988);
    if (u <= 1e-4) return 1.0;

    float tauTotal = -log(1.0 - u);
    float wFast = clamp(0.28 + 0.30 * clumping, 0.15, 0.60);
    float wSlow = clamp(0.38 - 0.22 * clumping, 0.12, 0.50);
    float wMed  = 1.0 - wFast - wSlow;
    vec3 stratumTau = vec3(wFast, wMed, wSlow) * tauTotal;


    float meanCrystalArea = 3.14159265 * MONO_R0 * MONO_R0 * exp(sigmaR * sigmaR) * MONO_STRATA_AREA;
    float rayTrans = 1.0;

    for (int z = 0; z < 3; z++) {
        float tauZ = (z == 0) ? stratumTau.x : ((z == 1) ? stratumTau.y : stratumTau.z);
        float mu = clamp(tauZ / meanCrystalArea, 0.0, GRAIN_MU_MAX);
        if (mu <= 1e-4) continue;

        int freq = (z == 0) ? 72 : ((z == 1) ? 112 : 168);
        ivec2 at = layerPosition(basePos, freq);
        ivec2 baseCell = at >> 14;
        vec2 p = vec2(at & 16383) / 16384.0;
        uint zSalt = uint(z * 31 + 7);

        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                ivec2 c = baseCell + ivec2(dx, dy);
                uint rng = cellSeed(c, zSalt);
                int kGrains = samplePoisson(mu, rng);

                for (int g = 0; g < GRAIN_K_MAX; g++) {
                    if (g >= kGrains) break;
                    rng = pcgHash(rng + 0x9E3779B9u);
                    float cx = float(dx) + uintToUnitFloat(rng);
                    rng = pcgHash(rng);
                    float cy = float(dy) + uintToUnitFloat(rng);

                    rng = pcgHash(rng);
                    float u1 = uintToUnitFloat(rng);
                    float u2 = uintToUnitFloat(pcgHash(rng ^ 0xA5A5A5A5u));
                    float zNorm = (u1 + u2 - 1.0) * 1.732;
                    float radius = MONO_R0 * exp(sigmaR * zNorm - 0.5 * sigmaR * sigmaR);
                    float r2 = radius * radius;

                    vec2 diff = p - vec2(cx, cy);
                    float distSq = dot(diff, diff);
                    if (distSq < r2 * 1.35) {
                        // Soft-edged occlusion: 1.0 at the core, 0.0 at 1.16 R (smoothstep with edge1 < edge0
                        // is implemented explicitly as 1 - smoothstep so behaviour is defined on every GPU).
                        float occ = 1.0 - smoothstep(r2 * 0.30, r2 * 1.35, distSq);
                        rayTrans *= (1.0 - 0.88 * occ);
                        if (rayTrans < 0.02) return 0.0;
                    }
                }
            }
        }
    }
    return rayTrans;
}

/**
 * Optical depth accumulated along one ray by the dye clouds of ONE colour channel in ONE sub-layer.
 * Each channel has its own cell salt, i.e. independent cloud positions (genuine chroma grain, B-13).
 */
float dyeChannelDepth(ivec2 basePos, int freq, float mu, float sigmaR, uint salt) {
    if (mu <= 1e-4) return 0.0;
    ivec2 at = layerPosition(basePos, freq);
    ivec2 baseCell = at >> 14;
    vec2 p = vec2(at & 16383) / 16384.0;
    float depth = 0.0;
    for (int dy = -1; dy <= 1; dy++) {
        for (int dx = -1; dx <= 1; dx++) {
            ivec2 c = baseCell + ivec2(dx, dy);
            uint rng = cellSeed(c, salt);
            int kGrains = samplePoisson(mu, rng);
            for (int g = 0; g < GRAIN_K_MAX; g++) {
                if (g >= kGrains) break;
                rng = pcgHash(rng + 0x9E3779B9u);
                float cx = float(dx) + uintToUnitFloat(rng);
                rng = pcgHash(rng);
                float cy = float(dy) + uintToUnitFloat(rng);
                rng = pcgHash(rng);
                float u1 = uintToUnitFloat(rng);
                float u2 = uintToUnitFloat(pcgHash(rng ^ 0x5A5A5A5Au));
                float zNorm = (u1 + u2 - 1.0) * 1.732;
                float radius = DYE_R0 * exp(sigmaR * zNorm - 0.5 * sigmaR * sigmaR);
                float invR2 = 1.0 / max(radius * radius, 0.005);
                vec2 diff = p - vec2(cx, cy);
                float distSq = dot(diff, diff);
                if (distSq < radius * radius * 5.0) {
                    depth += DYE_KAPPA * exp(-distSq * invR2);
                }
            }
        }
    }
    return depth;
}

/**
 * Monte-Carlo ray through the C-41 / ECN-2 / E-6 colour emulsion volume.
 * Two dye sub-layers per channel (fast upper + slow lower); R, G and B clouds are statistically
 * independent. Cloud positions are drawn from independent hashes per channel and sub-layer.
 */
vec3 traceColorDyeCloudRay(ivec2 basePos, vec3 normD, float sigmaR, float clumping) {
    vec3 u = clamp(normD * 0.988, vec3(0.0), vec3(0.988));
    vec3 tauTotal = -log(vec3(1.0) - u);
    float wFast = clamp(0.36 + 0.28 * clumping, 0.20, 0.68);
    float A = dyeAreaPerGrain(sigmaR);
    vec3 muFast = clamp((tauTotal * wFast) / A, vec3(0.0), vec3(GRAIN_MU_MAX));
    vec3 muSlow = clamp((tauTotal * (1.0 - wFast)) / A, vec3(0.0), vec3(GRAIN_MU_MAX));

    vec3 depth = vec3(0.0);
    // Fast upper sub-layer: freq 0.78, salts 19 / 230 / 441 for R / G / B
    depth.r += dyeChannelDepth(basePos, 78, muFast.r, sigmaR, 19u);
    depth.g += dyeChannelDepth(basePos, 78, muFast.g, sigmaR, 230u);
    depth.b += dyeChannelDepth(basePos, 78, muFast.b, sigmaR, 441u);
    // Slow lower sub-layer: freq 1.46, salts 72 / 283 / 494 for R / G / B
    depth.r += dyeChannelDepth(basePos, 146, muSlow.r, sigmaR, 72u);
    depth.g += dyeChannelDepth(basePos, 146, muSlow.g, sigmaR, 283u);
    depth.b += dyeChannelDepth(basePos, 146, muSlow.b, sigmaR, 494u);

    return exp(-depth);
}

// Derived from Pontus Fyhr, grainifier HP5 Plus EI 1600 single pass, CC BY 4.0.
// Scanner density D=-log10(T), 6.35 um pitch. See credits/HP5_SCAN.txt.
// Common-channel sigma excludes uncorrelated scanner noise. Clamp outside
// reliable bins. The short separable kernel approximates the measured axial autocorrelations.
const float HP5_SIGMA[22] = float[22](
    0.0672401, 0.0756912, 0.0817532, 0.0908985, 0.0980624, 0.1022254, 0.1044858, 0.1078025, 0.1118450, 0.1177487, 0.1181934, 0.1183340, 0.1194484, 0.1239853, 0.1262825, 0.1272896, 0.1317873, 0.1279851, 0.1218107, 0.1243955, 0.1278555, 0.1194118);
const vec4 HP5_TAPS[22] = vec4[22](
    vec4(0.3593643, -0.0327065, 0.2166050, 0.0322625),
    vec4(0.3381379, -0.0617968, 0.2106822, 0.0263148),
    vec4(0.3386587, -0.0550045, 0.1885082, 0.0185352),
    vec4(0.3421136, -0.0480774, 0.1799552, 0.0173465),
    vec4(0.3426242, -0.0437406, 0.1676472, 0.0141903),
    vec4(0.3440542, -0.0411843, 0.1625530, 0.0117012),
    vec4(0.3474270, -0.0369520, 0.1581715, 0.0104532),
    vec4(0.3507482, -0.0333527, 0.1580153, 0.0105944),
    vec4(0.3527106, -0.0310641, 0.1530726, 0.0077143),
    vec4(0.3502588, -0.0317437, 0.1430679, 0.0071366),
    vec4(0.3581955, -0.0244420, 0.1513843, 0.0099776),
    vec4(0.3645154, -0.0185953, 0.1634891, 0.0146458),
    vec4(0.3697503, -0.0128905, 0.1682423, 0.0168387),
    vec4(0.3700858, -0.0126045, 0.1625133, 0.0137775),
    vec4(0.3688244, -0.0146533, 0.1612903, 0.0101506),
    vec4(0.3676554, -0.0162329, 0.1585881, 0.0077499),
    vec4(0.3679783, -0.0161626, 0.1533803, 0.0078302),
    vec4(0.3736171, -0.0119498, 0.1612326, 0.0090440),
    vec4(0.3799571, -0.0090915, 0.1765981, 0.0098459),
    vec4(0.3787964, -0.0097359, 0.1689654, 0.0095916),
    vec4(0.3754442, -0.0124813, 0.1553444, 0.0081807),
    vec4(0.3749139, -0.0167413, 0.1558301, 0.0065978));
float hp5Noise(ivec2 cell) {
    uint h = cellSeed(cell, 113u);
    uint k = pcgHash(h);
    return (float((h & 65535u) + (h >> 16u) + (k & 65535u) + (k >> 16u)) - 131070.0)
         * (1.7320508 / 65536.0);
}

// Integrate the scanner raster over the pixel, including fractional edge cells.
// For large reductions use the area-law asymptote to bound mobile GPU cost.
float boxWeight(float x, float a, float b) {
    return max(0.0, min(b, x + 1.0) - max(a, x));
}
float filteredWeight(float x, float a, float b, vec2 taps) {
    return boxWeight(x, a, b) + taps.x * (boxWeight(x-1.0, a, b) + boxWeight(x+1.0, a, b))
         + taps.y * (boxWeight(x-2.0, a, b) + boxWeight(x+2.0, a, b));
}
float hp5Residual(vec2 pos, vec2 pitch, float density) {
    float index = clamp((density - 0.05) * 10.0, 0.0, 21.0);
    int i = int(index);
    float sd = mix(HP5_SIGMA[i], HP5_SIGMA[min(i+1, 21)], fract(index));
    vec2 span = min(pitch, vec2(5.0));
    vec2 lo = pos - 0.5 * span;
    vec2 hi = pos + 0.5 * span;
    ivec2 start = ivec2(floor(lo)) - ivec2(2);
    ivec2 end = ivec2(ceil(hi)) + ivec2(2);
    vec4 taps = mix(HP5_TAPS[i], HP5_TAPS[min(i+1, 21)], fract(index));
    float sum = 0.0;
    for (int y = start.y; y < end.y; ++y) {
        float wy = filteredWeight(float(y), lo.y, hi.y, taps.zw);
        for (int x = start.x; x < end.x; ++x) {
            float wx = filteredWeight(float(x), lo.x, hi.x, taps.xy);
            sum += wx * wy * hp5Noise(ivec2(x,y));
        }
    }
    vec2 norm = vec2(1.0) + 2.0 * (taps.xz * taps.xz + taps.yw * taps.yw);
    return sum * sd / sqrt(norm.x * norm.y * pitch.x * pitch.y * span.x * span.y);
}

// Optional scanner texture, not an intrinsic crystal size. Symmetric FIRs fitted
// to normalized luma spectra of 16 mm 250D and 500T scans (tools/p2/scan_spectrum.py).
// Cumulative half-kernels allow exact box integration at fractional sample boundaries.
const vec2 SCAN_CDF[9] = vec2[9](
    vec2(0.6179368,0.6232989), vec2(1.0965123,1.1034192), vec2(1.3635772,1.3639237),
    vec2(1.4549769,1.4448111), vec2(1.4642721,1.4433914), vec2(1.4505374,1.4196135),
    vec2(1.4431609,1.4041489), vec2(1.4456262,1.4023013), vec2(1.4510533,1.4065893));

float scanIntegral(float x, int stock) {
    float a = min(abs(x), 8.5);
    float h = 0.5 * SCAN_CDF[0][stock];
    if (a <= 0.5) return x * (2.0*h);
    int i = min(int(a - 0.5), 7);
    return sign(x) * (mix(SCAN_CDF[i][stock], SCAN_CDF[i+1][stock], a-0.5-float(i)) - h);
}
float scanField(vec2 center, vec2 pitch, int stock) {
    vec2 span = min(pitch, vec2(8.0));
    vec2 lo = center - 0.5*span;
    vec2 hi = center + 0.5*span;
    ivec2 first = ivec2(floor(lo))-ivec2(8);
    ivec2 count = min(ivec2(ceil(hi))-first+ivec2(8),ivec2(25));
    float wx[25];
    for (int i=0; i<count.x; ++i) {
        float x = float(first.x+i)+0.5;
        wx[i] = scanIntegral(hi.x-x,stock)-scanIntegral(lo.x-x,stock);
    }
    float total = 0.0;
    for (int j=0; j<count.y; ++j) {
        float y = float(first.y+j)+0.5;
        float wy = scanIntegral(hi.y-y,stock)-scanIntegral(lo.y-y,stock);
        float row = 0.0;
        for (int i=0; i<count.x; ++i)
            row += wx[i]*hp5Noise(first+ivec2(i,j));
        total += wy*row;
    }
    return total * inversesqrt(span.x*span.y*pitch.x*pitch.y);
}

// Exact binary fractions survive both the FP16 attachment and CPU readback.
// Quantization affects only the grain sampler, never the underlying H&D curve.
vec3 grainInput(vec3 d) { return floor(d * 2048.0 + 0.5) / 2048.0; }
vec3 grainResidual(vec3 delta) {
    return floor(delta * 4096.0 + 0.5) / 4096.0;
}

// BEGIN GENERATED RMS48 — regenerate with tools/strategy/grain48.py
const vec4 rms48Wave[32] = vec4[32](
    vec4(0.090318655, 0.061380494, 0.000000000, 1.597614001),
    vec4(-0.317704739, 0.218792606, 4.550367999, 1.118329800),
    vec4(0.035457677, 0.149905793, 0.429940275, 1.597614001),
    vec4(0.410742418, 0.057275493, 0.205087441, 1.118329800),
    vec4(-0.054086179, 0.096837440, 3.875809497, 1.597614001),
    vec4(0.150547413, 0.182178510, 5.158921137, 1.118329800),
    vec4(-0.147861127, 0.048967085, 4.054422360, 1.597614001),
    vec4(-0.013527638, 0.264950490, 0.562313166, 1.118329800),
    vec4(0.102760982, 0.046115683, 0.965778863, 1.597614001),
    vec4(-0.209573449, 0.206558853, 5.264819450, 1.118329800),
    vec4(0.062386380, 0.144589811, 0.893064314, 1.597614001),
    vec4(-0.323004209, 0.011802831, 0.416884067, 1.118329800),
    vec4(-0.037518253, 0.108020453, 3.836278711, 1.597614001),
    vec4(0.268201840, 0.228253893, 4.868062939, 1.118329800),
    vec4(-0.140092353, 0.075603460, 3.512236750, 1.597614001),
    vec4(0.047164285, 0.378214546, 6.051985451, 1.118329800),
    vec4(0.112551172, 0.028350035, 6.204123735, 1.597614001),
    vec4(-0.237473379, 0.334355136, 3.968651603, 1.118329800),
    vec4(0.088505661, 0.134379560, 5.628754361, 1.597614001),
    vec4(-0.226554714, 0.048667393, 4.901246702, 1.118329800),
    vec4(-0.018673716, 0.116293281, 1.786128627, 1.597614001),
    vec4(0.224917001, 0.131791737, 2.566585442, 1.118329800),
    vec4(-0.127472638, 0.100980707, 0.959431841, 1.597614001),
    vec4(0.085357757, 0.276784291, 3.247853130, 1.118329800),
    vec4(0.119192402, 0.008558102, 3.148664002, 1.597614001),
    vec4(-0.136426316, 0.287923126, 0.661864457, 1.118329800),
    vec4(0.112917677, 0.119403202, 2.070639803, 1.597614001),
    vec4(-0.321909562, 0.131072807, 1.091804732, 1.118329800),
    vec4(0.001922367, 0.121200250, 4.008544552, 1.597614001),
    vec4(0.353061154, 0.130863496, 4.537673955, 1.118329800),
    vec4(-0.110213195, 0.124207965, 2.679192941, 1.597614001),
    vec4(0.185164460, 0.360750254, 4.716286817, 1.118329800)
);
float rms48Sinc(float x) { return abs(x) < 0.0001 ? 1.0 : sin(x) / x; }
// Analytic integral of each plane wave over the *output pixel* in film µm.
float rms48Field(vec2 center, vec2 footprint) {
    float sum = 0.0;
    for (int i = 0; i < 32; ++i) {
        vec4 w = rms48Wave[i];
        vec2 halfWidth = 0.5 * w.xy * footprint;
        sum += w.w * sin(dot(w.xy, center) + w.z) * rms48Sinc(halfWidth.x) * rms48Sinc(halfWidth.y);
    }
    return sum;
}
float rms48Residual(float normD, float reference, float amplitude, vec2 center, vec2 footprint) {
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
float rms48SeededField(vec2 center, vec2 footprint, vec4 phases[8]) {
    float sum = 0.0;
    for (int i = 0; i < 32; ++i) {
        vec4 w = rms48Wave[i];
        vec2 halfWidth = 0.5 * w.xy * footprint;
        float phase = phases[i/4][i%4];
        sum += w.w * rms48SinV1(dot(w.xy, center) + phase) * rms48SincV1(halfWidth.x) * rms48SincV1(halfWidth.y);
    }
    return sum;
}
float rms48SeededResidual(float normD, float reference, float amplitude, vec2 center, vec2 footprint, vec4 phases[8]) {
    float d = clamp(normD, 0.0, 1.0);
    float envelope = sqrt(max(d*(1.0-d), 0.0) / max(reference*(1.0-reference), 0.000001));
    return amplitude * envelope * rms48SeededField(center, footprint, phases);
}
// END GENERATED RMS48

// grid.xy is the crop origin and grid.zw the pixel footprint in film cells.
// model = amplitude, clumping, Dmin, density span (positive only for measured HP5).
vec3 grainDelta(vec3 normD, vec2 pixel, vec4 grid, vec4 model, int rays, bool mono) {
    vec2 center = grid.xy + pixel * grid.zw;
    // Negative fourth component selects a scanner spectrum. The green layer
    // controls the density envelope. The scan does not identify chroma NPS.
    if (model.w == -3.0) {
        return vec3(rms48Residual(normD.g, model.y, model.x, center, grid.zw));
    }
    if (model.w < 0.0) {
        float d = clamp(normD.g,0.0,1.0);
        return vec3(model.x * sqrt(d*(1.0-d)) * scanField(center,grid.zw,int(-model.w)-1));
    }
    if (model.w > 0.0) {
        float d = model.z + normD.x * model.w;
        return vec3(model.x * hp5Residual(center, grid.zw, d) / model.w);
    }
    float sigmaR = clamp(0.18 + 0.22 * model.y, 0.12, 0.44);
    vec3 gain;
    vec3 mean;
    if (mono) {
        float gm;
        mean = vec3(expectedMonoGrainD(normD.x, sigmaR, model.y, gm));
        gain = vec3(gm);
    } else {
        mean = expectedColorGrainD(normD, sigmaR, model.y, gain);
    }
    ivec2 origin = ivec2(roundEven(grid.xy * 16384.0));
    ivec2 fixedCenter = origin + ivec2(roundEven(pixel * (grid.zw * 16384.0)));
    uint seed = cellSeed(fixedCenter >> 10, 73u);
    vec2 shift = vec2(uintToUnitFloat(seed), uintToUnitFloat(pcgHash(seed)));
    vec3 trans = vec3(0.0);
    for (int s = 0; s < rays; ++s) {
        vec2 jitter = fract(vec2(0.754877666, 0.569840291) * float(s+1) + shift) - 0.5;
        ivec2 point = fixedCenter + ivec2(roundEven(jitter * (grid.zw * 16384.0)));
        if (mono) trans += vec3(traceSilverHalideBooleanRay(point, normD.x, sigmaR, model.y));
        else trans += traceColorDyeCloudRay(point, normD, sigmaR, model.y);
    }
    // Finite rays cannot resolve arbitrarily large film areas. Suppress the
    // sampling noise floor instead of changing crystal size with resolution.
    float area = grid.z * grid.w;
    float filterGain = inversesqrt(1.0 + area / (0.25 * float(rays)));
    vec3 fluct = gain * (vec3(1.0) - trans / float(rays) - mean);
    if (!mono) {
        float meanD = (normD.r + normD.g + normD.b) * 0.333333;
        float luma = dot(fluct, vec3(0.2126, 0.7152, 0.0722));
        fluct = mix(vec3(luma), fluct, mix(0.22, 0.38, smoothstep(0.08,0.45,meanD)));
    }
    return model.x * filterGain * fluct;
}
vec3 grainDeltaWithPhase(vec3 normD, vec2 pixel, vec4 grid, vec4 model, int rays, bool mono,
                         int phaseVersion, vec4 phases[8]) {
    if (model.w == -3.0 && phaseVersion == 1) {
        vec2 center = grid.xy + pixel * grid.zw;
        return vec3(rms48SeededResidual(normD.g, model.y, model.x, center, grid.zw, phases));
    }
    return grainDelta(normD, pixel, grid, model, rays, mono);
}
