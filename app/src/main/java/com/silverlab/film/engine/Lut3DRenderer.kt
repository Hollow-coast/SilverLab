package com.silverlab.film.engine

import android.opengl.GLES30
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * OpenGL ES 3.0 `sampler3D` Output LUT3D post-display-encoding renderer with exact
 * 6-tetrahedron tetrahedral interpolation in GLSL.
 *
 * Placement in SilverLab color pipeline (Phase 3):
 *   RAW scene-linear -> exposure / film balance / emulsion -> scanner/paper -> sRGB display encoding
 *   -> [Lut3DRenderer: sRGB in / sRGB out tetrahedral 3D LUT + optional latent dye-grain finish] -> output
 */
class Lut3DRenderer {
    private var program = 0
    private var lutTexId = 0
    private var uploadedKey: String? = null
    private var uploadedSize: Int = 0

    private var uInputTexLoc = -1
    private var uLut3dLoc = -1
    private var uLutSizeLoc = -1
    private var uStrengthLoc = -1
    private var uHasGrainMatLoc = -1
    private var uGrainMatLoc = -1
    private var uGrainAmtLoc = -1

    fun ensureInitialized(buildProgram: (String, String) -> Int) {
        if (program != 0) return
        program = buildProgram(FilmShaders.FULLSCREEN_VERT, OUTPUT_LUT3D_FRAG)
        uInputTexLoc = GLES30.glGetUniformLocation(program, "uInputTex")
        uLut3dLoc = GLES30.glGetUniformLocation(program, "uLut3d")
        uLutSizeLoc = GLES30.glGetUniformLocation(program, "uLutSize")
        uStrengthLoc = GLES30.glGetUniformLocation(program, "uStrength")
        uHasGrainMatLoc = GLES30.glGetUniformLocation(program, "uHasGrainMat")
        uGrainMatLoc = GLES30.glGetUniformLocation(program, "uGrainMat")
        uGrainAmtLoc = GLES30.glGetUniformLocation(program, "uGrainAmt")
    }

    fun uploadLutIfNeeded(cacheKey: String, lut: Lut3D) {
        if (lutTexId != 0 && uploadedKey == cacheKey) return
        if (lutTexId == 0) {
            val ids = IntArray(1)
            GLES30.glGenTextures(1, ids, 0)
            lutTexId = ids[0]
        }
        val rgba = lut.toRgbaRedFastest()
        val fb = ByteBuffer.allocateDirect(rgba.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .put(rgba)
        fb.position(0)

        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)

        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA16F,
            lut.size, lut.size, lut.size, 0,
            GLES30.GL_RGBA, GLES30.GL_FLOAT, fb
        )
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, 0)
        uploadedKey = cacheKey
        uploadedSize = lut.size
    }

    fun render(
        inputTexId: Int,
        targetFbo: Int,
        width: Int,
        height: Int,
        strength: Float,
        grainMatrix3x3: FloatArray?,
        grainAmount: Float,
        drawQuad: () -> Unit
    ) {
        val hasLut = lutTexId != 0 && uploadedSize >= 2 && strength > 0.0001f
        val hasGrain = grainMatrix3x3 != null && grainMatrix3x3.size == 9 && grainAmount > 0.001f
        if (program == 0 || (!hasLut && !hasGrain)) return
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, targetFbo)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glUseProgram(program)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inputTexId)
        GLES30.glUniform1i(uInputTexLoc, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, if (hasLut) lutTexId else 0)
        GLES30.glUniform1i(uLut3dLoc, 1)

        GLES30.glUniform1i(uLutSizeLoc, if (hasLut) uploadedSize else 0)
        GLES30.glUniform1f(uStrengthLoc, if (hasLut) strength.coerceIn(0f, 1f) else 0f)

        if (hasGrain) {
            GLES30.glUniform1i(uHasGrainMatLoc, 1)
            val gm = grainMatrix3x3!!
            val glMat = floatArrayOf(
                gm[0], gm[3], gm[6],
                gm[1], gm[4], gm[7],
                gm[2], gm[5], gm[8]
            )
            GLES30.glUniformMatrix3fv(uGrainMatLoc, 1, false, glMat, 0)
            GLES30.glUniform1f(uGrainAmtLoc, grainAmount)
        } else {
            GLES30.glUniform1i(uHasGrainMatLoc, 0)
            GLES30.glUniform1f(uGrainAmtLoc, 0f)
        }

        drawQuad()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, 0)
    }

    fun release() {
        if (lutTexId != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(lutTexId), 0)
            lutTexId = 0
        }
        if (program != 0) {
            GLES30.glDeleteProgram(program)
            program = 0
        }
        uploadedKey = null
        uploadedSize = 0
    }

    companion object {
        const val OUTPUT_LUT3D_FRAG = """#version 300 es
precision highp float;
precision highp int;
precision highp sampler3D;

uniform sampler2D uInputTex;
uniform sampler3D uLut3d;
uniform int uLutSize;
uniform float uStrength;
uniform int uHasGrainMat;
uniform mat3 uGrainMat;
uniform float uGrainAmt;

in vec2 vUv;
out vec4 fragColor;

uint pcgHash(uint v) {
    uint state = v * 747796405u + 2891336453u;
    uint word = ((state >> ((state >> 28u) + 4u)) ^ state) * 277803737u;
    return (word >> 22u) ^ word;
}

float hashUnit(uvec2 p, uint salt) {
    uint h = pcgHash(p.x ^ (pcgHash(p.y) + 0x9E3779B9u + salt));
    return float(h & 0x00FFFFFFu) * (1.0 / 16777216.0);
}

vec3 fetchLut(ivec3 c) {
    return texelFetch(uLut3d, c, 0).rgb;
}

/** Exact 6-tetrahedron tetrahedral interpolation on GLES 3.0 sampler3D. */
vec3 sampleTetrahedral(vec3 rgb) {
    float n1 = float(uLutSize - 1);
    vec3 p = clamp(rgb, vec3(0.0), vec3(1.0)) * n1;
    ivec3 c0 = clamp(ivec3(floor(p)), ivec3(0), ivec3(uLutSize - 1));
    ivec3 c1 = min(c0 + ivec3(1), ivec3(uLutSize - 1));
    vec3 f = p - vec3(c0);

    vec3 v000 = fetchLut(c0);
    vec3 v111 = fetchLut(c1);
    vec3 vA;
    vec3 vB;
    float w0, wA, wB, w1;

    if (f.r >= f.g) {
        if (f.g >= f.b) {
            vA = fetchLut(ivec3(c1.r, c0.g, c0.b));
            vB = fetchLut(ivec3(c1.r, c1.g, c0.b));
            w0 = 1.0 - f.r; wA = f.r - f.g; wB = f.g - f.b; w1 = f.b;
        } else if (f.r >= f.b) {
            vA = fetchLut(ivec3(c1.r, c0.g, c0.b));
            vB = fetchLut(ivec3(c1.r, c0.g, c1.b));
            w0 = 1.0 - f.r; wA = f.r - f.b; wB = f.b - f.g; w1 = f.g;
        } else {
            vA = fetchLut(ivec3(c0.r, c0.g, c1.b));
            vB = fetchLut(ivec3(c1.r, c0.g, c1.b));
            w0 = 1.0 - f.b; wA = f.b - f.r; wB = f.r - f.g; w1 = f.g;
        }
    } else {
        if (f.b > f.g) {
            vA = fetchLut(ivec3(c0.r, c0.g, c1.b));
            vB = fetchLut(ivec3(c0.r, c1.g, c1.b));
            w0 = 1.0 - f.b; wA = f.b - f.g; wB = f.g - f.r; w1 = f.r;
        } else if (f.b > f.r) {
            vA = fetchLut(ivec3(c0.r, c1.g, c0.b));
            vB = fetchLut(ivec3(c0.r, c1.g, c1.b));
            w0 = 1.0 - f.g; wA = f.g - f.b; wB = f.b - f.r; w1 = f.r;
        } else {
            vA = fetchLut(ivec3(c0.r, c1.g, c0.b));
            vB = fetchLut(ivec3(c1.r, c1.g, c0.b));
            w0 = 1.0 - f.g; wA = f.g - f.r; wB = f.r - f.b; w1 = f.b;
        }
    }
    return w0 * v000 + wA * vA + wB * vB + w1 * v111;
}

void main() {
    vec3 src = texture(uInputTex, vUv).rgb;
    vec3 outCol = src;
    if (uStrength > 0.0001 && uLutSize >= 2) {
        vec3 mapped = sampleTetrahedral(src);
        outCol = mix(src, mapped, uStrength);
    }

    // Optional latent dye-noise table finish (zero-mean Gaussian dye perturbation -> output RGB)
    if (uHasGrainMat == 1) {
        uvec2 pix = uvec2(gl_FragCoord.xy);
        vec3 n = vec3(
            (hashUnit(pix, 11u) + hashUnit(pix, 23u) - 1.0),
            (hashUnit(pix, 37u) + hashUnit(pix, 53u) - 1.0),
            (hashUnit(pix, 71u) + hashUnit(pix, 89u) - 1.0)
        );
        vec3 delta = (uGrainMat * n) * uGrainAmt;
        outCol = clamp(outCol + delta, vec3(0.0), vec3(1.0));
    }

    fragColor = vec4(clamp(outCol, vec3(0.0), vec3(1.0)), 1.0);
}
"""
    }
}
