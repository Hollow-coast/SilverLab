package com.silverlab.film.ui

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import com.silverlab.film.engine.DevelopmentSettings
import com.silverlab.film.engine.FilmProfileData
import com.silverlab.film.engine.FilmProfileRepository
import com.silverlab.film.engine.LabRecipes
import com.silverlab.film.engine.LatentProfileRepository
import com.silverlab.film.engine.Lut3D
import com.silverlab.film.engine.Lut3DRepository
import com.silverlab.film.engine.LutCube
import com.silverlab.film.engine.PaperLutPair
import com.silverlab.film.engine.PaperLutRepository
import com.silverlab.film.engine.ProfileCurveLut
import com.silverlab.film.engine.Sensitometry
import com.silverlab.film.raw.ColorScience
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Real-time OpenGL ES 3.0 analog film viewfinder (v3.3).
 * Mirrors the Darkroom density-domain tone pipeline:
 *  - H&D curve -> densityToPrint (Dmin/Dmax in diffuse density, reversal branch, exponential shoulder,
 *    black crush, shadow lift) -> scanner/paper matrix and split-toning.
 *  - Tank push/pull changes gamma/Dmin/Dmax only (never adds exposure).
 *  - F-03: scene CCT is supplied live from the camera's AWB gains (COLOR_CORRECTION_GAINS)
 *    instead of being fixed at 5500 K, and the preview supports light-table negative inspection.
 *  - F-06: all sensitometric constants are interpolated from [Sensitometry] (single source of
 *    truth with the Darkroom shader and JVM reference); grain amplitude comes from
 *    [Sensitometry.grainAmplitude].
 *  - Live preview approximations (documented, because the preview texture is an already demosaiced,
 *    AWB-neutralised 8-bit OES frame rather than the raw Bayer plane): depth turbidity is a
 *    single-ring 4-neighbour approximation instead of the 3-ring PSF; canonical chroma denoise
 *    runs on raw linear data and is intentionally not applied to the preview; halation uses an
 *    8-tap wide halo instead of extract + separable Gaussian but shares threshold/weight/tint/scale;
 *    grain is hashed per pixel instead of Monte-Carlo Boolean Poisson crystals.
 *  - Compile/link errors are reported through [onShaderError] instead of a silent black frame.
 */
class GlViewfinderView(
    context: Context,
    private val onSurfaceReady: (SurfaceTexture) -> Unit,
    private val onHistogramUpdate: (FloatArray) -> Unit,
    private val onShaderError: (String?) -> Unit = {},
    /** v0.39.2: median output luminance (sRGB 0..1) of the film live preview, used to match the
     * Darkroom render of the captured RAW to what the user saw before pressing the shutter. */
    private val onPreviewLumaUpdate: (Float) -> Unit = {}
) : GLSurfaceView(context), GLSurfaceView.Renderer {

    @Volatile var liveFilmEnabled: Boolean = true
    @Volatile var focusPeakingEnabled: Boolean = false
    @Volatile var histogramEnabled: Boolean = true
    @Volatile var devSettings: DevelopmentSettings = LabRecipes.PORTRA_DAYLIGHT_GOLD.settings
    /** Scene illuminant CCT estimated from the live camera AWB gains (5500 K fallback). */
    @Volatile var sceneCct: Int = 5500

    private var oesTexId = 0
    private var surfaceTexture: SurfaceTexture? = null
    private val stMatrix = FloatArray(16)
    @Volatile private var frameAvailable = false

    private var program = 0
    private var vao = 0
    private var vbo = 0
    private var vpWidth = 1
    private var vpHeight = 1
    private var frameCounter = 0
    private val uniformLocs = HashMap<String, Int>()

    // v3.4: sampled-profile 1D curve LUT + optional sampled paper LUT stage
    private var curveLutTex = 0
    private var curveLutProfileId: String? = null
    private var paperLutKey: String? = null
    private var paperTexC1 = 0
    private var paperTexC2 = 0
    private var paperLutN1 = 0
    private var paperLutN2 = 0

    // v3.6: live post-sRGB Output 3D LUT preview (MIT _sl / CC BY-SA _sk / 7-EV latent)
    private var outputLutTex = 0
    private var outputLutKey: String? = null
    private var outputLutSize = 0

    private var histFbo = 0
    private var histTex = 0
    private val histPixels = ByteBuffer.allocateDirect(64 * 64 * 4).order(ByteOrder.nativeOrder())

    init {
        setEGLContextClientVersion(3)
        setRenderer(this)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        val renderer = GLES30.glGetString(GLES30.GL_RENDERER) ?: "Unknown GLES"
        val version = GLES30.glGetString(GLES30.GL_VERSION) ?: ""
        com.silverlab.film.debug.DebugLogExporter.gpuRendererInfo =
            if (version.isNotBlank()) "$renderer ($version)" else renderer
        // A new EGL context invalidates previously created LUT textures; rebuild them lazily.
        curveLutTex = 0
        curveLutProfileId = null
        paperLutKey = null
        paperTexC1 = 0
        paperTexC2 = 0
        paperLutN1 = 0
        paperLutN2 = 0
        outputLutTex = 0
        outputLutKey = null
        outputLutSize = 0
        val texIds = IntArray(1)
        GLES30.glGenTextures(1, texIds, 0)
        oesTexId = texIds[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        uniformLocs.clear()
        program = compileViewfinderProgram()
        setupQuad()
        setupHistFbo()

        val st = SurfaceTexture(oesTexId)
        st.setOnFrameAvailableListener {
            frameAvailable = true
            requestRender()
        }
        surfaceTexture = st
        post { onSurfaceReady(st) }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        vpWidth = width.coerceAtLeast(1)
        vpHeight = height.coerceAtLeast(1)
    }

    override fun onDrawFrame(gl: GL10?) {
        val st = surfaceTexture ?: return
        if (frameAvailable) {
            frameAvailable = false
            try {
                st.updateTexImage()
                st.getTransformMatrix(stMatrix)
            } catch (_: Exception) {
                return
            }
        }
        if (program == 0) return

        val ds = devSettings

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, vpWidth, vpHeight)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        drawViewfinderPass(ds, vpWidth, vpHeight, allowPeaking = focusPeakingEnabled)

        frameCounter++
        if (frameCounter % 6 == 0) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, histFbo)
            GLES30.glViewport(0, 0, 64, 64)
            drawViewfinderPass(ds, 64, 64, allowPeaking = false)
            histPixels.rewind()
            GLES30.glReadPixels(0, 0, 64, 64, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, histPixels)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

            val bins = FloatArray(32)
            histPixels.rewind()
            for (i in 0 until 64 * 64) {
                val r = histPixels.get().toInt() and 0xFF
                val g = histPixels.get().toInt() and 0xFF
                val b = histPixels.get().toInt() and 0xFF
                histPixels.get()
                val lum = (r * 54 + g * 183 + b * 19) shr 8
                val bin = (lum * 31) / 255
                bins[bin] += 1f
            }
            val total = bins.sum().coerceAtLeast(1f)
            var acc = 0f
            var medianBin = 0
            for (i in bins.indices) {
                acc += bins[i]
                if (acc >= total * 0.5f) { medianBin = i; break }
            }
            val medianSrgb = (medianBin + 0.5f) / bins.size
            val maxVal = (bins.maxOrNull() ?: 1f).coerceAtLeast(1f)
            for (b in bins.indices) bins[b] /= maxVal
            post {
                onHistogramUpdate(bins)
                onPreviewLumaUpdate(medianSrgb)
            }
        }
    }

    private fun loc(name: String): Int = uniformLocs.getOrPut(name) {
        GLES30.glGetUniformLocation(program, name)
    }

    private fun ensureCurveLut(profile: FilmProfileData?): Boolean {
        if (profile == null) {
            if (curveLutTex == 0) {
                val ids = IntArray(1)
                GLES30.glGenTextures(1, ids, 0)
                curveLutTex = ids[0]
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, curveLutTex)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
                val zeros = FloatArray(ProfileCurveLut.WIDTH * ProfileCurveLut.ROWS * 4)
                val fb = ByteBuffer.allocateDirect(zeros.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(zeros)
                fb.position(0)
                GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F,
                    ProfileCurveLut.WIDTH, ProfileCurveLut.ROWS, 0, GLES30.GL_RGBA, GLES30.GL_FLOAT, fb)
            }
            return false
        }
        if (curveLutTex != 0 && curveLutProfileId == profile.id) return true
        if (curveLutTex == 0) {
            val ids = IntArray(1)
            GLES30.glGenTextures(1, ids, 0)
            curveLutTex = ids[0]
        }
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, curveLutTex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        val lut = ProfileCurveLut.build(profile)
        val fb = ByteBuffer.allocateDirect(lut.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(lut)
        fb.position(0)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F,
            ProfileCurveLut.WIDTH, ProfileCurveLut.ROWS, 0, GLES30.GL_RGBA, GLES30.GL_FLOAT, fb)
        curveLutProfileId = profile.id
        return true
    }

    private fun uploadLut3D(cube: LutCube): Int {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, ids[0])
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        val fb = ByteBuffer.allocateDirect(cube.rgba.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(cube.rgba)
        fb.position(0)
        GLES30.glTexImage3D(GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA16F,
            cube.n, cube.n, cube.n, 0, GLES30.GL_RGBA, GLES30.GL_FLOAT, fb)
        return ids[0]
    }

    private fun ensurePaperLut(pair: PaperLutPair?): Boolean {
        if (pair == null) return false
        val key = "${pair.stockId}:${pair.c1.n}:${pair.c2.n}"
        if (paperLutKey == key && paperTexC1 != 0 && paperTexC2 != 0) return true
        if (paperTexC1 != 0 || paperTexC2 != 0) {
            val ids = intArrayOf(paperTexC1, paperTexC2).filter { it != 0 }.toIntArray()
            GLES30.glDeleteTextures(ids.size, ids, 0)
            paperTexC1 = 0
            paperTexC2 = 0
        }
        paperTexC1 = uploadLut3D(pair.c1)
        paperTexC2 = uploadLut3D(pair.c2)
        paperLutN1 = pair.c1.n
        paperLutN2 = pair.c2.n
        paperLutKey = key
        return true
    }

    private fun ensureOutputLut(ds: DevelopmentSettings): Boolean {
        if (ds.viewAsNegative) return false
        val lutId = ds.outputLutId ?: return false
        var lut: Lut3D? = null
        var key: String? = null
        if (lutId.startsWith("latent:")) {
            val lp = LatentProfileRepository.profileForId(lutId.removePrefix("latent:"))
            if (lp != null) {
                val ev = ds.exposureEv
                lut = lp.lutAtEv(ev)
                key = "latent:${lp.id}:$ev"
            }
        } else {
            lut = Lut3DRepository.lutForId(lutId)
            if (lut != null) key = "olut:$lutId"
        }
        if (lut == null || key == null) return false
        if (outputLutTex != 0 && outputLutKey == key) return true
        if (outputLutTex == 0) {
            val ids = IntArray(1)
            GLES30.glGenTextures(1, ids, 0)
            outputLutTex = ids[0]
        }
        val rgba = lut.toRgbaRedFastest()
        val fb = ByteBuffer.allocateDirect(rgba.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().put(rgba)
        fb.position(0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, outputLutTex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA16F,
            lut.size, lut.size, lut.size, 0, GLES30.GL_RGBA, GLES30.GL_FLOAT, fb
        )
        outputLutKey = key
        outputLutSize = lut.size
        return true
    }

    private fun drawViewfinderPass(ds: DevelopmentSettings, w: Int, h: Int, allowPeaking: Boolean) {
        val s = ds.stock
        val sc = ds.scanner
        val filmBalance = ColorScience.filmBalanceGains(sceneCct, s.balanceCct, ds.scannerWb)

        GLES30.glUseProgram(program)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)

        GLES30.glUniform1i(loc("uCamTex"), 0)
        GLES30.glUniformMatrix4fv(loc("uTexMatrix"), 1, false, stMatrix, 0)
        GLES30.glUniform2f(loc("uTexelSize"), 1f / w.toFloat(), 1f / h.toFloat())
        GLES30.glUniform1i(loc("uLiveFilm"), if (liveFilmEnabled) 1 else 0)
        GLES30.glUniform1i(loc("uFocusPeaking"), if (allowPeaking) 1 else 0)

        // Sensitometric & scanner uniforms matching the Darkroom emulsion pass
        GLES30.glUniform1i(loc("uIsMono"), if (s.isMonochrome) 1 else 0)
        GLES30.glUniform1i(loc("uIsReversal"), if (s.isReversal) 1 else 0)
        GLES30.glUniform1f(loc("uExposureEv"), ds.exposureEv)
        GLES30.glUniform3f(loc("uFilmBalance"), filmBalance[0], filmBalance[1], filmBalance[2])
        GLES30.glUniform1f(loc("uChemicalPush"), ds.chemicalPushStops)
        GLES30.glUniform3f(loc("uGamma"), s.gammaR, s.gammaG, s.gammaB)
        GLES30.glUniform3f(loc("uDMin"), s.dMinR, s.dMinG, s.dMinB)
        GLES30.glUniform3f(loc("uDMax"), s.dMaxR, s.dMaxG, s.dMaxB)
        GLES30.glUniform1f(loc("uToeSoftness"), s.toeSoftness)
        GLES30.glUniform1f(loc("uShoulderSoftness"), s.shoulderSoftness)
        GLES30.glUniform1f(loc("uDirStrength"), s.dirCouplerStrength)

        GLES30.glUniform1f(loc("uHalationStrength"), s.halationStrength * ds.halationScale)
        GLES30.glUniform1f(loc("uHalationThreshold"), s.halationThreshold)
        GLES30.glUniform3f(loc("uHalationTint"), s.halationTintR, s.halationTintG, s.halationTintB)

        GLES30.glUniform1f(loc("uPaperGamma"), sc.paperGamma)
        GLES30.glUniform1f(loc("uPrintContrast"), ds.printContrast)
        GLES30.glUniform1f(loc("uBlackCrush"), sc.blackPointCrush)
        GLES30.glUniform1f(loc("uShadowLift"), sc.shadowLift)
        GLES30.glUniform1f(loc("uScannerShoulder"), sc.shoulderRoll)
        GLES30.glUniform3f(loc("uPaperWhite"), sc.paperWhiteR, sc.paperWhiteG, sc.paperWhiteB)
        GLES30.glUniform3f(loc("uShadowSplit"), sc.shadowSplitR, sc.shadowSplitG, sc.shadowSplitB)
        GLES30.glUniform3f(loc("uMidWarmth"), sc.midtoneWarmthR, sc.midtoneWarmthG, sc.midtoneWarmthB)
        GLES30.glUniform1f(loc("uSat"), s.dyeSaturation * sc.saturationBoost)
        // F-06: shared density-domain grain amplitude (no duplicated hardcoded gain/cap here).
        GLES30.glUniform1f(loc("uGrain"), Sensitometry.grainAmplitude(s, ds.grainScale))
        GLES30.glUniform1i(loc("uViewAsNegative"), if (ds.viewAsNegative) 1 else 0)

        GLES30.glUniformMatrix3fv(loc("uSpectralMat"), 1, false, toGlMat3(s.spectralMatrix), 0)
        GLES30.glUniformMatrix3fv(loc("uScannerMat"), 1, false, toGlMat3(sc.colorMatrix), 0)

        // v3.4: sampled film profile (1D curve LUT) + optional sampled paper LUT stage
        val profile = FilmProfileRepository.profileFor(s)
        val hasSampled = ensureCurveLut(profile)
        val scan = com.silverlab.film.engine.ScanCalibration.matrix(ds, profile)
        GLES30.glUniform1i(loc("uInspectD65"), if (scan != null) 1 else 0)
        if (scan != null) GLES30.glUniformMatrix3fv(loc("uScanNetD"), 1, false, toGlMat3(scan), 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, curveLutTex)
        GLES30.glUniform1i(loc("uCurveLut"), 2)
        GLES30.glUniform1i(loc("uHasSampledProfile"), if (hasSampled) 1 else 0)
        val pushScale = ProfileCurveLut.pushScale(ds.chemicalPushStops)
        GLES30.glUniform1f(loc("uPushScale"), pushScale)
        if (hasSampled && profile != null) {
            val wv = profile.whiteNormalizedDensity()
            GLES30.glUniform3f(loc("uDWhiteRaw"), wv[0], wv[1], wv[2])
            GLES30.glUniform3fv(loc("uCurveMin"), 1, FloatArray(3) { profile.curveForChannel(it).densityMin }, 0)
            GLES30.glUniform3fv(loc("uCurveMax"), 1, FloatArray(3) { profile.curveForChannel(it).densityMax }, 0)
        } else {
            GLES30.glUniform3f(loc("uDWhiteRaw"), 0f, 0f, 0f)
        }
        val pair = if (ds.viewAsNegative) null else PaperLutRepository.renderPairFor(s, sc)
        val hasPaperLut = ensurePaperLut(pair)
        GLES30.glUniform1i(loc("uHasPaperLut"), if (hasPaperLut) 1 else 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, paperTexC1)
        GLES30.glUniform1i(loc("uPaperLutC1"), 3)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE4)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, paperTexC2)
        GLES30.glUniform1i(loc("uPaperLutC2"), 4)
        if (hasPaperLut && pair != null) {
            val c1 = pair.c1
            val c2 = pair.c2
            val cal = pair.computeEnlargerCalibration(profile)
            GLES30.glUniform3f(loc("uC1InLo"), c1.inLo[0], c1.inLo[1], c1.inLo[2])
            GLES30.glUniform3f(loc("uC1InHi"), c1.inHi[0], c1.inHi[1], c1.inHi[2])
            GLES30.glUniform3f(loc("uC2InLo"), c2.inLo[0], c2.inLo[1], c2.inLo[2])
            GLES30.glUniform3f(loc("uC2InHi"), c2.inHi[0], c2.inHi[1], c2.inHi[2])
            GLES30.glUniform1f(loc("uC1N"), paperLutN1.toFloat())
            GLES30.glUniform1f(loc("uC2N"), paperLutN2.toFloat())
            GLES30.glUniform3f(loc("uPaperDensityScale"), cal.densityScale[0], cal.densityScale[1], cal.densityScale[2])
            GLES30.glUniform3f(loc("uPaperPrinterBias"), cal.printerBias[0], cal.printerBias[1], cal.printerBias[2])
            GLES30.glUniform3fv(loc("uPaperMidLogE"), 1, cal.midLogE, 0)
            GLES30.glUniform3f(loc("uPaperFloor"), cal.paperFloor[0], cal.paperFloor[1], cal.paperFloor[2])
        }

        // v3.6: live post-sRGB Output 3D LUT preview
        val hasOutputLut = ensureOutputLut(ds)
        GLES30.glUniform1i(loc("uHasOutputLut"), if (hasOutputLut) 1 else 0)
        GLES30.glUniform1i(loc("uOutputLutSize"), if (hasOutputLut) outputLutSize else 0)
        GLES30.glUniform1i(loc("uVintageLens"), if (ds.vintageLensEnabled) 1 else 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE5)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, if (hasOutputLut) outputLutTex else 0)
        GLES30.glUniform1i(loc("uOutputLut3d"), 5)

        GLES30.glBindVertexArray(vao)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)
    }

    private fun toGlMat3(m: FloatArray): FloatArray = floatArrayOf(
        m[0], m[3], m[6],
        m[1], m[4], m[7],
        m[2], m[5], m[8]
    )

    private fun setupQuad() {
        val verts = floatArrayOf(
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f
        )
        val vaos = IntArray(1)
        val vbos = IntArray(1)
        GLES30.glGenVertexArrays(1, vaos, 0)
        GLES30.glGenBuffers(1, vbos, 0)
        vao = vaos[0]
        vbo = vbos[0]

        GLES30.glBindVertexArray(vao)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        val fb: FloatBuffer = ByteBuffer.allocateDirect(verts.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().put(verts)
        fb.position(0)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, verts.size * 4, fb, GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, 8)
        GLES30.glBindVertexArray(0)
    }

    private fun setupHistFbo() {
        val t = IntArray(1)
        val f = IntArray(1)
        GLES30.glGenTextures(1, t, 0)
        GLES30.glGenFramebuffers(1, f, 0)
        histTex = t[0]
        histFbo = f[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, histTex)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, 64, 64, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, histFbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, histTex, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun reportShaderError(message: String) {
        post { onShaderError(message) }
    }

    private fun compileShader(type: Int, src: String, label: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            reportShaderError("Viewfinder $label shader compile failed: $log")
            return 0
        }
        return shader
    }

    private fun compileViewfinderProgram(): Int {
        val vsSrc = """#version 300 es
            layout(location = 0) in vec2 aPos;
            layout(location = 1) in vec2 aUv;
            uniform mat4 uTexMatrix;
            out vec2 vUv;
            void main() {
                vUv = (uTexMatrix * vec4(aUv, 0.0, 1.0)).xy;
                gl_Position = vec4(aPos, 0.0, 1.0);
            }
        """.trimIndent()

        val fsSrc = """#version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision highp float;

            uniform samplerExternalOES uCamTex;
            uniform highp sampler2D uCurveLut;
            uniform highp sampler3D uPaperLutC1;
            uniform highp sampler3D uPaperLutC2;
            uniform highp sampler3D uOutputLut3d;
            uniform int uHasOutputLut;
            uniform int uOutputLutSize;
            uniform int uVintageLens;
            uniform vec2 uTexelSize;
            uniform int uLiveFilm;
            uniform int uFocusPeaking;

            uniform int uIsMono;
            uniform int uIsReversal;
            uniform mat3 uScanNetD;
            uniform int uInspectD65;
            uniform int uViewAsNegative;
            uniform float uExposureEv;
            uniform vec3 uFilmBalance;
            uniform float uChemicalPush;
            uniform vec3 uGamma;
            uniform vec3 uDMin;
            uniform vec3 uDMax;
            uniform float uToeSoftness;
            uniform float uShoulderSoftness;
            uniform float uDirStrength;

            uniform float uHalationStrength;
            uniform float uHalationThreshold;
            uniform vec3 uHalationTint;

            uniform int uHasSampledProfile;
            uniform vec3 uDWhiteRaw;
            uniform float uPushScale;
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

            uniform float uPaperGamma;
            uniform float uPrintContrast;
            uniform float uBlackCrush;
            uniform float uShadowLift;
            uniform float uScannerShoulder;
            uniform vec3 uPaperWhite;
            uniform vec3 uShadowSplit;
            uniform vec3 uMidWarmth;
            uniform float uSat;
            uniform float uGrain;

            uniform mat3 uSpectralMat;
            uniform mat3 uScannerMat;

            in vec2 vUv;
            out vec4 fragColor;

            const float SHOULDER_KNEE = ${Sensitometry.SHOULDER_KNEE};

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

            vec3 lookupPaperLut(vec3 developedDensity) {
                vec3 aboveBase = clamp(developedDensity, vec3(0.0), vec3(1.0)) * uPaperDensityScale;
                vec3 t1 = clamp((aboveBase - uC1InLo) / max(uC1InHi - uC1InLo, vec3(1e-6)), vec3(0.0), vec3(1.0));
                t1 = (t1 * (uC1N - 1.0) + 0.5) / max(uC1N, 1.0);
                vec3 logE = uPaperMidLogE + uPrintContrast * (texture(uPaperLutC1, t1.bgr).rgb + uPaperPrinterBias - uPaperMidLogE);
                vec3 t2 = clamp((logE - uC2InLo) / max(uC2InHi - uC2InLo, vec3(1e-6)), vec3(0.0), vec3(1.0));
                t2 = (t2 * (uC2N - 1.0) + 0.5) / max(uC2N, 1.0);
                vec3 rawPrint = max(texture(uPaperLutC2, t2.bgr).rgb, vec3(0.0));
                return clamp((rawPrint - uPaperFloor) / max(vec3(1.0) - uPaperFloor, vec3(0.1)), vec3(0.0), vec3(1.0));
            }

            vec3 srgbToLinear(vec3 c) {
                vec3 lo = c / 12.92;
                vec3 hi = pow(max((c + 0.055) / 1.055, vec3(0.0)), vec3(2.4));
                return mix(lo, hi, step(vec3(0.04045), c));
            }

            vec3 linearToSrgb(vec3 c) {
                c = clamp(c, 0.0, 1.0);
                vec3 lo = c * 12.92;
                vec3 hi = 1.055 * pow(c, vec3(1.0 / 2.4)) - 0.055;
                return mix(lo, hi, step(vec3(0.0031308), c));
            }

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

            float densityToPrint(float dn, float dWhite, float dMin, float dMax, float ge, float crush, float roll, float lift, int reversal) {
                float p;
                if (reversal == 1) {
                    p = pow(10.0, -(ge * ${Sensitometry.REVERSAL_SCALE}) * (1.0 - dn) * (dMax - dMin));
                } else {
                    p = pow(10.0, ge * (dn - dWhite) * (dMax - dMin));
                }
                p = max(p - crush, 0.0) / max(1.0 - crush, 1e-3);
                if (p > SHOULDER_KNEE) {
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
                float k = 1.0 + 4.0 * (1.0 - roll);
                vec3 over = max(p - vec3(SHOULDER_KNEE), vec3(0.0));
                vec3 compressed = vec3(SHOULDER_KNEE) + (1.0 - SHOULDER_KNEE) * (1.0 - exp(-over / (1.0 - SHOULDER_KNEE) * k));
                p = mix(p, compressed, step(vec3(SHOULDER_KNEE), p));
                return p + lift * (vec3(1.0) - p) * (vec3(1.0) - p);
            }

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

            // v0.41: mirrors Sensitometry.interlayerInhibition / inhibitedExposure / dyeUnmixDensity.
            vec3 viewfinderLayerDensity(vec3 H, vec3 effGamma) {
                if (uHasSampledProfile == 1) {
                    return (uIsReversal == 1)
                        ? vec3(sampledCurveDensity(H.r, 0), sampledCurveDensity(H.g, 1), sampledCurveDensity(H.b, 2))
                        : vec3(sampledNegativeDensity(H.r, 0), sampledNegativeDensity(H.g, 1), sampledNegativeDensity(H.b, 2));
                }
                return hdNormalizedDensity(H, effGamma);
            }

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

            vec3 dyeUnmixDensity(vec3 d) {
                const mat3 DYE_UNMIX = mat3(
                    ${Sensitometry.C41_COUPLER_UNMIX[0]}, ${Sensitometry.C41_COUPLER_UNMIX[3]}, ${Sensitometry.C41_COUPLER_UNMIX[6]},
                    ${Sensitometry.C41_COUPLER_UNMIX[1]}, ${Sensitometry.C41_COUPLER_UNMIX[4]}, ${Sensitometry.C41_COUPLER_UNMIX[7]},
                    ${Sensitometry.C41_COUPLER_UNMIX[2]}, ${Sensitometry.C41_COUPLER_UNMIX[5]}, ${Sensitometry.C41_COUPLER_UNMIX[8]}
                );
                vec3 u = DYE_UNMIX * d;
                return clamp(mix(d, u, ${Sensitometry.DYE_UNMIX_STRENGTH}), vec3(0.0), vec3(1.0));
            }

            float hash12(vec2 p) {
                vec3 p3 = fract(vec3(p.xyx) * 0.1031);
                p3 += dot(p3, p3.yzx + 33.33);
                return fract((p3.x + p3.y) * p3.z);
            }

            vec3 sampleOutputLutTet(vec3 rgb) {
                float n1 = float(uOutputLutSize - 1);
                vec3 p = clamp(rgb, vec3(0.0), vec3(1.0)) * n1;
                ivec3 c0 = clamp(ivec3(floor(p)), ivec3(0), ivec3(uOutputLutSize - 1));
                ivec3 c1 = min(c0 + ivec3(1), ivec3(uOutputLutSize - 1));
                vec3 f = p - vec3(c0);
                vec3 v000 = texelFetch(uOutputLut3d, c0, 0).rgb;
                vec3 v111 = texelFetch(uOutputLut3d, c1, 0).rgb;
                vec3 vA, vB; float w0, wA, wB, w1;
                if (f.r >= f.g) {
                    if (f.g >= f.b) {
                        vA = texelFetch(uOutputLut3d, ivec3(c1.r, c0.g, c0.b), 0).rgb;
                        vB = texelFetch(uOutputLut3d, ivec3(c1.r, c1.g, c0.b), 0).rgb;
                        w0 = 1.0 - f.r; wA = f.r - f.g; wB = f.g - f.b; w1 = f.b;
                    } else if (f.r >= f.b) {
                        vA = texelFetch(uOutputLut3d, ivec3(c1.r, c0.g, c0.b), 0).rgb;
                        vB = texelFetch(uOutputLut3d, ivec3(c1.r, c0.g, c1.b), 0).rgb;
                        w0 = 1.0 - f.r; wA = f.r - f.b; wB = f.b - f.g; w1 = f.g;
                    } else {
                        vA = texelFetch(uOutputLut3d, ivec3(c0.r, c0.g, c1.b), 0).rgb;
                        vB = texelFetch(uOutputLut3d, ivec3(c1.r, c0.g, c1.b), 0).rgb;
                        w0 = 1.0 - f.b; wA = f.b - f.r; wB = f.r - f.g; w1 = f.g;
                    }
                } else {
                    if (f.b > f.g) {
                        vA = texelFetch(uOutputLut3d, ivec3(c0.r, c0.g, c1.b), 0).rgb;
                        vB = texelFetch(uOutputLut3d, ivec3(c0.r, c1.g, c1.b), 0).rgb;
                        w0 = 1.0 - f.b; wA = f.b - f.g; wB = f.g - f.r; w1 = f.r;
                    } else if (f.b > f.r) {
                        vA = texelFetch(uOutputLut3d, ivec3(c0.r, c1.g, c0.b), 0).rgb;
                        vB = texelFetch(uOutputLut3d, ivec3(c0.r, c1.g, c1.b), 0).rgb;
                        w0 = 1.0 - f.g; wA = f.g - f.b; wB = f.b - f.r; w1 = f.r;
                    } else {
                        vA = texelFetch(uOutputLut3d, ivec3(c0.r, c1.g, c0.b), 0).rgb;
                        vB = texelFetch(uOutputLut3d, ivec3(c1.r, c1.g, c0.b), 0).rgb;
                        w0 = 1.0 - f.g; wA = f.g - f.r; wB = f.r - f.b; w1 = f.b;
                    }
                }
                return w0 * v000 + wA * vA + wB * vB + w1 * v111;
            }

            void main() {
                vec3 srgb = texture(uCamTex, vUv).rgb;
                vec3 outCol = srgb;

                if (uLiveFilm == 1) {
                    // Exposure = light only; tank push/pull acts on gamma/Dmin/Dmax below.
                    // v3.6: undo ISP tone-lift on the 8-bit OES stream so live preview exposure &
                    // shadow depth match the 10-bit RAW Darkroom render much more closely.
                    float expMult = exp2(uExposureEv);
                    vec3 centerLin = pow(srgbToLinear(srgb), vec3(1.12)) * 0.78;

                    // F-03: lightweight depth-turbidity approximation (single 4-neighbour ring) on
                    // the preview texture; the Darkroom uses the exact 3-ring PSF on linear bufB.
                    vec2 tx = uTexelSize * 1.85;
                    vec3 nb = 0.25 * (
                        srgbToLinear(texture(uCamTex, vUv + vec2( tx.x, 0.0)).rgb) +
                        srgbToLinear(texture(uCamTex, vUv + vec2(-tx.x, 0.0)).rgb) +
                        srgbToLinear(texture(uCamTex, vUv + vec2(0.0,  tx.y)).rgb) +
                        srgbToLinear(texture(uCamTex, vUv + vec2(0.0, -tx.y)).rgb)
                    );
                    vec3 lin = vec3(
                        mix(centerLin.r, nb.r, 0.30),
                        mix(centerLin.g, nb.g, 0.26),
                        mix(centerLin.b, nb.b, 0.10)
                    ) * expMult;

                    // Real-time 8-tap wide halo sampling for live 630nm halation preview.
                    // Shares threshold, smooth weight, gain and tint with the Darkroom extract+blur.
                    if (uHalationStrength > 0.05) {
                        vec2 r1 = uTexelSize * 8.0;
                        vec2 r2 = uTexelSize * 20.0;
                        vec3 hSum = vec3(0.0);
                        hSum += srgbToLinear(texture(uCamTex, vUv + vec2( r1.x,  0.0)).rgb);
                        hSum += srgbToLinear(texture(uCamTex, vUv + vec2(-r1.x,  0.0)).rgb);
                        hSum += srgbToLinear(texture(uCamTex, vUv + vec2( 0.0,  r1.y)).rgb);
                        hSum += srgbToLinear(texture(uCamTex, vUv + vec2( 0.0, -r1.y)).rgb);
                        hSum += srgbToLinear(texture(uCamTex, vUv + vec2( r2.x,  r2.y)).rgb) * 0.7;
                        hSum += srgbToLinear(texture(uCamTex, vUv + vec2(-r2.x,  r2.y)).rgb) * 0.7;
                        hSum += srgbToLinear(texture(uCamTex, vUv + vec2( r2.x, -r2.y)).rgb) * 0.7;
                        hSum += srgbToLinear(texture(uCamTex, vUv + vec2(-r2.x, -r2.y)).rgb) * 0.7;
                        vec3 hAvg = (hSum / 6.8) * expMult;
                        float hLum = dot(hAvg, vec3(0.2126, 0.7152, 0.0722));
                        float ex = max(hLum - uHalationThreshold, 0.0);
                        float weight = ex / (ex + ${Sensitometry.HALATION_WEIGHT_SOFTNESS});
                        lin += hAvg * weight * uHalationTint * uHalationStrength * ${Sensitometry.HALATION_GAIN};
                    }

                    // v0.40.1: Match Darkroom Vintage 35mm cos^4 optical vignetting in LiveView
                    if (uVintageLens == 1) {
                        vec2 centered = (vUv - vec2(0.5)) * 2.0;
                        float r = length(centered);
                        float cosTheta = cos(min(r * 0.52, 0.95));
                        float cos4 = cosTheta * cosTheta * cosTheta * cosTheta;
                        lin *= cos4;
                    }

                    // Film balance is applied to the light reaching the dyed emulsion.
                    lin = max(lin * uFilmBalance, vec3(0.0));

                    vec3 effGamma = uGamma * max(1.0 + ${Sensitometry.PUSH_GAMMA_PER_STOP} * uChemicalPush, ${Sensitometry.PUSH_GAMMA_MIN_SCALE});
                    vec3 effDMin = uDMin + vec3(${Sensitometry.PUSH_DMIN_PER_STOP} * max(uChemicalPush, 0.0));
                    vec3 effDMax = uDMax + vec3(${Sensitometry.PUSH_DMAX_PER_STOP} * uChemicalPush);
                    float geScalar = ${Sensitometry.GAMMA_SCALE} * max(uPaperGamma * uPrintContrast, ${Sensitometry.PAPER_GAMMA_MIN});
                    float crush = clamp(uBlackCrush, 0.0, 0.6);
                    float roll = clamp(uScannerShoulder, 0.0, 1.0);
                    float lift = clamp(uShadowLift, 0.0, 0.25);
                    if (uIsReversal == 1) {
                        crush *= ${Sensitometry.REVERSAL_CRUSH_SCALE};
                        lift = clamp(lift + ${Sensitometry.REVERSAL_BASE_LIFT}, 0.0, 0.25);
                    }

                    float monoD = 0.0;
                    vec3 colorD = vec3(0.0);
                    if (uIsMono == 1) {
                        vec3 specW = vec3(uSpectralMat[0][0], uSpectralMat[1][0], uSpectralMat[2][0]);
                        float H = max(dot(lin, specW), 0.0);
                        monoD = (uHasSampledProfile == 1)
                            ? ((uIsReversal == 1) ? sampledCurveDensity(H, 0) : sampledNegativeDensity(H, 0))
                            : hdNormalizedDensity(vec3(H), effGamma).r;
                    } else {
                        // v0.39.2: same 10-band spectral blend constant as the Darkroom/export shader
                        // so preview and final colour agree (and saturated hues are not over-washed).
                        vec3 specLin = mix(lin, spectralEmulsionExposure(lin), ${Sensitometry.SPECTRAL_MIX});
                        vec3 H = max(uSpectralMat * specLin, vec3(0.0));
                        colorD = viewfinderLayerDensity(H, effGamma);
                        colorD = viewfinderLayerDensity(interlayerInhibitedExposure(H, colorD, uDirStrength), effGamma);
                    }

                    if (uViewAsNegative == 1) {
                        vec3 lo = effDMin;
                        vec3 hi = effDMax;
                        if (uHasSampledProfile == 1) {
                            lo += uCurveMin - uDMin;
                            hi += uCurveMax - uDMax;
                        }
                        vec3 dye = (uIsMono == 1 ? vec3(monoD) : colorD);
                        if (uIsReversal == 1) dye = vec3(1.0) - dye;
                        vec3 filmD = mix(lo, hi, dye);
                        if (uIsMono == 1) filmD = filmD.rrr;
                        if (uInspectD65 == 1) {
                        vec3 t = pow(vec3(10.0), -(uScanNetD * (filmD - lo)));
                        // Linear Rec.2020 transmission -> linear display sRGB, D65 white.
                        outCol = linearToSrgb(mat3(1.660491,-0.124550,-0.018151,
                            -0.587641,1.132900,-0.100579, -0.072850,-0.008349,1.118730) * t);
                    } else {
                        outCol = linearToSrgb(pow(vec3(10.0), -filmD));
                    }
                    } else if (uHasPaperLut == 1) {
                        outCol = linearToSrgb(lookupPaperLut(colorD));
                    } else if (uIsMono == 1) {
                        float printD = monoD;
                        if (uHasSampledProfile == 1 && uIsReversal == 0) printD /= max(uDWhiteRaw.r, 1e-4);
                        float dMono = clamp(printD, 0.0, 1.0);
                        float dWhite = (uHasSampledProfile == 1)
                            ? ((uIsReversal == 1) ? 0.0 : 1.0)
                            : hdNormalizedDensity(vec3(1.0), effGamma).r;
                        float p = densityToPrint(dMono, dWhite, effDMin.r, effDMax.r, geScalar, crush, roll, lift, uIsReversal);

                        vec3 paperRgb = vec3(p) * uPaperWhite;
                        paperRgb += uShadowSplit * (1.0 - p) * (1.0 - p) * p;
                        paperRgb += uMidWarmth * 4.0 * p * (1.0 - p);
                        outCol = linearToSrgb(paperRgb);
                    } else {
                        vec3 dWhite = (uHasSampledProfile == 1)
                            ? ((uIsReversal == 1) ? vec3(0.0) : vec3(1.0))
                            : hdNormalizedDensity(vec3(1.0), effGamma);
                        vec3 printD = colorD;
                        if (uHasSampledProfile == 1 && uIsReversal == 0) printD /= max(uDWhiteRaw, 1e-4);
                        vec3 dUnmixed = dyeUnmixDensity(clamp(printD, vec3(0.0), vec3(1.0)));
                        vec3 p = densityToPrint(dUnmixed, dWhite, effDMin, effDMax, vec3(geScalar), crush, roll, lift, uIsReversal);
                        p = max(uScannerMat * p, vec3(0.0));

                        float luma = dot(p, vec3(0.2126, 0.7152, 0.0722));
                        p *= uPaperWhite;
                        float shadowMask = (1.0 - luma) * (1.0 - luma) * smoothstep(0.0, 0.12, luma);
                        p += uShadowSplit * shadowMask;
                        p += uMidWarmth * 4.0 * luma * (1.0 - luma);

                        float newLuma = dot(p, vec3(0.2126, 0.7152, 0.0722));
                        p = mix(vec3(newLuma), p, uSat);
                        outCol = linearToSrgb(p);
                    }

                    // Static zero-mean grain texture (does not boil between frames). Amplitude comes
                    // from Sensitometry.grainAmplitude (F-06); output scaling is a preview-only constant.
                    float g = (hash12(gl_FragCoord.xy) - 0.5) * uGrain * ${Sensitometry.VIEWFINDER_GRAIN_OUTPUT_SCALE};
                    float mid = 4.0 * outCol.g * (1.0 - outCol.g);
                    outCol = clamp(outCol + vec3(g * mid), 0.0, 1.0);

                    // v3.6: apply active post-sRGB Output 3D LUT so live viewfinder matches Darkroom
                    if (uHasOutputLut == 1 && uOutputLutSize >= 2 && uViewAsNegative == 0) {
                        outCol = clamp(sampleOutputLutTet(outCol), vec3(0.0), vec3(1.0));
                    }
                }

                if (uFocusPeaking == 1) {
                    vec2 dx = vec2(uTexelSize.x * 1.5, 0.0);
                    vec2 dy = vec2(0.0, uTexelSize.y * 1.5);
                    float lL = dot(texture(uCamTex, vUv - dx).rgb, vec3(0.299, 0.587, 0.114));
                    float lR = dot(texture(uCamTex, vUv + dx).rgb, vec3(0.299, 0.587, 0.114));
                    float lU = dot(texture(uCamTex, vUv - dy).rgb, vec3(0.299, 0.587, 0.114));
                    float lD = dot(texture(uCamTex, vUv + dy).rgb, vec3(0.299, 0.587, 0.114));
                    float edge = length(vec2(lR - lL, lD - lU));
                    float peak = smoothstep(0.14, 0.28, edge);
                    outCol = mix(outCol, vec3(0.15, 0.98, 0.78), peak * 0.92);
                }

                fragColor = vec4(outCol, 1.0);
            }
        """.trimIndent()

        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSrc, "vertex")
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSrc, "fragment")
        if (vs == 0 || fs == 0) {
            if (vs != 0) GLES30.glDeleteShader(vs)
            if (fs != 0) GLES30.glDeleteShader(fs)
            return 0
        }
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)

        val status = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(prog)
            GLES30.glDeleteProgram(prog)
            reportShaderError("Viewfinder program link failed: $log")
            return 0
        }
        post { onShaderError(null) }
        return prog
    }
}
