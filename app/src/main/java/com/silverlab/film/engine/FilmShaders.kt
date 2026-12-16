package com.silverlab.film.engine

object FilmShaders {

    const val FULLSCREEN_VERT = """#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aUv;
out vec2 vUv;
void main() {
    vUv = aUv;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

    /**
     * Pass 1A: Exact 16-bit Bayer RAW_SENSOR -> Linear sRGB via Malvar-He-Cutler 5x5 Demosaicing.
     */
    const val DEMOSAIC_BAYER_FRAG = """#version 300 es
precision highp float;
precision highp int;
precision highp usampler2D;

uniform usampler2D uRawTex;
uniform ivec2 uRawSize;
uniform int uCfaPattern;
uniform vec4 uBlackLevel;
uniform float uWhiteLevel;
uniform vec3 uWbGains;
uniform mat3 uColorMatrix;
uniform int uRotation;
uniform int uHasLensShading;
uniform sampler2D uLensShadingTex;

in vec2 vUv;
out vec4 fragColor;

int cfaColorAt(ivec2 p) {
    int phase = (p.x & 1) | ((p.y & 1) << 1);
    if (uCfaPattern == 0) {
        if (phase == 0) return 0;
        if (phase == 1) return 1;
        if (phase == 2) return 2;
        return 3;
    } else if (uCfaPattern == 1) {
        if (phase == 0) return 1;
        if (phase == 1) return 0;
        if (phase == 2) return 3;
        return 2;
    } else if (uCfaPattern == 2) {
        if (phase == 0) return 2;
        if (phase == 1) return 3;
        if (phase == 2) return 0;
        return 1;
    } else {
        if (phase == 0) return 3;
        if (phase == 1) return 2;
        if (phase == 2) return 1;
        return 0;
    }
}

float fetchRaw(ivec2 p) {
    ivec2 c = clamp(p, ivec2(0), uRawSize - ivec2(1));
    uint rawVal = texelFetch(uRawTex, c, 0).r;
    // Black level is stored per 2x2 CFA cell position (0,0),(1,0),(0,1),(1,1) by both
    // Camera2 SENSOR_DYNAMIC_BLACK_LEVEL / SENSOR_BLACK_LEVEL_PATTERN and DNG BlackLevel,
    // so index it by phase instead of by colour (the two greens / reds can differ per cell).
    int phase = (c.x & 1) | ((c.y & 1) << 1);
    float bl = (phase == 0) ? uBlackLevel.r :
               (phase == 1) ? uBlackLevel.g :
               (phase == 2) ? uBlackLevel.b : uBlackLevel.a;
    float denom = max(uWhiteLevel - bl, 1.0);
    return max((float(rawVal) - bl) / denom, 0.0);
}

vec2 rotateUv(vec2 uv, int rot) {
    if (rot == 90) return vec2(uv.y, 1.0 - uv.x);
    if (rot == 180) return vec2(1.0 - uv.x, 1.0 - uv.y);
    if (rot == 270) return vec2(1.0 - uv.y, uv.x);
    return uv;
}

void main() {
    vec2 srcUv = rotateUv(vUv, uRotation);
    ivec2 p = ivec2(floor(srcUv * vec2(uRawSize)));
    p = clamp(p, ivec2(0), uRawSize - ivec2(1));

    float C  = fetchRaw(p);
    float N  = fetchRaw(p + ivec2( 0, -1));
    float S  = fetchRaw(p + ivec2( 0,  1));
    float W  = fetchRaw(p + ivec2(-1,  0));
    float E  = fetchRaw(p + ivec2( 1,  0));

    float NW = fetchRaw(p + ivec2(-1, -1));
    float NE = fetchRaw(p + ivec2( 1, -1));
    float SW = fetchRaw(p + ivec2(-1,  1));
    float SE = fetchRaw(p + ivec2( 1,  1));

    float N2 = fetchRaw(p + ivec2( 0, -2));
    float S2 = fetchRaw(p + ivec2( 0,  2));
    float W2 = fetchRaw(p + ivec2(-2,  0));
    float E2 = fetchRaw(p + ivec2( 2,  0));

    int col = cfaColorAt(p);
    float r, g, b;

    if (col == 0) {
        r = C;
        g = (4.0 * C + 2.0 * (N + S + W + E) - (N2 + S2 + W2 + E2)) * 0.125;
        b = (6.0 * C + 2.0 * (NW + NE + SW + SE) - 1.5 * (N2 + S2 + W2 + E2)) * 0.125;
    } else if (col == 3) {
        b = C;
        g = (4.0 * C + 2.0 * (N + S + W + E) - (N2 + S2 + W2 + E2)) * 0.125;
        r = (6.0 * C + 2.0 * (NW + NE + SW + SE) - 1.5 * (N2 + S2 + W2 + E2)) * 0.125;
    } else if (col == 1) {
        g = C;
        r = (5.0 * C + 4.0 * (W + E) - (NW + NE + SW + SE + W2 + E2) + 0.5 * (N2 + S2)) * 0.125;
        b = (5.0 * C + 4.0 * (N + S) - (NW + NE + SW + SE + N2 + S2) + 0.5 * (W2 + E2)) * 0.125;
    } else {
        g = C;
        b = (5.0 * C + 4.0 * (W + E) - (NW + NE + SW + SE + W2 + E2) + 0.5 * (N2 + S2)) * 0.125;
        r = (5.0 * C + 4.0 * (N + S) - (NW + NE + SW + SE + N2 + S2) + 0.5 * (W2 + E2)) * 0.125;
    }

    vec3 camRgb = max(vec3(r, g, b), vec3(0.0));
    // v3.6: Apply Camera2 STATISTICS_LENS_SHADING_MAP (eliminates optical vignette & edge color cast on RAW sensors).
    if (uHasLensShading == 1) {
        vec4 lsm = texture(uLensShadingTex, clamp(srcUv, vec2(0.0), vec2(1.0)));
        vec3 lsmGain = max(vec3(lsm.r, 0.5 * (lsm.g + lsm.b), lsm.a), vec3(0.25));
        camRgb *= lsmGain;
    }
    // RAW Highlight Clipping Reconstruction:
    // On Bayer sensors, Green clips at 1.0 before Red/Blue, which after WB (R*1.85, G*1.0, B*1.65)
    // and ColorMatrix turns saturated white lamps neon magenta! Smoothly reconstruct clipped highlights
    // toward neutral white energy as any raw sensor channel approaches saturation (0.85..0.99).
    float rawPeak = max(camRgb.r, max(camRgb.g, camRgb.b));
    float clipBlend = smoothstep(0.84, 0.985, rawPeak);

    vec3 wbRgb = camRgb * uWbGains;
    vec3 linRgb = max(uColorMatrix * wbRgb, vec3(0.0));
    float neutralPeak = max(linRgb.r, max(linRgb.g, linRgb.b));
    linRgb = mix(linRgb, vec3(neutralPeak), clipBlend);

    fragColor = vec4(linRgb, 1.0);
}
"""

    /**
     * Pass 1B: 3-channel 12/14/16-bit LinearRaw DNG -> Linear sRGB.
     */
    const val LINEAR_RGB16_FRAG = """#version 300 es
precision highp float;
precision highp int;
precision highp usampler2D;

uniform usampler2D uRgb16Tex;
uniform ivec2 uRawSize;
uniform vec3 uBlackLevel;
uniform float uWhiteLevel;
uniform vec3 uWbGains;
uniform mat3 uColorMatrix;
uniform int uRotation;
uniform int uHasLensShading;
uniform sampler2D uLensShadingTex;

in vec2 vUv;
out vec4 fragColor;

vec2 rotateUv(vec2 uv, int rot) {
    if (rot == 90) return vec2(uv.y, 1.0 - uv.x);
    if (rot == 180) return vec2(1.0 - uv.x, 1.0 - uv.y);
    if (rot == 270) return vec2(1.0 - uv.y, uv.x);
    return uv;
}

void main() {
    vec2 srcUv = rotateUv(vUv, uRotation);
    ivec2 p = clamp(ivec2(floor(srcUv * vec2(uRawSize))), ivec2(0), uRawSize - ivec2(1));
    uvec3 rawRgb = texelFetch(uRgb16Tex, p, 0).rgb;
    vec3 denom = max(vec3(uWhiteLevel) - uBlackLevel, vec3(1.0));
    vec3 camRgb = max((vec3(rawRgb) - uBlackLevel) / denom, vec3(0.0));
    float rawPeak = max(camRgb.r, max(camRgb.g, camRgb.b));
    float clipBlend = smoothstep(0.84, 0.985, rawPeak);

    vec3 linRgb = max(uColorMatrix * (camRgb * uWbGains), vec3(0.0));
    float neutralPeak = max(linRgb.r, max(linRgb.g, linRgb.b));
    linRgb = mix(linRgb, vec3(neutralPeak), clipBlend);
    fragColor = vec4(linRgb, 1.0);
}
"""

    /**
     * Pass 1C: Fallback for non-RAW images decoded via ImageDecoder.
     */
    const val LINEARIZE_BITMAP_FRAG = """#version 300 es
precision highp float;
uniform sampler2D uBitmapTex;
in vec2 vUv;
out vec4 fragColor;

vec3 srgbToLinear(vec3 c) {
    vec3 lo = c / 12.92;
    vec3 hi = pow(max((c + 0.055) / 1.055, vec3(0.0)), vec3(2.4));
    return mix(lo, hi, step(vec3(0.04045), c));
}

void main() {
    vec3 srgb = texture(uBitmapTex, vUv).rgb;
    fragColor = vec4(srgbToLinear(srgb), 1.0);
}
"""

    /**
     * Pass 1.5: Edge-Preserving Multi-Scale Bilateral CMOS Chroma Denoiser.
     */
    const val CHROMA_DENOISE_FRAG = """#version 300 es
precision highp float;

uniform sampler2D uRawLinearTex;
uniform vec2 uTexelSize;
uniform float uStrength;

in vec2 vUv;
out vec4 fragColor;

const vec3 LUMA_W = vec3(0.2126, 0.7152, 0.0722);

void main() {
    vec3 centerRgb = max(texture(uRawLinearTex, vUv).rgb, vec3(0.0));
    if (uStrength <= 0.01) {
        fragColor = vec4(centerRgb, 1.0);
        return;
    }

    vec3 cP = sqrt(centerRgb);
    float yCenter = dot(cP, LUMA_W);
    vec2 chrCenter = vec2(cP.r - yCenter, cP.b - yCenter);

    float shadowBoost = mix(1.6, 0.75, smoothstep(0.08, 0.55, yCenter));
    float sigmaY = 0.065 * shadowBoost;

    vec2 accumChr = chrCenter;
    float wSum = 1.0;

    const vec2 offsets[16] = vec2[16](
        vec2( 1.5,  0.0), vec2(-1.5,  0.0), vec2( 0.0,  1.5), vec2( 0.0, -1.5),
        vec2( 2.5,  2.5), vec2(-2.5,  2.5), vec2( 2.5, -2.5), vec2(-2.5, -2.5),
        vec2( 4.5,  1.0), vec2(-4.5, -1.0), vec2( 1.0,  4.5), vec2(-1.0, -4.5),
        vec2( 6.0,  4.0), vec2(-6.0,  4.0), vec2( 4.0, -6.0), vec2(-4.0, -6.0)
    );

    float radiusScale = 0.6 + 0.8 * uStrength;
    for (int i = 0; i < 16; i++) {
        vec2 suv = clamp(vUv + offsets[i] * uTexelSize * radiusScale, vec2(0.0), vec2(1.0));
        vec3 sP = sqrt(max(texture(uRawLinearTex, suv).rgb, vec3(0.0)));
        float yS = dot(sP, LUMA_W);
        vec2 chrS = vec2(sP.r - yS, sP.b - yS);

        float dy = abs(yS - yCenter);
        float w = exp(-(dy * dy) / max(sigmaY * sigmaY, 1e-5));
        accumChr += chrS * w;
        wSum += w;
    }

    vec2 cleanChr = mix(chrCenter, accumChr / wSum, clamp(uStrength * shadowBoost, 0.0, 0.96));

    float rP = max(yCenter + cleanChr.x, 0.0);
    float bP = max(yCenter + cleanChr.y, 0.0);
    float gP = max((yCenter - LUMA_W.r * rP - LUMA_W.b * bP) / LUMA_W.g, 0.0);

    vec3 outLin = vec3(rP * rP, gP * gP, bP * bP);
    fragColor = vec4(outLin, 1.0);
}
"""

    /**
     * Pass 2A: Extract linear highlight energy for physical film base halation.
     */
    const val HALATION_EXTRACT_FRAG = """#version 300 es
precision highp float;
uniform sampler2D uLinearTex;
uniform float uThreshold;
uniform float uExposureEv;
in vec2 vUv;
out vec4 fragColor;

void main() {
    vec3 lin = texture(uLinearTex, vUv).rgb * exp2(uExposureEv);
    float lum = dot(lin, vec3(0.2126, 0.7152, 0.0722));
    float excess = max(lum - uThreshold, 0.0);
    float weight = excess / (excess + 0.45);
    fragColor = vec4(lin * weight, 1.0);
}
"""

    /**
     * Pass 2B: Separable 9-tap Gaussian blur for halation.
     */
    const val GAUSSIAN_BLUR_FRAG = """#version 300 es
precision highp float;
uniform sampler2D uTex;
uniform vec2 uDirection;
in vec2 vUv;
out vec4 fragColor;

void main() {
    const float w0 = 0.2270270270;
    const float w1 = 0.1945945946;
    const float w2 = 0.1216216216;
    const float w3 = 0.0540540541;
    const float w4 = 0.0162162162;

    vec3 sum = texture(uTex, vUv).rgb * w0;
    sum += texture(uTex, vUv + uDirection * 1.0).rgb * w1;
    sum += texture(uTex, vUv - uDirection * 1.0).rgb * w1;
    sum += texture(uTex, vUv + uDirection * 2.0).rgb * w2;
    sum += texture(uTex, vUv - uDirection * 2.0).rgb * w2;
    sum += texture(uTex, vUv + uDirection * 3.0).rgb * w3;
    sum += texture(uTex, vUv - uDirection * 3.0).rgb * w3;
    sum += texture(uTex, vUv + uDirection * 4.0).rgb * w4;
    sum += texture(uTex, vUv - uDirection * 4.0).rgb * w4;
    fragColor = vec4(sum, 1.0);
}
"""

    /**
     * Emulsion Optical Turbidity (depth-dependent MTF scattering) & local chemical activity field
     * used for Eberhard-style edge acutance. Shared GLSL helper: it is evaluated inline inside the
     * emulsion pass (F-01) so no separate full-resolution turbidity buffer is needed — the raw
     * linear buffer stays immutable and a chroma-denoise slider change only re-runs pass 1.5.
     *  - Blue layer (top of emulsion): sharpest PSF
     *  - Green layer: moderate lateral scattering
     *  - Red layer (deepest): widest lateral scattering
     *  - Alpha channel stores local broad developer activity for Eberhard-style edge effects.
     * NOTE: ring radii are expressed in output texels, i.e. this is a fixed-pixel-radius
     * approximation rather than a physical micron PSF (see audit B-12); radii scale with the
     * working resolution because the buffer is resolution-normalised.
     */
    const val EMULSION_TURBIDITY_GLSL = """
vec4 sampleEmulsionTurbidity(sampler2D tex, vec2 uv, vec2 texel, float mtfScale) {
    vec3 c0 = texture(tex, uv).rgb;
    vec2 sc = texel * clamp(mtfScale, 0.55, 4.5);

    // Ring 1 (~6.5 um physical radius — Green middle emulsion stratum scattering)
    vec2 d1 = sc * 0.48;
    vec3 r1 = 0.25 * (
        texture(tex, uv + vec2( d1.x, 0.0)).rgb +
        texture(tex, uv + vec2(-d1.x, 0.0)).rgb +
        texture(tex, uv + vec2(0.0,  d1.y)).rgb +
        texture(tex, uv + vec2(0.0, -d1.y)).rgb
    );

    // Ring 2 (~13.5 um physical radius — Red bottom emulsion stratum scattering)
    vec2 d2 = sc * 1.0;
    vec3 r2 = 0.25 * (
        texture(tex, uv + vec2( d2.x,  d2.y)).rgb +
        texture(tex, uv + vec2(-d2.x,  d2.y)).rgb +
        texture(tex, uv + vec2( d2.x, -d2.y)).rgb +
        texture(tex, uv + vec2(-d2.x, -d2.y)).rgb
    );

    // Ring 3 (~28.0 um physical radius — chemical developer diffusion / Eberhard neighbourhood)
    vec2 d3 = sc * 2.07;
    vec3 r3 = 0.25 * (
        texture(tex, uv + vec2( d3.x, 0.0)).rgb +
        texture(tex, uv + vec2(-d3.x, 0.0)).rgb +
        texture(tex, uv + vec2(0.0,  d3.y)).rgb +
        texture(tex, uv + vec2(0.0, -d3.y)).rgb
    );

    float blueTop   = mix(c0.b, r1.b, 0.10);
    float greenMid  = mix(c0.g, r1.g, 0.26) * 0.85 + r2.g * 0.15;
    float redBottom = c0.r * 0.56 + r1.r * 0.26 + r2.r * 0.18;

    float chemFieldLuma = dot(0.5 * r2 + 0.5 * r3, vec3(0.2126, 0.7152, 0.0722));
    return vec4(redBottom, greenMid, blueTop, chemFieldLuma);
}
"""

    /** Standalone turbidity pass kept for reference/tests; the emulsion pass evaluates it inline. */
    const val EMULSION_TURBIDITY_FRAG = """#version 300 es
precision highp float;

uniform sampler2D uLinearTex;
uniform vec2 uTexelSize;

in vec2 vUv;
out vec4 fragColor;

$EMULSION_TURBIDITY_GLSL

/**
 * v3.7: 10-band physical spectral reconstruction (410..680 nm, step 30 nm, Mallett/Smits smooth
 * reflectance basis) projected onto silver-halide emulsion spectral sensitivity curves
 * (Blue ~445 nm, Green ~545 nm, Red ~640 nm). Eliminates narrow-band LED digital metamerism
 * while strictly preserving neutral white (1,1,1) -> (1,1,1).
 */
vec3 spectralEmulsionExposure(vec3 linRgb) {
    const float br[10] = float[10](0.01, 0.02, 0.03, 0.05, 0.09, 0.19, 0.48, 0.82, 0.94, 0.98);
    const float bg[10] = float[10](0.04, 0.09, 0.22, 0.56, 0.80, 0.74, 0.48, 0.16, 0.05, 0.01);
    const float bb[10] = float[10](0.95, 0.89, 0.75, 0.39, 0.11, 0.07, 0.04, 0.02, 0.01, 0.01);

    const float sB[10] = float[10](0.26, 0.34, 0.24, 0.11, 0.04, 0.01, 0.00, 0.00, 0.00, 0.00);
    const float sG[10] = float[10](0.01, 0.03, 0.09, 0.18, 0.28, 0.24, 0.12, 0.04, 0.01, 0.00);
    const float sR[10] = float[10](0.00, 0.00, 0.01, 0.02, 0.05, 0.12, 0.26, 0.28, 0.17, 0.09);

    vec3 acc = vec3(0.0);
    for (int i = 0; i < 10; i++) {
        float spd = linRgb.r * br[i] + linRgb.g * bg[i] + linRgb.b * bb[i];
        acc.r += spd * sR[i];
        acc.g += spd * sG[i];
        acc.b += spd * sB[i];
    }
    return max(acc, vec3(0.0));
}

void main() {
    fragColor = sampleEmulsionTurbidity(uLinearTex, vUv, uTexelSize, 1.85);
}
"""

    /**
     * Pass 3: Stochastic 3D Boolean Poisson grain model + H&D sensitometry + scanner/paper stage.
     *
     * Grain model (v3.3, unbiased):
     *  - The emulsion volume is a Boolean Poisson process of silver-halide grains (B&W) or dye clouds
     *    (colour, independent per R/G/B channel) evaluated by sub-pixel Monte-Carlo rays.
     *  - The trace's own expected density E[grainD] is computed analytically (clamped Poisson mean +
     *    truncated Poisson expectation) and subtracted, so the developed density is the calibrated
     *    H&D density PLUS a zero-mean fluctuation: E[developedD] = normD for every grain setting.
     *  - The grain lattice is anchored to the selected film gate short side (24 mm for 35 mm ->
     *    ~2800 cells at grainScale = 1, i.e. ~8.6 um cells); 6x6 / 4x5 produce proportionally finer
     *    apparent grain, capped so a cell never falls below 1.25 output pixels.
     *  - Film-balance gains from the RAW scene illuminant vs the stock's datasheet balance CCT are
     *    applied before the spectral matrix and H&D curve, attenuated by scanner auto-white-balance.
     */
    val SILVER_EMULSION_FRAG = """#version 300 es
precision highp float;
precision highp int;

uniform sampler2D uTurbidTex;    // Pass 2.5 depth-scattered RGB + alpha=chemical field
uniform sampler2D uHalationTex;  // Pass 2B base reflection map
uniform highp sampler2D uCurveLut;   // v3.4: 1D sampled-profile LUT (512x4 RGBA16F, NEAREST)
uniform highp sampler3D uPaperLutC1; // v3.4: C1 LUT, density above base -> paper log exposure
uniform highp sampler3D uPaperLutC2; // v3.4: C2 LUT, paper log exposure -> linear print RGB
uniform vec2 uFullFilmSize;
uniform vec2 uViewportSize;      // current band viewport (renderW, bandH)
uniform vec2 uOutputSize;        // full output render size (renderW, renderH)
uniform vec4 uCropRect;
uniform int uMonteCarloSamples;  // 2 = fast preview, 16..24 = full stochastic grain pass

// Development & Chemistry controls
uniform float uExposureEv;
uniform vec3 uFilmBalance;       // film-balance gains vs estimated scene illuminant
uniform float uChemicalPush;
uniform float uGrainScale;
uniform float uFormatScale;      // gate short side / 24 mm; larger gates show finer grain
uniform float uHalationScale;
uniform float uPrintContrast;
uniform int uViewAsNegative;

// v3.4 sampled film profile / sampled paper LUT stage
uniform int uHasSampledProfile;
uniform vec3 uDWhiteRaw;         // raw sampled normalized density at H = 1.0 (curve anchor)
uniform float uPushScale;        // max(1 + 0.20 * push, 0.55)
uniform int uHasPaperLut;
uniform vec3 uC1InLo;
uniform vec3 uC1InHi;
uniform vec3 uC2InLo;
uniform vec3 uC2InHi;
uniform float uC1N;
uniform float uC2N;
uniform vec3 uPaperDensityScale;
uniform vec3 uPaperPrinterBias;
uniform vec3 uPaperFloor;

// Datasheet Film Stock physics
uniform int uIsMonochrome;
uniform int uIsReversal;
uniform vec3 uGamma;
uniform vec3 uDMin;
uniform vec3 uDMax;
uniform float uToeSoftness;
uniform float uShoulderSoftness;
uniform mat3 uSpectralMatrix;
uniform float uDirStrength;
uniform float uCrystalRadius;
uniform float uGrainStrength;
uniform float uCrystalClumping;
uniform float uHalationStrength;
uniform vec3 uHalationTint;
uniform float uDyeSaturation;

// Scanner / Optical Paper physics
uniform float uPaperGamma;
uniform float uScannerShoulder;
uniform float uBlackCrush;
uniform float uShadowLift;
uniform mat3 uScannerMatrix;
uniform vec3 uShadowSplit;
uniform vec3 uMidWarmth;
uniform vec3 uPaperWhite;
uniform float uScannerSat;
uniform float uScannerAcutance;
uniform int uVintageLens; // v3.7: 1 = 35mm Summicron/Planar cos^4 vignette + corner softness + lateral CA
uniform int uHasVkGrainDir; // v0.39.1: 1 = 32-64 ray Sobol/R2 3D AgX + shared-memory DIR Eberhard precomputed in Vulkan FP16
uniform sampler2D uVkGrainDirTex;

in vec2 vUv;
out vec4 fragColor;

const int GRAIN_K_MAX = 7;          // max grains sampled per lattice cell (inverse-CDF truncation)
const float GRAIN_K_MAX_F = 7.0;
const float GRAIN_MU_MAX = 5.0;     // Poisson mean clamp per cell (keeps the sampler bounded)
const float MONO_R0 = 0.28;         // mean crystal radius in cell units
const float MONO_STRATA_AREA = 0.78;
const float DYE_R0 = 0.31;          // mean dye-cloud radius in cell units
const float DYE_KAPPA = 0.65;       // dye-cloud peak optical density
const float DYE_EIN_KAPPA = 0.5578; // integral_0^1 (1 - exp(-kappa s)) / s ds
const float SHOULDER_KNEE = ${Sensitometry.SHOULDER_KNEE}; // shared with Sensitometry (F-06)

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

/**
 * Exact inverse-CDF Poisson(mu) variate, truncated at K_MAX = 7 grains per cell and stratum.
 */
int samplePoisson(float mu, uint uRand) {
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
float expectedGrainCount(float mu) {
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

/**
 * Monte-Carlo ray through a 3D multi-strata Boolean Poisson silver-halide emulsion (B&W).
 * Returns ray transmittance T in [0, 1] across 3 stacked depth strata (fast / medium / slow).
 */
float traceSilverHalideBooleanRay(vec2 basePos, float normD, float sigmaR, float clumping) {
    float u = clamp(normD * 0.988, 0.0, 0.988);
    if (u <= 1e-4) return 1.0;

    float tauTotal = -log(1.0 - u);
    float wFast = clamp(0.28 + 0.30 * clumping, 0.15, 0.60);
    float wSlow = clamp(0.38 - 0.22 * clumping, 0.12, 0.50);
    float wMed  = 1.0 - wFast - wSlow;
    vec3 stratumTau = vec3(wFast, wMed, wSlow) * tauTotal;
    const vec3 stratumFreq = vec3(0.72, 1.12, 1.68);

    float meanCrystalArea = 3.14159265 * MONO_R0 * MONO_R0 * exp(sigmaR * sigmaR) * MONO_STRATA_AREA;
    float rayTrans = 1.0;

    for (int z = 0; z < 3; z++) {
        float tauZ = (z == 0) ? stratumTau.x : ((z == 1) ? stratumTau.y : stratumTau.z);
        float mu = clamp(tauZ / meanCrystalArea, 0.0, GRAIN_MU_MAX);
        if (mu <= 1e-4) continue;

        float freq = (z == 0) ? stratumFreq.x : ((z == 1) ? stratumFreq.y : stratumFreq.z);
        vec2 p = basePos * freq;
        ivec2 baseCell = ivec2(floor(p));
        uint zSalt = uint(z * 31 + 7);

        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                ivec2 c = baseCell + ivec2(dx, dy);
                uint rng = cellSeed(c, zSalt);
                int kGrains = samplePoisson(mu, rng);

                for (int g = 0; g < GRAIN_K_MAX; g++) {
                    if (g >= kGrains) break;
                    rng = pcgHash(rng + 0x9E3779B9u);
                    float cx = float(c.x) + uintToUnitFloat(rng);
                    rng = pcgHash(rng);
                    float cy = float(c.y) + uintToUnitFloat(rng);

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
float dyeChannelDepth(vec2 basePos, float freq, float mu, float sigmaR, uint salt) {
    if (mu <= 1e-4) return 0.0;
    vec2 p = basePos * freq;
    ivec2 baseCell = ivec2(floor(p));
    float depth = 0.0;
    for (int dy = -1; dy <= 1; dy++) {
        for (int dx = -1; dx <= 1; dx++) {
            ivec2 c = baseCell + ivec2(dx, dy);
            uint rng = cellSeed(c, salt);
            int kGrains = samplePoisson(mu, rng);
            for (int g = 0; g < GRAIN_K_MAX; g++) {
                if (g >= kGrains) break;
                rng = pcgHash(rng + 0x9E3779B9u);
                float cx = float(c.x) + uintToUnitFloat(rng);
                rng = pcgHash(rng);
                float cy = float(c.y) + uintToUnitFloat(rng);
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
vec3 traceColorDyeCloudRay(vec2 basePos, vec3 normD, float sigmaR, float clumping) {
    vec3 u = clamp(normD * 0.988, vec3(0.0), vec3(0.988));
    vec3 tauTotal = -log(vec3(1.0) - u);
    float wFast = clamp(0.36 + 0.28 * clumping, 0.20, 0.68);
    float A = dyeAreaPerGrain(sigmaR);
    vec3 muFast = clamp((tauTotal * wFast) / A, vec3(0.0), vec3(GRAIN_MU_MAX));
    vec3 muSlow = clamp((tauTotal * (1.0 - wFast)) / A, vec3(0.0), vec3(GRAIN_MU_MAX));

    vec3 depth = vec3(0.0);
    // Fast upper sub-layer: freq 0.78, salts 19 / 230 / 441 for R / G / B
    depth.r += dyeChannelDepth(basePos, 0.78, muFast.r, sigmaR, 19u);
    depth.g += dyeChannelDepth(basePos, 0.78, muFast.g, sigmaR, 230u);
    depth.b += dyeChannelDepth(basePos, 0.78, muFast.b, sigmaR, 441u);
    // Slow lower sub-layer: freq 1.46, salts 72 / 283 / 494 for R / G / B
    depth.r += dyeChannelDepth(basePos, 1.46, muSlow.r, sigmaR, 72u);
    depth.g += dyeChannelDepth(basePos, 1.46, muSlow.g, sigmaR, 283u);
    depth.b += dyeChannelDepth(basePos, 1.46, muSlow.b, sigmaR, 494u);

    return exp(-depth);
}

/**
 * Anchored Hurter-Driffield (H&D) normalized density curve [0..1] (H = 0 strictly -> 0.0).
 */
vec3 hdNormalizedDensity(vec3 H, vec3 effGamma) {
    float toeOffset = ${Sensitometry.TOE_BASE} + uToeSoftness * ${Sensitometry.TOE_SCALE};
    float shoulderFactor = ${Sensitometry.SHOULDER_BASE} - ${Sensitometry.SHOULDER_SOFTNESS_SCALE} * uShoulderSoftness;

    vec3 logH = log2(max(H, vec3(0.0)) + vec3(toeOffset));
    vec3 x = (logH + vec3(${Sensitometry.HD_PIVOT})) * effGamma;
    vec3 sig = vec3(1.0) / (vec3(1.0) + exp(-x * shoulderFactor));

    float logZero = log2(toeOffset);
    vec3 xZero = (vec3(logZero) + vec3(${Sensitometry.HD_PIVOT})) * effGamma;
    vec3 sigZero = vec3(1.0) / (vec3(1.0) + exp(-xZero * shoulderFactor));

    return clamp((sig - sigZero) / max(vec3(1.0) - sigZero, vec3(1e-4)), 0.0, 1.0);
}

/**
 * v3.4: sampled characteristic-curve lookup from the 1D LUT texture (row = layer R/G/B).
 * x = log10(H / 0.18) over [-4, +4]; texelFetch + manual linear interpolation (NEAREST filtering).
 * Push/pull scales the normalized sampled density exactly like the analytic path's gamma scale.
 */
float sampledCurveRaw(float H, int row) {
    float x = (log2(max(H, 1e-9)) + 2.473931188332412) / 3.321928094887362;
    float u = clamp((x + 4.0) * 0.125, 0.0, 1.0) * 511.0;
    int i0 = int(floor(u));
    int i1 = min(i0 + 1, 511);
    float f = u - float(i0);
    float a = texelFetch(uCurveLut, ivec2(i0, row), 0).r;
    float b = texelFetch(uCurveLut, ivec2(i1, row), 0).r;
    return mix(a, b, f);
}

float sampledCurveDensity(float H, int row) {
    return clamp(sampledCurveRaw(H, row) * uPushScale, 0.0, 1.0);
}

/**
 * v0.39.2: sampled Fotufilm profiles are normalised over the full 24-decade curve (dmin..dmax),
 * so raw normalized density only spans ~0.07..0.65 in the useful exposure range. Anchoring the
 * negative curve at its H=1 white point restores Dmin at H->0, a neutral white at H=1 and the
 * calibrated slope; push is applied to the print slope (geScalar) instead of the raw density.
 * Reversal stocks keep the un-anchored sampledCurveDensity because their (1 - dn) formula is
 * already calibrated on the raw normalization.
 */
float sampledAnchoredDensity(float H, int row) {
    float dw = (row == 0) ? uDWhiteRaw.r : ((row == 1) ? uDWhiteRaw.g : uDWhiteRaw.b);
    return clamp(sampledCurveRaw(H, row) / max(dw, 1e-4), 0.0, 1.0);
}

/** v0.40.0: calibrated optical paper/print stage: C1 (physical density above base -> paper log
 *  exposure + enlarger CMY printer-light bias) then C2 (paper log exposure -> linear print RGB).
 *  SLL1 cubes store Blue on the fastest axis (u) and Red on the slowest axis (w), so we sample .bgr. */
vec3 lookupPaperLut(vec3 anchoredD) {
    vec3 aboveBase = clamp(anchoredD, vec3(0.0), vec3(1.0)) * uPaperDensityScale;
    vec3 t1 = clamp((aboveBase - uC1InLo) / max(uC1InHi - uC1InLo, vec3(1e-6)), vec3(0.0), vec3(1.0));
    t1 = (t1 * (uC1N - 1.0) + 0.5) / max(uC1N, 1.0);
    vec3 logE = texture(uPaperLutC1, t1.bgr).rgb + uPaperPrinterBias;
    vec3 t2 = clamp((logE - uC2InLo) / max(uC2InHi - uC2InLo, vec3(1e-6)), vec3(0.0), vec3(1.0));
    t2 = (t2 * (uC2N - 1.0) + 0.5) / max(uC2N, 1.0);
    vec3 rawPrint = max(texture(uPaperLutC2, t2.bgr).rgb, vec3(0.0));
    return clamp((rawPrint - uPaperFloor) / max(vec3(1.0) - uPaperFloor, vec3(0.1)), vec3(0.0), vec3(1.0));
}

vec3 linearToSrgb(vec3 c) {
    c = clamp(c, 0.0, 1.0);
    vec3 lo = c * 12.92;
    vec3 hi = 1.055 * pow(c, vec3(1.0 / 2.4)) - 0.055;
    return mix(lo, hi, step(vec3(0.0031308), c));
}

/**
 * Density-domain tone mapping (B-03): converts normalized developed density to linear print light.
 *  - Negative stocks: white point is the density at H = 1.0, so 18% grey lands in the mid-tones and
 *    H = 1.0 maps to paper white; Dmin/Dmax act in real diffuse-density units.
 *  - Reversal stocks (E-6): remaining dye density = (1 - dn) * (Dmax - Dmin), cleared base at H = 1.
 *  - Black crush normalises the floor, the shoulder rolls off highlights exponentially, and shadow
 *    lift raises the toe as a scanner/paper base fog.
 */
float densityToPrint(float dn, float dWhite, float dMin, float dMax, float ge, float crush, float roll, float lift, int reversal) {
    float p;
    if (reversal == 1) {
        p = pow(10.0, -(ge * ${Sensitometry.REVERSAL_SCALE}) * (1.0 - dn) * (dMax - dMin));
    } else {
        p = pow(10.0, ge * (dn - dWhite) * (dMax - dMin));
    }
    p = max(p - crush, 0.0) / max(1.0 - crush, 1e-3);
    if (p > SHOULDER_KNEE) {
        // Higher roll = softer shoulder: the exponential rate falls toward 1 (max compression at white)
        float k = 1.0 + 4.0 * (1.0 - roll);
        p = SHOULDER_KNEE + (1.0 - SHOULDER_KNEE) * (1.0 - exp(-(p - SHOULDER_KNEE) / (1.0 - SHOULDER_KNEE) * k));
    }
    return p + lift * (1.0 - p) * (1.0 - p);
}

vec3 densityToPrint(vec3 dn, vec3 dWhite, vec3 dMin, vec3 dMax, vec3 ge, float crush, float roll, float lift, int reversal) {
    vec3 p;
    if (reversal == 1) {
        p = pow(vec3(10.0), -(ge * ${Sensitometry.REVERSAL_SCALE}) * (vec3(1.0) - dn) * (dMax - dMin));
    } else {
        p = pow(vec3(10.0), ge * (dn - dWhite) * (dMax - dMin));
    }
    p = max(p - vec3(crush), vec3(0.0)) / max(1.0 - crush, 1e-3);
    // Higher roll = softer shoulder: the exponential rate falls toward 1 (max compression at white)
    float k = 1.0 + 4.0 * (1.0 - roll);
    vec3 over = max(p - vec3(SHOULDER_KNEE), vec3(0.0));
    vec3 compressed = vec3(SHOULDER_KNEE) + (1.0 - SHOULDER_KNEE) * (1.0 - exp(-over / (1.0 - SHOULDER_KNEE) * k));
    p = mix(p, compressed, step(vec3(SHOULDER_KNEE), p));
    return p + lift * (vec3(1.0) - p) * (vec3(1.0) - p);
}

$EMULSION_TURBIDITY_GLSL

/**
 * v3.7: 10-band physical spectral reconstruction (410..680 nm, step 30 nm, Mallett/Smits smooth
 * reflectance basis) projected onto silver-halide emulsion spectral sensitivity curves
 * (Blue ~445 nm, Green ~545 nm, Red ~640 nm). Eliminates narrow-band LED digital metamerism
 * while strictly preserving neutral white (1,1,1) -> (1,1,1).
 */
vec3 spectralEmulsionExposure(vec3 linRgb) {
    const float br[10] = float[10](0.01, 0.02, 0.03, 0.05, 0.09, 0.19, 0.48, 0.82, 0.94, 0.98);
    const float bg[10] = float[10](0.04, 0.09, 0.22, 0.56, 0.80, 0.74, 0.48, 0.16, 0.05, 0.01);
    const float bb[10] = float[10](0.95, 0.89, 0.75, 0.39, 0.11, 0.07, 0.04, 0.02, 0.01, 0.01);

    const float sB[10] = float[10](0.26, 0.34, 0.24, 0.11, 0.04, 0.01, 0.00, 0.00, 0.00, 0.00);
    const float sG[10] = float[10](0.01, 0.03, 0.09, 0.18, 0.28, 0.24, 0.12, 0.04, 0.01, 0.00);
    const float sR[10] = float[10](0.00, 0.00, 0.01, 0.02, 0.05, 0.12, 0.26, 0.28, 0.17, 0.09);

    vec3 acc = vec3(0.0);
    for (int i = 0; i < 10; i++) {
        float spd = linRgb.r * br[i] + linRgb.g * bg[i] + linRgb.b * bb[i];
        acc.r += spd * sR[i];
        acc.g += spd * sG[i];
        acc.b += spd * sB[i];
    }
    return max(acc, vec3(0.0));
}

/** v0.41: per-layer H&D lookup shared by the first pass and the post-DIR inhibited pass. */
vec3 emulsionLayerDensity(vec3 H, vec3 effGamma) {
    if (uHasSampledProfile == 1) {
        return (uIsReversal == 1)
            ? vec3(sampledCurveDensity(H.r, 0), sampledCurveDensity(H.g, 1), sampledCurveDensity(H.b, 2))
            : vec3(sampledAnchoredDensity(H.r, 0), sampledAnchoredDensity(H.g, 1), sampledAnchoredDensity(H.b, 2));
    }
    return hdNormalizedDensity(H, effGamma);
}

/**
 * v0.41: exposure-domain interlayer interimage (DIR) inhibition, mirroring
 * the Kotlin interlayerInhibition(): inhibitor release is proportional to developed dye
 * (normD, or 1 - normD for reversal), coupled to neighbouring layers through DIR_COUPLING and
 * centred on its mean so neutral greys stay neutral and midtone brightness is preserved.
 */
vec3 interlayerInhibitedExposure(vec3 H, vec3 normD, float dirStrength) {
    vec3 src = (uIsReversal == 1) ? (vec3(1.0) - normD) : normD;
    float k = dirStrength * ${Sensitometry.DIR_INHIBITION_GAIN};
    vec3 inh = k * vec3(
        dot(vec3(${Sensitometry.DIR_COUPLING[0]}, ${Sensitometry.DIR_COUPLING[1]}, ${Sensitometry.DIR_COUPLING[2]}), src),
        dot(vec3(${Sensitometry.DIR_COUPLING[3]}, ${Sensitometry.DIR_COUPLING[4]}, ${Sensitometry.DIR_COUPLING[5]}), src),
        dot(vec3(${Sensitometry.DIR_COUPLING[6]}, ${Sensitometry.DIR_COUPLING[7]}, ${Sensitometry.DIR_COUPLING[8]}), src)
    );
    inh -= vec3((inh.r + inh.g + inh.b) * 0.333333);
    float dirSign = (uIsReversal == 1) ? 1.0 : -1.0;
    return H * exp(dirSign * inh);
}

/** v0.41: spectral dye unmix in optical-density domain (Beer-Lambert), row sums = 1.0. */
vec3 dyeUnmixDensity(vec3 d) {
    const mat3 DYE_UNMIX = mat3(
        ${Sensitometry.C41_COUPLER_UNMIX[0]}, ${Sensitometry.C41_COUPLER_UNMIX[3]}, ${Sensitometry.C41_COUPLER_UNMIX[6]},
        ${Sensitometry.C41_COUPLER_UNMIX[1]}, ${Sensitometry.C41_COUPLER_UNMIX[4]}, ${Sensitometry.C41_COUPLER_UNMIX[7]},
        ${Sensitometry.C41_COUPLER_UNMIX[2]}, ${Sensitometry.C41_COUPLER_UNMIX[5]}, ${Sensitometry.C41_COUPLER_UNMIX[8]}
    );
    vec3 u = DYE_UNMIX * d;
    return clamp(mix(d, u, ${Sensitometry.DYE_UNMIX_STRENGTH}), vec3(0.0), vec3(1.0));
}

void main() {
    vec2 filmUvBase = clamp(uCropRect.xy + vUv * uCropRect.zw, vec2(0.0), vec2(1.0));
    vec2 pixelUvStep = uCropRect.zw / max(uViewportSize, vec2(1.0));

    // Exposure = light reaching the film only. Push/pull acts in the developer tank (gamma, Dmin,
    // Dmax, grain) and no longer adds exposure stops (B-09).
    float expMult = exp2(uExposureEv);

    // Developer tank chemistry modifications
    vec3 effGamma = uGamma * max(1.0 + ${Sensitometry.PUSH_GAMMA_PER_STOP} * uChemicalPush, ${Sensitometry.PUSH_GAMMA_MIN_SCALE});
    vec3 effDMin = uDMin + vec3(${Sensitometry.PUSH_DMIN_PER_STOP} * max(uChemicalPush, 0.0));
    vec3 effDMax = uDMax + vec3(${Sensitometry.PUSH_DMAX_PER_STOP} * uChemicalPush);
    float effClumping = clamp(uCrystalClumping + ${Sensitometry.PUSH_CLUMPING_PER_STOP} * uChemicalPush, 0.05, 0.95);
    float sigmaR = clamp(0.18 + 0.22 * effClumping, 0.12, 0.44);
    float pushScale = max(1.0 + ${Sensitometry.PUSH_GAMMA_PER_STOP} * uChemicalPush, ${Sensitometry.PUSH_GAMMA_MIN_SCALE});

    // Sample depth-scattered emulsion exposure + chemical activity field (alpha).
    // v0.40.0: physical micron-anchored MTF (13.5 um red scattering relative to 24mm * uFormatScale
    // film gate short side), so 35mm / 6x6 / 4x5 and Preview / 4096px Export share identical sharpness.
    float shortSide = min(uFullFilmSize.x, uFullFilmSize.y);
    float formatScale = max(uFormatScale, 0.25);
    float mtfScale = (shortSide / (24000.0 * formatScale)) * 13.5;
    vec2 filmTexel = 1.0 / max(uFullFilmSize, vec2(1.0));
    vec4 turbidCenter = sampleEmulsionTurbidity(uTurbidTex, filmUvBase, filmTexel, mtfScale);
    vec3 linScattered = turbidCenter.rgb * expMult;

    // v3.7: Optional Vintage 35mm Lens Simulation (cos^4 vignetting + corner softness + lateral CA)
    if (uVintageLens == 1) {
        vec2 centered = (filmUvBase - vec2(0.5)) * 2.0; // [-1..1]
        float r2 = dot(centered, centered);
        float r = sqrt(r2);
        // Lateral chromatic aberration: subtle radial R/B magnification mismatch near edges
        vec2 caDir = centered * (0.0017 * r2);
        float rCa = texture(uTurbidTex, clamp(filmUvBase + caDir, vec2(0.0), vec2(1.0))).r * expMult;
        float bCa = texture(uTurbidTex, clamp(filmUvBase - caDir * 0.85, vec2(0.0), vec2(1.0))).b * expMult;
        linScattered.r = mix(linScattered.r, rCa, smoothstep(0.18, 0.95, r));
        linScattered.b = mix(linScattered.b, bCa, smoothstep(0.18, 0.95, r));

        // Field curvature / corner optical softness (starts gently past 45% image radius)
        float edgeSoft = smoothstep(0.45, 1.35, r) * 0.55;
        if (edgeSoft > 0.01) {
            vec2 off = filmTexel * (2.2 + 2.0 * edgeSoft);
            vec3 softRgb = 0.25 * (
                texture(uTurbidTex, clamp(filmUvBase + vec2( off.x,  off.y), vec2(0.0), vec2(1.0))).rgb +
                texture(uTurbidTex, clamp(filmUvBase + vec2(-off.x,  off.y), vec2(0.0), vec2(1.0))).rgb +
                texture(uTurbidTex, clamp(filmUvBase + vec2( off.x, -off.y), vec2(0.0), vec2(1.0))).rgb +
                texture(uTurbidTex, clamp(filmUvBase + vec2(-off.x, -off.y), vec2(0.0), vec2(1.0))).rgb
            ) * expMult;
            linScattered = mix(linScattered, softRgb, edgeSoft);
        }

        // Physical cos^4(theta) optical vignetting (~ -0.85 EV at extreme corners)
        float cosTheta = cos(min(r * 0.52, 0.95));
        float cos4 = cosTheta * cosTheta * cosTheta * cosTheta;
        linScattered *= cos4;
    }

    float chemNeighborhood = turbidCenter.a * expMult;
    float centerLuma = dot(linScattered, vec3(0.2126, 0.7152, 0.0722));

    // Edge micro-contrast from the developer exhaustion field (attenuated in specular highlights)
    float specAtten = 1.0 - smoothstep(0.85, 2.2, max(linScattered.r, max(linScattered.g, linScattered.b)));
    float eberhardGain = 1.0 + clamp((centerLuma - chemNeighborhood) / max(centerLuma + 0.04, 0.04), -0.35, 0.45)
        * (uDirStrength * 0.75 + uScannerAcutance) * specAtten;
    vec3 lin = max(linScattered * eberhardGain, vec3(0.0));

    // Add anti-halation base reflection (warms surrounding emulsion without tinting the lamp core)
    vec3 halationGlow = texture(uHalationTex, filmUvBase).rgb * uHalationTint * uHalationStrength * uHalationScale * 0.90;
    vec3 coreWarmth = halationGlow.rrr * vec3(0.0, 0.22, 0.08) * smoothstep(0.9, 2.5, centerLuma);
    lin += halationGlow + coreWarmth;

    // Film balance: a tungsten stock shot in daylight keeps its blue sensitivity, a daylight stock
    // shot under tungsten keeps its warm cast, attenuated by the lab scanner's auto-white-balance.
    lin = max(lin * uFilmBalance, vec3(0.0));

    // Physical grain lattice: anchored to the film gate short side (24 mm for 35 mm full frame)
    // grainScale = 1.0) and capped so cells stay >= 1.25 output pixels (no aliasing in previews).
    vec2 aspect = uFullFilmSize / max(shortSide, 1.0);
    float grainScaleClamped = max(uGrainScale, 0.0);
    float cropSpan = max(uCropRect.z, uCropRect.w);
    float cellsPhysical = 2800.0 * formatScale / max(uCrystalRadius * max(grainScaleClamped, 0.05), 0.05);
    float cellsNyquist = 0.80 * min(uOutputSize.x, uOutputSize.y) / max(cropSpan, 0.01);
    float cellsAcross = min(cellsPhysical, cellsNyquist);

    int mcCount = max(uMonteCarloSamples, 1);
    vec3 developedD;

    if (uIsMonochrome == 1) {
        vec3 specWeights = vec3(uSpectralMatrix[0][0], uSpectralMatrix[1][0], uSpectralMatrix[2][0]);
        float H = max(dot(lin, specWeights), 0.0);
        float normD = (uHasSampledProfile == 1)
            ? ((uIsReversal == 1) ? sampledCurveDensity(H, 0) : sampledAnchoredDensity(H, 0))
            : hdNormalizedDensity(vec3(H), effGamma).r;

        if (uHasVkGrainDir == 1) {
            vec4 vkGd = texture(uVkGrainDirTex, filmUvBase);
            developedD = vec3(clamp(normD + vkGd.r + vkGd.a, 0.0, 1.0));
        } else if (grainScaleClamped <= 0.02) {
            developedD = vec3(normD);
        } else {
            float gain;
            float meanGrainD = expectedMonoGrainD(normD, sigmaR, effClumping, gain);
            float transSum = 0.0;
            uvec2 pixId = uvec2(max(gl_FragCoord.xy, vec2(0.0)));
            uint rayRng = pcgHash(pixId.x ^ (pcgHash(pixId.y) + 0x9E3779B9u));

            for (int s = 0; s < 24; s++) {
                if (s >= mcCount) break;
                // Stratified R2 quasi-random sub-pixel scanner aperture jitter
                vec2 r2Jitter = fract(vec2(0.754877666 * float(s + 1), 0.569840291 * float(s + 1)) +
                    vec2(uintToUnitFloat(rayRng), uintToUnitFloat(pcgHash(rayRng)))) - vec2(0.5);
                vec2 sampleUv = clamp(filmUvBase + r2Jitter * pixelUvStep, vec2(0.0), vec2(1.0));
                vec2 emulsionPos = sampleUv * aspect * cellsAcross;

                transSum += traceSilverHalideBooleanRay(emulsionPos, normD, sigmaR, effClumping);
            }
            float grainD = 1.0 - transSum / float(mcCount);
            float rayNorm = clamp(sqrt(float(mcCount) / 16.0), 0.35, 1.0);
            float amp = clamp(uGrainStrength * ${Sensitometry.GRAIN_AMP_GAIN_MONO} * min(grainScaleClamped, ${Sensitometry.GRAIN_SCALE_CAP}), 0.0, ${Sensitometry.GRAIN_AMP_CAP_MONO});
            // Zero-mean fluctuation normalized to 16-ray RMS so Preview and HQ match in grain intensity.
            developedD = vec3(clamp(normD + amp * rayNorm * gain * (grainD - meanGrainD), 0.0, 1.0));
        }
    } else {
        // v3.7: Blend 10-band physical spectral reconstruction (410..680nm) with per-stock matrix
        vec3 specLin = mix(lin, spectralEmulsionExposure(lin), ${Sensitometry.SPECTRAL_MIX});
        vec3 H = max(uSpectralMatrix * specLin, vec3(0.0));
        vec3 normD = emulsionLayerDensity(H, effGamma);
        // v0.41: exposure-domain interlayer interimage (DIR) inhibition, then re-evaluate H&D.
        normD = emulsionLayerDensity(interlayerInhibitedExposure(H, normD, uDirStrength), effGamma);

        if (uHasVkGrainDir == 1) {
            vec4 vkGd = texture(uVkGrainDirTex, filmUvBase);
            developedD = clamp(normD + vkGd.rgb + vec3(vkGd.a), vec3(0.0), vec3(1.0));
        } else if (grainScaleClamped <= 0.02) {
            developedD = normD;
        } else {
            vec3 gain;
            vec3 meanGrainD = expectedColorGrainD(normD, sigmaR, effClumping, gain);
            vec3 transSum = vec3(0.0);
            uvec2 pixId = uvec2(max(gl_FragCoord.xy, vec2(0.0)));
            uint rayRng = pcgHash(pixId.x ^ (pcgHash(pixId.y) + 0x85EBCA6Bu));

            for (int s = 0; s < 24; s++) {
                if (s >= mcCount) break;
                vec2 r2Jitter = fract(vec2(0.754877666 * float(s + 1), 0.569840291 * float(s + 1)) +
                    vec2(uintToUnitFloat(rayRng), uintToUnitFloat(pcgHash(rayRng)))) - vec2(0.5);
                vec2 sampleUv = clamp(filmUvBase + r2Jitter * pixelUvStep, vec2(0.0), vec2(1.0));
                vec2 emulsionPos = sampleUv * aspect * cellsAcross;

                transSum += traceColorDyeCloudRay(emulsionPos, normD, sigmaR, effClumping);
            }
            vec3 grainD = vec3(1.0) - transSum / float(mcCount);
            float rayNorm = clamp(sqrt(float(mcCount) / 16.0), 0.35, 1.0);
            float amp = clamp(uGrainStrength * ${Sensitometry.GRAIN_AMP_GAIN_COLOR} * min(grainScaleClamped, ${Sensitometry.GRAIN_SCALE_CAP}), 0.0, ${Sensitometry.GRAIN_AMP_CAP_COLOR});
            // v3.7: Real C-41/ECN-2 T-grain scans exhibit predominantly luminance grain (~70%) with
            // subdued dye-cloud chroma fluctuation (~22-38%, tapering in deep shadows) rather than
            // fully uncorrelated RGB confetti that mimics digital CMOS chroma noise.
            vec3 rawFluct = gain * (grainD - meanGrainD) * rayNorm;
            float lumaFluct = dot(rawFluct, vec3(0.2126, 0.7152, 0.0722));
            vec3 chromaFluct = rawFluct - vec3(lumaFluct);
            float chromaGrainKeep = mix(0.22, 0.38, smoothstep(0.08, 0.45, meanD));
            vec3 naturalFluct = vec3(lumaFluct) + chromaFluct * chromaGrainKeep;
            developedD = clamp(normD + amp * naturalFluct, vec3(0.0), vec3(1.0));
        }
    }

    // Stage 2: Light-table negative / slide inspection OR selected lab scanner / optical paper.
    vec3 outColor;
    float geScalar = ${Sensitometry.GAMMA_SCALE} * max(uPaperGamma * uPrintContrast, ${Sensitometry.PAPER_GAMMA_MIN});
    if (uHasSampledProfile == 1 && uIsReversal == 0) geScalar *= uPushScale;
    float crush = clamp(uBlackCrush, 0.0, 0.6);
    float roll = clamp(uScannerShoulder, 0.0, 1.0);
    float lift = clamp(uShadowLift, 0.0, 0.25);
    if (uIsReversal == 1) {
        // E-6 is a clear-base transparency: keep shadow detail and a small base fog lift.
        crush *= ${Sensitometry.REVERSAL_CRUSH_SCALE};
        lift = clamp(lift + ${Sensitometry.REVERSAL_BASE_LIFT}, 0.0, 0.25);
    }

    if (uViewAsNegative == 1) {
        if (uIsMonochrome == 1) {
            float physicalD = effDMin.r + developedD.r * (effDMax.r - effDMin.r) * 0.52;
            outColor = linearToSrgb(vec3(pow(10.0, -physicalD)) * vec3(0.97, 0.98, 1.00));
        } else {
            vec3 filmD = (uIsReversal == 1)
                ? (effDMin + (vec3(1.0) - developedD) * (effDMax - effDMin) * 0.46)
                : (effDMin + developedD * (effDMax - effDMin) * 0.44);
            outColor = linearToSrgb(pow(vec3(10.0), -filmD));
        }
    } else if (uHasPaperLut == 1) {
        outColor = linearToSrgb(lookupPaperLut(developedD));
    } else if (uIsMonochrome == 1) {
        float dMono = clamp(developedD.r, 0.0, 1.0);
        float dWhite = (uHasSampledProfile == 1)
            ? ((uIsReversal == 1) ? 0.0 : 1.0)
            : hdNormalizedDensity(vec3(1.0), effGamma).r;
        float p = densityToPrint(dMono, dWhite, effDMin.r, effDMax.r, geScalar, crush, roll, lift, uIsReversal);

        vec3 paperRgb = vec3(p) * uPaperWhite;
        paperRgb += uShadowSplit * (1.0 - p) * (1.0 - p) * p;
        paperRgb += uMidWarmth * 4.0 * p * (1.0 - p);
        outColor = linearToSrgb(paperRgb);
    } else {
        vec3 dWhite = (uHasSampledProfile == 1)
            ? ((uIsReversal == 1) ? vec3(0.0) : vec3(1.0))
            : hdNormalizedDensity(vec3(1.0), effGamma);
        // v0.41: spectral dye unmix in optical-density domain (replaces the v0.40 print-light
        // matrix + highlight fade); saturated highlights converge to paper white naturally.
        vec3 dUnmixed = dyeUnmixDensity(clamp(developedD, vec3(0.0), vec3(1.0)));
        vec3 p = densityToPrint(dUnmixed, dWhite, effDMin, effDMax, vec3(geScalar), crush, roll, lift, uIsReversal);
        p = max(uScannerMatrix * p, vec3(0.0));

        float luma = dot(p, vec3(0.2126, 0.7152, 0.0722));
        p *= uPaperWhite;
        float shadowMask = (1.0 - luma) * (1.0 - luma) * smoothstep(0.0, 0.12, luma);
        p += uShadowSplit * shadowMask;
        p += uMidWarmth * 4.0 * luma * (1.0 - luma);

        float newLuma = dot(p, vec3(0.2126, 0.7152, 0.0722));
        p = mix(vec3(newLuma), p, uDyeSaturation * uScannerSat);
        outColor = linearToSrgb(p);
    }

    fragColor = vec4(clamp(outColor, 0.0, 1.0), 1.0);
}
"""

    // Pure demosaiced linear RAW -> sRGB preview with zero film emulation, grain, halation, or LUT.
    const val RAW_ORIGINAL_FRAG = """#version 300 es
precision highp float;

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uRawLinearTex;
uniform vec4 uCropUvRect; // (minX, minY, spanX, spanY)

vec3 linearToSrgb(vec3 c) {
    vec3 x = clamp(c, 0.0, 1.0);
    vec3 lo = x * 12.92;
    vec3 hi = 1.055 * pow(max(x, vec3(0.0)), vec3(1.0 / 2.4)) - 0.055;
    return mix(lo, hi, step(vec3(0.0031308), x));
}

void main() {
    vec2 uv = uCropUvRect.xy + vUv * uCropUvRect.zw;
    vec3 lin = max(texture(uRawLinearTex, uv).rgb, vec3(0.0));
    fragColor = vec4(linearToSrgb(lin), 1.0);
}
"""
}
