package com.silverlab.film.engine

object FilmShaders {

    // Inverse virtual film extent. Keep native-size arithmetic order,
    // but take the same pre-resize-oriented dimensions used by RMS48.
    const val CONSERVATIVE_OPTICAL_GEOMETRY = """
vec2 slOpticalUvPerUm(vec2 orientedSourceRaster, float formatScale) {
    return (1.0 / orientedSourceRaster) *
        (min(orientedSourceRaster.x, orientedSourceRaster.y) / (24000.0 * max(formatScale, 0.25)));
}
"""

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
    private const val BAYER_HEADER = """#version 300 es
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
"""

    private const val BAYER_FETCH = """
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
"""

    private const val BAYER_PHASE_BLACK = """    float denom = max(uWhiteLevel - bl, 1.0);
    return max((float(rawVal) - bl) / denom, 0.0);
"""

    private const val BAYER_AFTER_FETCH = """}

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

    // The usual Bayer and nonzero black-delta programs stay byte-identical.
    const val DEMOSAIC_BAYER_FRAG = BAYER_HEADER + BAYER_FETCH + BAYER_PHASE_BLACK + BAYER_AFTER_FETCH

    private const val BAYER_DNG_BLACK_UNIFORMS = """
uniform highp sampler2D uDngBlackDeltas;
uniform highp float uDngWhiteSpan;
"""

    private const val BAYER_DNG_BLACK = """    float deltaH = texelFetch(uDngBlackDeltas, ivec2(c.x, 0), 0).r;
    float deltaV = texelFetch(uDngBlackDeltas, ivec2(c.y, 1), 0).r;
    float signal = ((float(rawVal) - bl) - deltaH) - deltaV;
    return clamp(signal / uDngWhiteSpan, 0.0, 1.0);
"""

    internal const val DEMOSAIC_DNG_BLACK_FRAG =
        BAYER_HEADER + BAYER_DNG_BLACK_UNIFORMS + BAYER_FETCH + BAYER_DNG_BLACK + BAYER_AFTER_FETCH

    // Explicit, phase-varying BlackLevel with no nonzero H/V needs no correction texture.
    private const val BAYER_DNG_PHASE_SPAN_UNIFORMS = """
uniform highp float uDngWhiteSpan;
uniform highp vec4 uDngBlackRemainder;
"""

    private const val BAYER_DNG_PHASE_SPAN = """    float signal = (float(rawVal) - bl) - uDngBlackRemainder[phase];
    return clamp(signal / uDngWhiteSpan, 0.0, 1.0);
"""

    internal const val DEMOSAIC_DNG_PHASE_SPAN_FRAG =
        BAYER_HEADER + BAYER_DNG_PHASE_SPAN_UNIFORMS + BAYER_FETCH + BAYER_DNG_PHASE_SPAN + BAYER_AFTER_FETCH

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
uniform vec2 uSensorNoise;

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
    // Delta-method standard deviation in the filter's sqrt domain.
    if (any(greaterThan(uSensorNoise, vec2(0.0)))) {
        float x = clamp(yCenter*yCenter, 0.0001, 1.0);
        float sigma = 0.5 * sqrt(uSensorNoise.x + uSensorNoise.y / x);
        shadowBoost *= clamp(sigma / 0.015, 0.2, 1.5);
    }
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
     * The shared grain field is indexed in film coordinates and integrated over a pixel.
     * The analytic trace subtracts an approximate expectation. HP5 +2 uses a scan-derived
     * second-order model with explicit density units. Neither guarantees zero bias at clipping.
     *  - Film-balance gains from the RAW scene illuminant vs the stock's datasheet balance CCT are
     *    applied before the spectral matrix and H&D curve, attenuated by scanner auto-white-balance.
     */
    private val D76_GLSL = checkNotNull(FilmShaders::class.java.getResourceAsStream("/silverlab/d76.glsl"))
        .bufferedReader().use { it.readText() }
    private val OPTICS_GLSL = checkNotNull(FilmShaders::class.java.getResourceAsStream("/silverlab/optics.glsl"))
        .bufferedReader().use { it.readText() }

    private val GRAIN_GLSL = checkNotNull(FilmShaders::class.java.getResourceAsStream("/silverlab/grain.glsl"))
        .bufferedReader().use { it.readText() }

    val SILVER_EMULSION_FRAG = """#version 300 es
precision highp float;
precision highp int;

uniform sampler2D uTurbidTex;    // Pass 2.5 depth-scattered RGB + alpha=chemical field
uniform sampler2D uHalationTex;  // Pass 2B base reflection map
uniform highp sampler2D uCurveLut;   // v3.4: 1D sampled-profile LUT (512x4 RGBA16F, NEAREST)
uniform highp sampler3D uPaperLutC1; // v3.4: C1 LUT, density above base -> paper log exposure
uniform highp sampler3D uPaperLutC2; // v3.4: C2 LUT, paper log exposure -> linear print RGB
uniform vec2 uFullFilmSize;
uniform vec2 uOpticalSourceRaster;
uniform vec2 uViewportSize;      // current band viewport (renderW, bandH)
uniform vec2 uOutputSize;        // full output render size (renderW, renderH)
uniform vec4 uCropRect;
uniform int uMonteCarloSamples;  // 2 = fast preview, 16..24 = full stochastic grain pass

// Development & Chemistry controls
uniform float uExposureEv;
uniform vec3 uFilmBalance;       // film-balance gains vs estimated scene illuminant
uniform float uChemicalPush;
uniform float uD76Minutes; // zero selects the unchanged legacy chemistry
uniform highp sampler2D uD76Linear;
uniform float uGrainScale;
uniform float uFormatScale;      // gate short side / 24 mm; larger gates show finer grain
uniform float uHalationScale;
uniform int uConservativeOptics;
uniform float uPrintContrast;
uniform mat3 uScanNetD;
uniform int uInspectD65;
uniform int uUse81;
uniform int uUseDyes;
uniform int uSpectralPrint;
uniform highp sampler2D uDyeTex;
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
uniform vec3 uCurveMin, uCurveMax, uPaperMidLogE;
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
uniform int uHasVkGrainDir; // Vulkan density residual at output resolution
uniform highp sampler2D uVkGrainDirTex;

in vec2 vUv;
out vec4 fragColor;

const float SHOULDER_KNEE = ${Sensitometry.SHOULDER_KNEE}; // shared with Sensitometry (F-06)
uniform vec4 uGrainGrid;
uniform vec4 uGrainModel;
uniform highp vec4 uRms48Phases[8];
uniform int uRms48PhaseVersion;
uniform int uDensityOnly;
$GRAIN_GLSL
$OPTICS_GLSL
$D76_GLSL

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
 * Negative push/pull scales log H around H=1. Slides scale normalized density.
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

float sampledNegativeDensity(float H, int row) {
    return sampledCurveRaw(pow(max(H, 0.0), uPushScale), row);
}

/** v0.40.0: calibrated optical paper/print stage: C1 (physical density above base -> paper log
 *  exposure + enlarger CMY printer-light bias) then C2 (paper log exposure -> linear print RGB).
 *  SLL1 cubes store Blue on the fastest axis (u) and Red on the slowest axis (w), so we sample .bgr. */
vec3 transmittedLight(vec3 amount) {
    vec3 light = vec3(0.0);
    for (int i = 0; i < 81; ++i) {
        vec4 spectrum = texelFetch(uDyeTex, ivec2(i,0), 0);
        float D = max(spectrum.a + dot(spectrum.rgb, amount), 0.0);
        light += texelFetch(uDyeTex, ivec2(i,1), 0).rgb * pow(10.0, -D);
    }
    return light;
}

vec3 lookupPaperLut(vec3 developedDensity) {
    vec3 aboveBase = clamp(developedDensity, vec3(0.0), vec3(1.0)) * uPaperDensityScale;
    vec3 t1 = clamp((aboveBase - uC1InLo) / max(uC1InHi - uC1InLo, vec3(1e-6)), vec3(0.0), vec3(1.0));
    t1 = (t1 * (uC1N - 1.0) + 0.5) / max(uC1N, 1.0);
    // Optical integration replaces C1. Receiver gains already include mid-grey timing.
    vec3 offset = uSpectralPrint == 1
        ? log(max(transmittedLight(aboveBase), vec3(1e-12))) / log(10.0)
        : texture(uPaperLutC1, t1.bgr).rgb + uPaperPrinterBias - uPaperMidLogE;
    vec3 logE = uPaperMidLogE + uPrintContrast * offset;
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
            : vec3(sampledNegativeDensity(H.r, 0), sampledNegativeDensity(H.g, 1), sampledNegativeDensity(H.b, 2));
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

$CONSERVATIVE_OPTICAL_GEOMETRY

void main() {
    vec2 filmUvBase = clamp(uCropRect.xy + vUv * uCropRect.zw, vec2(0.0), vec2(1.0));

    // Reference negative only: scene-linear RGB -> absolute visual D -> transmission.
    // Do not apply scanner/emulsion heuristics, legacy push or grain a second time.
    if (uD76Minutes > 0.0) {
        float d = slD76DensityFromLinear(texture(uD76Linear,filmUvBase).rgb,uExposureEv,uD76Minutes);
        fragColor = vec4(uDensityOnly == 1 ? vec3(d) : linearToSrgb(vec3(pow(10.0,-d))),1.0);
        return;
    }

    // Exposure = light reaching the film only. Push/pull acts in the developer tank (gamma, Dmin,
    // Dmax, grain) and no longer adds exposure stops (B-09).
    float expMult = exp2(uExposureEv);

    // Developer tank chemistry modifications
    vec3 effGamma = uGamma * max(1.0 + ${Sensitometry.PUSH_GAMMA_PER_STOP} * uChemicalPush, ${Sensitometry.PUSH_GAMMA_MIN_SCALE});
    vec3 effDMin = uDMin + vec3(${Sensitometry.PUSH_DMIN_PER_STOP} * max(uChemicalPush, 0.0));
    vec3 effDMax = uDMax + vec3(${Sensitometry.PUSH_DMAX_PER_STOP} * uChemicalPush);

    // Sample depth-scattered emulsion exposure + chemical activity field (alpha).
    // v0.40.0: physical micron-anchored MTF (13.5 um red scattering relative to 24mm * uFormatScale
    // film gate short side), so 35mm / 6x6 / 4x5 and Preview / 4096px Export share identical sharpness.
    float shortSide = min(uFullFilmSize.x, uFullFilmSize.y);
    float formatScale = max(uFormatScale, 0.25);
    float mtfScale = (shortSide / (24000.0 * formatScale)) * 13.5;
    vec2 filmTexel = 1.0 / max(uFullFilmSize, vec2(1.0));
    vec4 turbidCenter = sampleEmulsionTurbidity(uTurbidTex, filmUvBase, filmTexel, mtfScale);
    vec3 linScattered = turbidCenter.rgb * expMult;
    if (uConservativeOptics == 1) {
        vec2 uvPerUm = slOpticalUvPerUm(uOpticalSourceRaster, formatScale);
        linScattered = slOpticalTransfer(uTurbidTex,filmUvBase,uvPerUm,uHalationTint,
            uHalationStrength*uHalationScale)*expMult;
    }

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
    if (uConservativeOptics == 0) {
    vec3 halationGlow = texture(uHalationTex, filmUvBase).rgb * uHalationTint * uHalationStrength * uHalationScale * 0.90;
    vec3 coreWarmth = halationGlow.rrr * vec3(0.0, 0.22, 0.08) * smoothstep(0.9, 2.5, centerLuma);
    lin += halationGlow + coreWarmth;
    }

    // Film balance: a tungsten stock shot in daylight keeps its blue sensitivity, a daylight stock
    // shot under tungsten keeps its warm cast, attenuated by the lab scanner's auto-white-balance.
    lin = max(lin * uFilmBalance, vec3(0.0));

    vec3 normD;
    if (uIsMonochrome == 1) {
        vec3 weights = vec3(uSpectralMatrix[0][0], uSpectralMatrix[1][0], uSpectralMatrix[2][0]);
        float H = max(dot(lin, weights), 0.0);
        normD = vec3(emulsionLayerDensity(vec3(H), effGamma).r);
    } else {
        vec3 specLin = uUse81 == 1 ? lin : mix(lin, spectralEmulsionExposure(lin), ${Sensitometry.SPECTRAL_MIX});
        vec3 H = max(uSpectralMatrix * specLin, vec3(0.0));
        normD = emulsionLayerDensity(H, effGamma);
        normD = emulsionLayerDensity(interlayerInhibitedExposure(H, normD, uDirStrength), effGamma);
    }
    if (uDensityOnly == 1) {
        fragColor = vec4(grainInput(normD), 1.0);
        return;
    }
    vec3 developedD = normD;
    if (uGrainModel.x > 0.0) {
        vec3 delta;
        if (uHasVkGrainDir == 1) {
            delta = texelFetch(uVkGrainDirTex, ivec2(gl_FragCoord.xy), 0).rgb;
        } else {
            // Leave the legacy path and its ABI intact for every other mode.
            if (uRms48PhaseVersion == 1 && uGrainModel.w == -3.0) {
                delta = grainResidual(grainDeltaWithPhase(grainInput(normD), gl_FragCoord.xy,
                    uGrainGrid, uGrainModel, uMonteCarloSamples, uIsMonochrome == 1, uRms48PhaseVersion, uRms48Phases));
            } else {
                delta = grainResidual(grainDelta(grainInput(normD), gl_FragCoord.xy,
                    uGrainGrid, uGrainModel, uMonteCarloSamples, uIsMonochrome == 1));
            }
        }
        developedD = clamp(normD + delta, vec3(0.0), vec3(1.0));
    }

    // Stage 2: Light-table negative / slide inspection OR selected lab scanner / optical paper.
    vec3 outColor;
    float geScalar = ${Sensitometry.GAMMA_SCALE} * max(uPaperGamma * uPrintContrast, ${Sensitometry.PAPER_GAMMA_MIN});
    float crush = clamp(uBlackCrush, 0.0, 0.6);
    float roll = clamp(uScannerShoulder, 0.0, 1.0);
    float lift = clamp(uShadowLift, 0.0, 0.25);
    if (uIsReversal == 1) {
        // E-6 is a clear-base transparency: keep shadow detail and a small base fog lift.
        crush *= ${Sensitometry.REVERSAL_CRUSH_SCALE};
        lift = clamp(lift + ${Sensitometry.REVERSAL_BASE_LIFT}, 0.0, 0.25);
    }

    if (uViewAsNegative == 1) {
        vec3 lo = effDMin;
        vec3 hi = effDMax;
        if (uHasSampledProfile == 1) {
            lo += uCurveMin - uDMin;
            hi += uCurveMax - uDMax;
        }
        vec3 dye = developedD;
        if (uIsReversal == 1) dye = vec3(1.0) - dye;
        vec3 filmD = mix(lo, hi, dye);
        if (uIsMonochrome == 1) filmD = filmD.rrr;
        if (uUseDyes == 1) {
            // Net channel densities approximate dye amounts. Add base exactly once.
            vec3 amount = max(filmD - lo, vec3(0.0));
            vec3 xyz = transmittedLight(amount);
            vec3 rgb = mat3(3.2404542,-0.9692660,0.0556434,
                           -1.5371385,1.8760108,-0.2040259,
                           -0.4985314,0.0415560,1.0572252) * xyz;
            outColor = linearToSrgb(max(rgb, vec3(0.0)));
        } else if (uInspectD65 == 1) {
            vec3 t = pow(vec3(10.0), -(uScanNetD * (filmD - lo)));
            // Linear Rec.2020 transmission -> linear display sRGB, D65 white.
            outColor = linearToSrgb(mat3(1.660491,-0.124550,-0.018151,
                -0.587641,1.132900,-0.100579, -0.072850,-0.008349,1.118730) * t);
        } else {
            outColor = linearToSrgb(pow(vec3(10.0), -filmD));
        }
    } else if (uHasPaperLut == 1) {
        outColor = linearToSrgb(lookupPaperLut(developedD));
    } else if (uIsMonochrome == 1) {
        float printD = developedD.r;
        if (uHasSampledProfile == 1 && uIsReversal == 0) printD /= max(uDWhiteRaw.r, 1e-4);
        float dMono = clamp(printD, 0.0, 1.0);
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
        vec3 printD = developedD;
        if (uHasSampledProfile == 1 && uIsReversal == 0) printD /= max(uDWhiteRaw, 1e-4);
        vec3 dUnmixed = dyeUnmixDensity(clamp(printD, vec3(0.0), vec3(1.0)));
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
