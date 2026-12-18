package com.silverlab.film.engine

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.GLUtils
import android.util.Log
import com.silverlab.film.raw.ColorScience
import com.silverlab.film.raw.DngBlackDeltas
import com.silverlab.film.raw.RawFrame
import com.silverlab.film.storage.NegativeArchive
import java.util.concurrent.CancellationException
import kotlin.math.sqrt
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer

/**
 * Offscreen OpenGL ES 3.0 GPU film-emulsion & scanner engine (v3.4).
 * Pipeline:
 *  Pass 1:   16-bit Bayer Malvar-He-Cutler demosaicing (or 16-bit LinearRaw / sRGB fallback) -> RGBA16F A
 *  Pass 1.5: Edge-preserving bilateral CMOS chroma denoiser: A (raw linear) -> RGBA16F B (denoised)
 *  Pass 2:   Highlight extraction + separable Gaussian blur at 1/4 res -> halation map (from B)
 *  Pass 2.5: Emulsion turbidity + chemical activity field, evaluated INLINE in pass 3 from B
 *  Pass 3:   Stochastic 3D Boolean Poisson grain + H&D curve + density-domain tone map + scanner/paper
 *
 * Buffers (F-01): A is the immutable raw linear buffer; B is the denoised linear buffer. The
 * turbidity field used to overwrite A, which corrupted the frame whenever the chroma-denoise
 * slider moved (pass 1.5 was re-run on turbidity data instead of raw linear). Computing turbidity
 * inline in the emulsion shader keeps A intact so a strength change only repeats pass 1.5 + pass 3.
 *
 * Memory (F-08): two full-resolution float buffers (A, B) at the interactive working resolution
 * (callers pass a smaller maxDimension for previews and 4096 only for HQ/export), plus a reusable
 * ~4 MB read-back strip buffer instead of a full-frame ByteBuffer; progress snapshots are
 * downsampled during read-back. If RGBA16F render targets are unsupported the engine falls back
 * to RGBA8 (clipped highlights).
 */
class FilmGpuEngine {
    companion object {
        private const val TAG = "FilmGpuEngine"
        /** v0.40.0: center-normalized Camera2 lens-shading gain map (1.0 at center, clamped [0.85..1.45]). */
        private const val APPLY_LENS_SHADING_MAP = true

        /**
         * Normalizes a 4-channel Camera2 STATISTICS_LENS_SHADING_CORRECTION_MAP by its center texel
         * so the optical center stays strictly at 1.0 (zero exposure/WB shift vs ExposureMatcher),
         * while peripheral lens vignetting & corner color tint are smoothly corrected.
         */
        internal fun normalizeLensShadingMap(lsm: FloatArray, width: Int, height: Int): FloatArray {
            if (width <= 0 || height <= 0 || lsm.size < width * height * 4) return lsm
            val cx = width / 2
            val cy = height / 2
            val cBase = (cy * width + cx) * 4
            val c0 = lsm[cBase].coerceAtLeast(0.25f)
            val c1 = lsm[cBase + 1].coerceAtLeast(0.25f)
            val c2 = lsm[cBase + 2].coerceAtLeast(0.25f)
            val c3 = lsm[cBase + 3].coerceAtLeast(0.25f)
            val out = FloatArray(width * height * 4)
            var i = 0
            while (i < out.size) {
                out[i] = (lsm[i] / c0).coerceIn(0.85f, 1.45f)
                out[i + 1] = (lsm[i + 1] / c1).coerceIn(0.85f, 1.45f)
                out[i + 2] = (lsm[i + 2] / c2).coerceIn(0.85f, 1.45f)
                out[i + 3] = (lsm[i + 3] / c3).coerceIn(0.85f, 1.45f)
                i += 4
            }
            return out
        }
    }

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var progDemosaic = 0
    private var progDemosaicDngBlack = 0
    private var progDemosaicDngPhaseSpan = 0
    private var progLinearRgb16 = 0
    private var progLinearize = 0
    private var progChromaDenoise = 0
    private var progHalationExtract = 0
    private var progBlur = 0
    private var progEmulsion = 0
    private var progRawOriginal = 0

    private var quadVao = 0
    private var quadVbo = 0

    private var cachedFrameRef: RawFrame? = null
    private var cachedMaxDim: Int = 0
    private var cachedChromaDenoise: Float = -1f

    // Buffer A: immutable raw linear (pass 1), never overwritten by later passes
    private var bufATex = 0
    private var bufAFbo = 0
    // Buffer B: denoised linear (pass 1.5) + inline turbidity source for pass 3
    private var bufBTex = 0
    private var bufBFbo = 0
    private var rawLinearIs16 = false
    private var denoisedLinearIs16 = false
    private var linearWidth = 0
    private var linearHeight = 0

    private var halationTexA = 0
    private var halationFboA = 0
    private var halationTexB = 0
    private var halationFboB = 0
    private var halationIs16 = false
    private var halWidth = 0
    private var halHeight = 0

    private var finalTex = 0
    private var finalFbo = 0
    private var finalW = 0
    private var finalH = 0
    private var finalIs16 = false

    // v3.5: post-display-encoding sRGB Output LUT3D + optional latent grain finish
    private val lut3dRenderer = Lut3DRenderer()
    private var lutOutTex = 0
    private var lutOutFbo = 0
    private var lutOutW = 0
    private var lutOutH = 0
    private var lutOutIs16 = false

    // A null readback capability allows ordinary rendering/JPEG, not a promoted PNG16/TIFF16.
    private var read16Mode: HiBitExportPrecision.Readback? = null

    // v3.4: sampled-profile 1D curve LUT (512x4 RGBA16F) and optional paper LUT pair (3D textures)
    private var spectralTex = 0
    private var spectralData: FloatArray? = null
    private var curveLutTex = 0
    private var curveLutProfileId: String? = null
    private var paperLutKey: String? = null
    private var paperTexC1 = 0
    private var paperTexC2 = 0
    private var paperLutN1 = 0
    private var paperLutN2 = 0

    private var isInitialized = false
    private var hdrInternalFormat = GLES30.GL_RGBA16F
    private var hdrFormat = GLES30.GL_RGBA
    private var hdrType = GLES30.GL_HALF_FLOAT
    private var maxTextureSize = 4096

    private val uniformCache = HashMap<String, Int>()

    // Reusable strip read-back buffer (~4 MB) and conversion scratch (ARGB ints, ~4 MB).
    private var readBuf: ByteBuffer? = null
    private var readBufW = 0
    private var readBufRows = 0
    private var readInts: IntArray? = null

    enum class GrainBackend { NONE, TABLE, GLES, VULKAN }
    var lastGrainBackend = GrainBackend.NONE
        private set

    data class DevelopResult(
        val bitmap: Bitmap,
        val crystalEvaluationsBillions: Float
    )

    internal data class PrintMasterResult(val crystalEvaluationsBillions: Float)

    private data class FrameResult(
        val bitmap: Bitmap?,
        val crystalEvaluationsBillions: Float
    )

    @Synchronized
    fun develop(
        frame: RawFrame,
        settings: DevelopmentSettings,
        maxDimension: Int = 4096,
        cropUvRect: FloatArray = floatArrayOf(0f, 0f, 1f, 1f),
        targetViewportWidth: Int = 0,
        targetViewportHeight: Int = 0,
        monteCarloRays: Int = 16,
        useVulkanUltraLab: Boolean = false,
        isCancelled: (() -> Boolean)? = null,
        onProgress: ((percent: Int, partialBitmap: Bitmap?, billionsDone: Float) -> Unit)? = null,
        output16Bit: Boolean = false,
        on16BitStrip: Rgb16StripSink? = null,
        hp5AssumedSeconds: Double? = null
    ): DevelopResult? {
        val frameResult = developWithOutput(frame, settings, maxDimension, cropUvRect,
            targetViewportWidth, targetViewportHeight, monteCarloRays, useVulkanUltraLab,
            isCancelled, onProgress, output16Bit, on16BitStrip, hp5AssumedSeconds,
            makeMasterPreview = true) ?: return null
        return DevelopResult(checkNotNull(frameResult.bitmap), frameResult.crystalEvaluationsBillions)
    }

    /** Gallery masters only need packed rows and render statistics, not an ARGB copy. */
    @Synchronized
    internal fun developPrintMaster(
        frame: RawFrame,
        settings: DevelopmentSettings,
        maxDimension: Int,
        cropUvRect: FloatArray,
        targetViewportWidth: Int,
        targetViewportHeight: Int,
        monteCarloRays: Int,
        useVulkanUltraLab: Boolean,
        isCancelled: (() -> Boolean)?,
        onProgress: ((percent: Int, billionsDone: Float) -> Unit)?,
        on16BitStrip: Rgb16StripSink,
        hp5AssumedSeconds: Double? = null
    ): PrintMasterResult? {
        val progress = onProgress?.let { report ->
            { percent: Int, _: Bitmap?, billionsDone: Float -> report(percent, billionsDone) }
        }
        val frameResult = developWithOutput(frame, settings, maxDimension, cropUvRect,
            targetViewportWidth, targetViewportHeight, monteCarloRays, useVulkanUltraLab,
            isCancelled, progress, output16Bit = true, on16BitStrip = on16BitStrip,
            hp5AssumedSeconds = hp5AssumedSeconds, makeMasterPreview = false) ?: return null
        return PrintMasterResult(frameResult.crystalEvaluationsBillions)
    }

    private fun developWithOutput(
        frame: RawFrame, settings: DevelopmentSettings, maxDimension: Int, cropUvRect: FloatArray,
        targetViewportWidth: Int, targetViewportHeight: Int, monteCarloRays: Int, useVulkanUltraLab: Boolean,
        isCancelled: (() -> Boolean)?, onProgress: ((Int, Bitmap?, Float) -> Unit)?,
        output16Bit: Boolean, on16BitStrip: Rgb16StripSink?, hp5AssumedSeconds: Double?,
        makeMasterPreview: Boolean
    ): FrameResult? {
        try {
            return developFrame(frame, settings, maxDimension, cropUvRect, targetViewportWidth, targetViewportHeight,
                monteCarloRays, useVulkanUltraLab, isCancelled, onProgress, output16Bit, on16BitStrip,
                hp5AssumedSeconds, makeMasterPreview)
        } catch (e: HiBitExportException) {
            if (e.reason == HiBitExportException.Reason.GL_FAILURE) {
                // A failed GPU operation may have invalidated cached data. Rebuild on retry.
                cachedFrameRef = null
                cachedChromaDenoise = -1f
            }
            throw e
        } finally {
            if (output16Bit && isInitialized) GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        }
    }

    /**
     * Export one absolute visual D plane from the early D-76-only shader path.
     * Other material in uDensityOnly is grainInput(normD), which is not a negative.
     * Uses the same oriented linear source, independent of the current loupe/output LUT.
     */
    internal fun renderD76Archive(
        frame: RawFrame, settings: DevelopmentSettings, deviceMaxDimension: Int, cancelled: () -> Boolean
    ): NegativeArchive {
        val d76 = requireNotNull(settings.referenceD76Minutes) { "D-76 reference required for a density negative" }
        require(settings.stock.profileId == "tmax100")
        ensureEglAndShaders()
        HiBitExportPrecision.requireCleanGl(GLES30.glGetError(), "density export start")
        val source = Rms48Geometry.fromSource(frame.width, frame.height, frame.rotationDegrees)
        val w = source.width
        val h = source.height
        val long = maxOf(w, h).toDouble()
        val areaCap = (long * sqrt(NegativeArchive.MAX_PIXELS / (w.toDouble() * h))).toInt()
        val maxDimension = minOf(long.toInt(), NegativeArchive.MAX_DIMENSION, deviceMaxDimension, maxTextureSize, areaCap).coerceAtLeast(1)
        val control = NegativeArchive.Metadata.fromSettings(1, 1, d76, settings.exposureEv)
        var target: FboAlloc? = null
        var completed = false
        val pack = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_PACK_ALIGNMENT, pack, 0)
        try {
            if (cancelled()) throw CancellationException("Negative export cancelled")
            // The archive deliberately excludes the legacy minimum-64 dimension
            // upscaling. Invalidate the normal cache so its route remains unchanged.
            cachedFrameRef = null
            cachedChromaDenoise = -1f
            uploadAndLinearizeFrame(frame, maxDimension, minimumSize = 1)
            val meta = NegativeArchive.Metadata(linearWidth, linearHeight, control.minutesCenti, control.evMilli)
            HiBitExportPrecision.requireTarget(rawLinearIs16, "density archive linear source")
            HiBitExportPrecision.requireCleanGl(GLES30.glGetError(), "density archive source")
            target = createFboChecked(meta.width, meta.height, GLES30.GL_R32F, GLES30.GL_RED, GLES30.GL_FLOAT)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, target.fbo)
            GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 4)
            GLES30.glClearBufferfv(GLES30.GL_COLOR, 0, floatArrayOf(1.25f,0f,0f,1f), 0)
            HiBitExportPrecision.requireCleanGl(GLES30.glGetError(), "density FP32 target")
            val probe = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder())
            GLES30.glReadPixels(0,0,1,1,GLES30.GL_RED,GLES30.GL_FLOAT,probe)
            val redError=GLES30.glGetError()
            val format: Int
            val components: Int
            if (redError == GLES30.GL_NO_ERROR && probe.getFloat(0)==1.25f) {
                format=GLES30.GL_RED;components=1
            } else if (redError == GLES30.GL_INVALID_OPERATION || redError == GLES30.GL_INVALID_ENUM) {
                probe.clear()
                GLES30.glReadPixels(0,0,1,1,GLES30.GL_RGBA,GLES30.GL_FLOAT,probe)
                HiBitExportPrecision.requireCleanGl(GLES30.glGetError(), "density FP32 readback")
                check(probe.getFloat(0)==1.25f) { "Density readback did not preserve values above 1 D" }
                format=GLES30.GL_RGBA;components=4
            } else {
                HiBitExportPrecision.requireCleanGl(redError, "density FP32 readback")
                error("Density readback did not preserve values above 1 D")
            }
            // A leftover pixel can never silently turn into a valid encoded density.
            GLES30.glClearBufferfv(GLES30.GL_COLOR,0,floatArrayOf(-1f,0f,0f,1f),0)
            HiBitExportPrecision.requireCleanGl(GLES30.glGetError(), "density sentinel")
            val crop = floatArrayOf(0f,0f,1f,1f)
            val snapshot = settings.copy(d76Minutes=meta.minutes, exposureEv=meta.ev, grainScale=0f,viewAsNegative=true)
            check(snapshot.referenceD76Minutes != null)
            val field = GrainField.build(snapshot, meta.width, meta.height, crop, meta.width, meta.height,
                FilmProfileRepository.profileFor(snapshot.stock), false, source)
            renderEmulsionToBitmap(snapshot, frame.sceneCct, crop, meta.width, meta.height, 1, field, source, null,
                isCancelled=cancelled,onProgress=null,densityTarget=target.fbo)
            HiBitExportPrecision.requireCleanGl(GLES30.glGetError(), "D-76 density pass")
            val rows = NegativeArchive.Rows(meta)
            val stripRows = minOf(128,meta.height)
            val bytes=ByteBuffer.allocateDirect(meta.width*stripRows*4*components).order(ByteOrder.nativeOrder())
            val samples=bytes.asFloatBuffer()
            var y=0
            while (y<meta.height) {
                if (cancelled()) throw CancellationException("Negative export cancelled")
                val count=minOf(stripRows,meta.height-y)
                bytes.clear()
                HiBitExportPrecision.readStrip(y,GLES30::glGetError) {
                    GLES30.glReadPixels(0,y,meta.width,count,format,GLES30.GL_FLOAT,bytes)
                }
                // Preserve the same logical top-down order as the existing native
                // bitmap/M2 print-master readback (GL row index already equals row).
                for (local in 0 until count) rows.append(y+local) {x ->
                    samples.get((local*meta.width+x)*components)
                }
                y+=count
            }
            if (cancelled()) throw CancellationException("Negative export cancelled")
            val archive=rows.finish()
            completed=true
            return archive
        } finally {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER,0)
            target?.let {
                GLES30.glDeleteFramebuffers(1,intArrayOf(it.fbo),0)
                GLES30.glDeleteTextures(1,intArrayOf(it.tex),0)
            }
            GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT,pack[0])
            if (!completed) {
                // Allocation/driver failure has already made this archive fail.
                // Do not poison a subsequent ordinary JPEG/PNG render with errors
                // from the abandoned dedicated target.
                for (attempt in 0 until 8) if (GLES30.glGetError()==GLES30.GL_NO_ERROR) break
            }
        }
    }

    private fun developFrame(
        frame: RawFrame, settings: DevelopmentSettings, maxDimension: Int, cropUvRect: FloatArray,
        targetViewportWidth: Int, targetViewportHeight: Int, monteCarloRays: Int, useVulkanUltraLab: Boolean,
        isCancelled: (() -> Boolean)?, onProgress: ((percent: Int, partialBitmap: Bitmap?, billionsDone: Float) -> Unit)?,
        output16Bit: Boolean, on16BitStrip: Rgb16StripSink?, hp5AssumedSeconds: Double?,
        makeMasterPreview: Boolean
    ): FrameResult? {
        lastGrainBackend = GrainBackend.NONE
        ensureEglAndShaders()
        if (output16Bit) {
            check(on16BitStrip != null) { "16-bit export requires a row sink" }
            HiBitExportPrecision.requireTarget(hdrInternalFormat == GLES30.GL_RGBA16F, "render capability")
            HiBitExportPrecision.requireReadback(read16Mode)
        }

        // v0.39.2: apply the capture-time RAW-to-liveview exposure match on top of the user's EV.
        val referenceD76 = settings.referenceD76Minutes != null
        val hp5Ev = com.silverlab.film.raw.Hp5Reciprocity.resolve(
            settings.stock.profileId, settings.hp5Reciprocity, frame.hp5Shutter, hp5AssumedSeconds
        )?.deltaEv?.toFloat() ?: 0f
        val effSettings = if (!referenceD76 && frame.autoExposureEv != 0f) {
            settings.copy(exposureEv = settings.exposureEv + frame.autoExposureEv)
        } else {
            settings
        }

        val safeMaxDim = maxDimension.coerceIn(64, maxTextureSize)
        val needReupload = cachedFrameRef !== frame || cachedMaxDim != safeMaxDim
        if (needReupload) {
            cachedFrameRef = null
            uploadAndLinearizeFrame(frame, safeMaxDim)
            cachedFrameRef = frame
            cachedMaxDim = safeMaxDim
            cachedChromaDenoise = -1f
        }

        if (isCancelled?.invoke() == true) return null
        if (output16Bit) {
            val usesLegacyHalation = !effSettings.conservativeOptics &&
                effSettings.stock.halationStrength * effSettings.halationScale != 0f
            HiBitExportPrecision.requireInputs(rawLinearIs16, denoisedLinearIs16, halationIs16, referenceD76, usesLegacyHalation)
            HiBitExportPrecision.requireCleanGl(GLES30.glGetError(), "linear source preparation")
        }

        // F-01: pass 1.5 always reads the untouched raw linear buffer A, so changing the
        // chroma-denoise strength simply recomputes the denoised buffer B.
        // v3.8: automatically attenuate chroma denoise by 1/sqrt(N) on multi-frame Burst RAW
        // (since 6-frame stacking already cuts sensor noise by 2.45x, preserving fine micro-color).
        val effectiveDenoise = if (frame.burstFrameCount > 1) {
            effSettings.chromaDenoise / kotlin.math.sqrt(frame.burstFrameCount.toFloat())
        } else {
            effSettings.chromaDenoise
        }
        if (!referenceD76 &&
            (needReupload || kotlin.math.abs(cachedChromaDenoise - effectiveDenoise) > 0.005f)) {
            runChromaDenoise(effectiveDenoise, frame)
            cachedChromaDenoise = effectiveDenoise
        }

        if (isCancelled?.invoke() == true) return null

        val useVkUltra = !referenceD76 && useVulkanUltraLab && VulkanComputeBridge.probe()
        // Backend choice must not change the optical transfer function.
        if (!referenceD76 && !effSettings.conservativeOptics) renderHalation(effSettings, hp5Ev = hp5Ev)

        val renderW = if (targetViewportWidth > 0) targetViewportWidth.coerceAtMost(maxTextureSize) else linearWidth
        val renderH = if (targetViewportHeight > 0) targetViewportHeight.coerceAtMost(maxTextureSize) else linearHeight
        ensureFinalFbo(renderW, renderH, output16Bit)
        if (output16Bit) {
            HiBitExportPrecision.requireTarget(finalIs16, "final image")
            HiBitExportPrecision.requireCleanGl(GLES30.glGetError(), "emulsion input passes")
        }

        val grainMat = if (referenceD76) null else effSettings.tableGrain()
        val sourceRaster = Rms48Geometry.fromSource(frame.width, frame.height, frame.rotationDegrees)
        val field = GrainField.build(if (referenceD76) effSettings.copy(grainScale = 0f) else effSettings, linearWidth, linearHeight, cropUvRect, renderW, renderH,
            FilmProfileRepository.profileFor(effSettings.stock), grainMat != null, sourceRaster, frame.rms48Phases)
        val effectiveRays = monteCarloRays.coerceIn(1, 64)
        val vkGrainDirTex = if (useVkUltra && field.model[0] > 0f) {
            buildVulkanGrainDirTexture(effSettings, frame.sceneCct, cropUvRect, renderW, renderH,
                field, effectiveRays, isCancelled, hp5Ev, sourceRaster, output16Bit) { frac -> onProgress?.invoke((frac * 92f).toInt(), null, 0f) }
        } else 0
        lastGrainBackend = when {
            grainMat != null -> GrainBackend.TABLE
            field.model[0] <= 0f -> GrainBackend.NONE
            vkGrainDirTex != 0 -> GrainBackend.VULKAN
            else -> GrainBackend.GLES
        }

        try {
            val res = renderEmulsionToBitmap(
                settings = effSettings,
                sceneCct = frame.sceneCct,
                cropUvRect = cropUvRect,
                renderW = renderW,
                renderH = renderH,
                monteCarloSamples = effectiveRays,
                field = field, sourceRaster = sourceRaster, grainMat = grainMat, vkGrainDirTex = vkGrainDirTex,
                isCancelled = isCancelled,
                onProgress = onProgress,
                hdrOutput = output16Bit,
                on16BitStrip = if (output16Bit) on16BitStrip else null,
                hp5Ev = hp5Ev,
                makeMasterPreview = makeMasterPreview
            )
            val bmp = res?.bitmap
            if (bmp != null) {
                val sx = (bmp.width / 96).coerceAtLeast(1)
                val sy = (bmp.height / 96).coerceAtLeast(1)
                val lum = ArrayList<Float>(4096)
                var rs = 0; var gs = 0; var bs = 0
                var yy = 0
                while (yy < bmp.height) {
                    var xx = 0
                    while (xx < bmp.width) {
                        val px = bmp.getPixel(xx, yy)
                        val r = (px shr 16) and 0xFF; val g = (px shr 8) and 0xFF; val bl = px and 0xFF
                        lum.add((0.2126f * r + 0.7152f * g + 0.0722f * bl) / 255f)
                        rs += r; gs += g; bs += bl
                        xx += sx
                    }
                    yy += sy
                }
                lum.sort()
                val med = if (lum.isEmpty()) 0f else lum[lum.size / 2]
                val p5 = if (lum.isEmpty()) 0f else lum[lum.size / 20]
                val p95 = if (lum.isEmpty()) 0f else lum[lum.size * 19 / 20]
                val n = (rs + gs + bs).coerceAtLeast(1).toFloat()
                com.silverlab.film.debug.DebugLogExporter.log(
                    "GPU",
                    "Develop %dx%d ev=%.2f (user %.2f + auto %.2f) scene=${frame.sceneCct}K -> sRGB luma p5=%.3f p50=%.3f p95=%.3f meanRGB=(%.0f,%.0f,%.0f)".format(
                        bmp.width, bmp.height, effSettings.exposureEv, settings.exposureEv, frame.autoExposureEv,
                        p5, med, p95, rs * 255f / n, gs * 255f / n, bs * 255f / n
                    )
                )
            }
            return res
        } finally {
            if (vkGrainDirTex != 0) {
                GLES30.glDeleteTextures(1, intArrayOf(vkGrainDirTex), 0)
            }
        }
    }

    private fun buildVulkanGrainDirTexture(
        settings: DevelopmentSettings,
        sceneCct: Int, crop: FloatArray, w: Int, h: Int,
        field: GrainField, rayCount: Int,
        isCancelled: (() -> Boolean)?,
        hp5Ev: Float,
        sourceRaster: Rms48Geometry,
        strictHighBit: Boolean,
        onProgress: ((Float) -> Unit)?
    ): Int {
        if (w <= 0 || h <= 0 || bufBFbo == 0 || hdrInternalFormat != GLES30.GL_RGBA16F) return 0
        // Two full 16 MP RGBA16F buffers alone exhaust a 256 MiB ART heap.
        // Bound each transfer to 16 MiB and preserve absolute pixel coordinates.
        val rows = minOf(h, 512, (16 * 1024 * 1024) / (8 * w))
        val halfBytes = rows * w * 8

        val inHalfBuf: ByteBuffer
        val outHalfBuf: ByteBuffer
        try {
            inHalfBuf = ByteBuffer.allocateDirect(halfBytes.toInt()).order(ByteOrder.nativeOrder())
            outHalfBuf = ByteBuffer.allocateDirect(halfBytes.toInt()).order(ByteOrder.nativeOrder())
        } catch (_: OutOfMemoryError) {
            return 0
        }

        // A separate density target preserves the cached raw and denoised buffers.
        val target = try {
            createFboChecked(w, h, hdrInternalFormat, hdrFormat, hdrType)
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Vulkan density allocation failed", failure)
            return 0
        }
        if (strictHighBit && !target.isHalfFloat) {
            // Vulkan grain is optional: preflight the actual density target, otherwise use GLES.
            GLES30.glDeleteFramebuffers(1, intArrayOf(target.fbo), 0)
            GLES30.glDeleteTextures(1, intArrayOf(target.tex), 0)
            return 0
        }
        val ids = IntArray(1)
        var complete = false
        try {
            renderEmulsionToBitmap(settings, sceneCct, crop, w, h, rayCount, field, sourceRaster, null,
                isCancelled = isCancelled, onProgress = null, densityTarget = target.fbo, hp5Ev = hp5Ev)
            GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 4)
            GLES30.glGenTextures(1, ids, 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ids[0])
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA16F, w, h)
            if (GLES30.glGetError() != GLES30.GL_NO_ERROR) return 0
            for (y in 0 until h step rows) {
                if (isCancelled?.invoke() == true) return 0
                val count = minOf(rows, h - y)
                inHalfBuf.clear()
                outHalfBuf.clear()
                GLES30.glReadPixels(0, y, w, count, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, inHalfBuf)
                if (GLES30.glGetError() != GLES30.GL_NO_ERROR) return 0
                val ok = VulkanComputeBridge.runUltraGrainDirField(
                    inHalfBuf, outHalfBuf, w, count, field, rayCount, y
                ) { progress -> onProgress?.invoke((y + progress * count) / h) }
                if (!ok || isCancelled?.invoke() == true) return 0
                outHalfBuf.rewind()
                GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, y, w, count,
                    GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, outHalfBuf)
                if (GLES30.glGetError() != GLES30.GL_NO_ERROR) return 0
            }
            complete = true
            return ids[0]
        } finally {
            if (!complete) GLES30.glDeleteTextures(1, ids, 0)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glDeleteFramebuffers(1, intArrayOf(target.fbo), 0)
            GLES30.glDeleteTextures(1, intArrayOf(target.tex), 0)
        }
    }

    /**
     * Renders the untouched, demosaiced linear RAW image directly to sRGB with zero film
     * emulation, grain, halation, or LUTs — for instant Before/After comparison in Darkroom.
     */
    @Synchronized
    fun renderRawOriginal(
        frame: RawFrame,
        maxDimension: Int = 1280,
        cropUvRect: FloatArray = floatArrayOf(0f, 0f, 1f, 1f),
        targetViewportWidth: Int = 0,
        targetViewportHeight: Int = 0
    ): Bitmap? {
        ensureEglAndShaders()
        val safeMaxDim = maxDimension.coerceIn(64, maxTextureSize)
        val needReupload = cachedFrameRef !== frame || cachedMaxDim != safeMaxDim
        if (needReupload) {
            uploadAndLinearizeFrame(frame, safeMaxDim)
            cachedFrameRef = frame
            cachedMaxDim = safeMaxDim
            cachedChromaDenoise = -1f
        }

        val renderW = if (targetViewportWidth > 0) targetViewportWidth.coerceAtMost(maxTextureSize) else linearWidth
        val renderH = if (targetViewportHeight > 0) targetViewportHeight.coerceAtMost(maxTextureSize) else linearHeight
        ensureFinalFbo(renderW, renderH)

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, finalFbo)
        GLES30.glViewport(0, 0, renderW, renderH)
        GLES30.glUseProgram(progRawOriginal)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, bufATex)
        GLES30.glUniform1i(loc(progRawOriginal, "uRawLinearTex"), 0)
        GLES30.glUniform4f(
            loc(progRawOriginal, "uCropUvRect"),
            cropUvRect[0], cropUvRect[1], cropUvRect[2], cropUvRect[3]
        )
        drawQuad()
        GLES30.glFinish()
        return readFramebufferToBitmap(renderW, renderH, 1)
    }

    private fun tryDevelopWithVulkanUltraLab(
        settings: DevelopmentSettings,
        rayCount: Int,
        isCancelled: (() -> Boolean)?,
        onProgress: ((percent: Int, partialBitmap: Bitmap?, billionsDone: Float) -> Unit)?
    ): DevelopResult? {
        if (linearWidth <= 0 || linearHeight <= 0 || bufBFbo == 0) return null
        val byteCount = linearWidth.toLong() * linearHeight.toLong() * 4L * 4L
        if (byteCount > 280L * 1024L * 1024L) return null // safety guard against OOM

        val linBuf = try {
            ByteBuffer.allocateDirect(byteCount.toInt()).order(ByteOrder.nativeOrder())
        } catch (_: OutOfMemoryError) {
            return null
        }

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, bufBFbo)
        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 4)
        GLES30.glReadPixels(0, 0, linearWidth, linearHeight, GLES30.GL_RGBA, GLES30.GL_FLOAT, linBuf)
        val glErr = GLES30.glGetError()
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        if (glErr != GLES30.GL_NO_ERROR) {
            Log.w(TAG, "GL_FLOAT readback unsupported (0x${Integer.toHexString(glErr)}), falling back to GLES 3.0")
            return null
        }
        if (isCancelled?.invoke() == true) return null

        val totalCrystalsBillions =
            (linearWidth.toFloat() * linearHeight.toFloat() * rayCount.toFloat()) / 1_000_000_000f

        var vkBmp = VulkanComputeBridge.developUltraLab(
            linearFloatBuf = linBuf,
            width = linearWidth,
            height = linearHeight,
            settings = settings,
            rayCount = rayCount,
            onProgress = { frac ->
                val pct = (frac * 100f).toInt().coerceIn(0, 100)
                onProgress?.invoke(pct, null, totalCrystalsBillions * frac)
            }
        ) ?: return null

        if (isCancelled?.invoke() == true) {
            vkBmp.recycle()
            return null
        }

        // Apply optional post-sRGB 33^3 Output 3D LUT on top of Vulkan Ultra Lab output
        if (!settings.viewAsNegative && !settings.outputLutId.isNullOrBlank()) {
            val lutId = settings.outputLutId
            var activeLut: Lut3D? = null
            var activeCacheKey: String? = null
            if (lutId.startsWith("latent:")) {
                val lp = LatentProfileRepository.profileForId(lutId.removePrefix("latent:"))
                if (lp != null) {
                    val ev = settings.exposureEv
                    activeLut = lp.lutAtEv(ev)
                    activeCacheKey = "latent:${lp.id}:$ev"
                }
            } else {
                val lut = Lut3DRepository.lutForId(lutId)
                if (lut != null) {
                    activeLut = lut
                    activeCacheKey = "olut:$lutId"
                }
            }
            if (activeLut != null && activeCacheKey != null) {
                val texIds = IntArray(1)
                GLES30.glGenTextures(1, texIds, 0)
                val tmpTex = texIds[0]
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tmpTex)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
                GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, vkBmp, 0)

                lut3dRenderer.uploadLutIfNeeded(activeCacheKey, activeLut)
                ensureLutOutFbo(linearWidth, linearHeight)
                lut3dRenderer.render(
                    inputTexId = tmpTex,
                    targetFbo = lutOutFbo,
                    width = linearWidth,
                    height = linearHeight,
                    strength = 1.0f,
                    grainMatrix3x3 = null,
                    grainAmount = 0f,
                    drawQuad = ::drawQuad
                )
                GLES30.glFinish()
                val graded = readFramebufferToBitmap(linearWidth, linearHeight, 1)
                GLES30.glDeleteTextures(1, texIds, 0)
                vkBmp.recycle()
                vkBmp = graded
            }
        }

        return DevelopResult(vkBmp, totalCrystalsBillions)
    }

    /**
     * Frees the frame-sized GPU buffers (A, B, halation, final) and the cached frame reference while
     * keeping the EGL context and compiled shaders alive. Call when leaving the Darkroom so the
     * ~100-300 MB working set is not held while the camera preview is active (F-08).
     */
    @Synchronized
    fun releaseFrameCache() {
        if (!isInitialized) return
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
        deleteTexturesAndFbos()
        cachedFrameRef = null
        cachedMaxDim = 0
        cachedChromaDenoise = -1f
        readBuf = null
        readBufW = 0
        readBufRows = 0
        readInts = null
        linearWidth = 0
        linearHeight = 0
    }

    @Synchronized
    fun release() {
        if (!isInitialized) return
        deleteTexturesAndFbos()
        intArrayOf(
            progDemosaic, progDemosaicDngBlack, progDemosaicDngPhaseSpan, progLinearRgb16, progLinearize, progChromaDenoise,
            progHalationExtract, progBlur, progEmulsion, progRawOriginal
        ).forEach { if (it != 0) GLES30.glDeleteProgram(it) }
        progDemosaicDngBlack = 0
        progDemosaicDngPhaseSpan = 0
        if (quadVao != 0) GLES30.glDeleteVertexArrays(1, intArrayOf(quadVao), 0)
        if (quadVbo != 0) GLES30.glDeleteBuffers(1, intArrayOf(quadVbo), 0)
        // v3.4: delete the cached LUT textures while the EGL context is still current.
        if (spectralTex != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(spectralTex), 0)
            spectralTex = 0
            spectralData = null
        }
        if (curveLutTex != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(curveLutTex), 0)
            curveLutTex = 0
        }
        curveLutProfileId = null
        if (paperTexC1 != 0 || paperTexC2 != 0) {
            val ids = intArrayOf(paperTexC1, paperTexC2).filter { it != 0 }.toIntArray()
            GLES30.glDeleteTextures(ids.size, ids, 0)
            paperTexC1 = 0
            paperTexC2 = 0
        }
        paperLutKey = null
        paperLutN1 = 0
        paperLutN2 = 0
        lut3dRenderer.release()

        EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
        if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) EGL14.eglTerminate(eglDisplay)

        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
        cachedFrameRef = null
        cachedMaxDim = 0
        uniformCache.clear()
        readBuf = null
        readBufW = 0
        readBufRows = 0
        readInts = null
        isInitialized = false
    }

    /**
     * Uploads (or reuses) the 512x4 RGBA16F 1D curve LUT for [profile]. Returns false when no
     * sampled profile is available (analytic fallback). The texture is kept NEAREST-filtered:
     * the emulsion shader performs its own linear interpolation via texelFetch.
     */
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
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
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

    /** Uploads (or reuses) the stock-matched C1+C2 paper LUT pair. Returns false for analytic fallback. */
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

    private fun ensureEglAndShaders() {
        if (isInitialized) {
            EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
            return
        }

        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            throw RuntimeException("EGL initialize failed")
        }

        val configAttribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT or 0x0040,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0)
        val config = configs[0] ?: throw RuntimeException("No suitable EGLConfig found")

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            throw RuntimeException("Failed to create OpenGL ES 3.0 context")
        }

        val pbufferAttribs = intArrayOf(EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, config, pbufferAttribs, 0)
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)

        val maxTex = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxTex, 0)
        maxTextureSize = if (maxTex[0] > 0) maxTex[0] else 4096
        probeHdrRenderTarget()
        probe16BitReadback()

        progDemosaic = buildProgram(FilmShaders.FULLSCREEN_VERT, FilmShaders.DEMOSAIC_BAYER_FRAG)
        progLinearRgb16 = buildProgram(FilmShaders.FULLSCREEN_VERT, FilmShaders.LINEAR_RGB16_FRAG)
        progLinearize = buildProgram(FilmShaders.FULLSCREEN_VERT, FilmShaders.LINEARIZE_BITMAP_FRAG)
        progChromaDenoise = buildProgram(FilmShaders.FULLSCREEN_VERT, FilmShaders.CHROMA_DENOISE_FRAG)
        progHalationExtract = buildProgram(FilmShaders.FULLSCREEN_VERT, FilmShaders.HALATION_EXTRACT_FRAG)
        progBlur = buildProgram(FilmShaders.FULLSCREEN_VERT, FilmShaders.GAUSSIAN_BLUR_FRAG)
        progEmulsion = buildProgram(FilmShaders.FULLSCREEN_VERT, FilmShaders.SILVER_EMULSION_FRAG)
        progRawOriginal = buildProgram(FilmShaders.FULLSCREEN_VERT, FilmShaders.RAW_ORIGINAL_FRAG)

        setupQuad()
        isInitialized = true
        val renderer = GLES30.glGetString(GLES30.GL_RENDERER) ?: "unknown"
        val vendor = GLES30.glGetString(GLES30.GL_VENDOR) ?: "unknown"
        val hdrFlag = hdrInternalFormat == GLES30.GL_RGBA16F
        com.silverlab.film.debug.DebugLogExporter.gpuRendererInfo = "$vendor / $renderer (HDR16F=$hdrFlag, maxTex=$maxTextureSize)"
        com.silverlab.film.debug.DebugLogExporter.log("GPU", "FilmGpuEngine v0.38 initialized: $renderer, HDR=$hdrFlag, maxTex=$maxTextureSize")
        Log.i(TAG, "FilmGpuEngine v0.38 initialized (HDR=$hdrFlag, maxTex=$maxTextureSize)")
    }

    /** Selects RGBA16F when the driver can render to it, otherwise falls back to RGBA8. */
    private fun probeHdrRenderTarget() {
        val tex = IntArray(1)
        val fbo = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        GLES30.glGenFramebuffers(1, fbo, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[0])
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, 4, 4, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo[0])
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex[0], 0)
        val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDeleteFramebuffers(1, fbo, 0)
        GLES30.glDeleteTextures(1, tex, 0)
        if (status == GLES30.GL_FRAMEBUFFER_COMPLETE) {
            hdrInternalFormat = GLES30.GL_RGBA16F
            hdrFormat = GLES30.GL_RGBA
            hdrType = GLES30.GL_HALF_FLOAT
        } else {
            Log.w(TAG, "RGBA16F render targets unsupported (0x${Integer.toHexString(status)}), falling back to RGBA8")
            hdrInternalFormat = GLES30.GL_RGBA8
            hdrFormat = GLES30.GL_RGBA
            hdrType = GLES30.GL_UNSIGNED_BYTE
        }
    }

    /**
     * Roadmap 1.2: probes whether an RGBA16F framebuffer can be read back with 16-bit precision.
     * GLES 3.0 may only support RGBA/UNSIGNED_BYTE reads on some drivers. If neither higher
     * precision read is verified, JPEG/preview still work but PNG16/TIFF16 must not be written.
     */
    private fun probe16BitReadback() {
        read16Mode = null
        if (hdrInternalFormat != GLES30.GL_RGBA16F) return
        val tex = IntArray(1)
        val fbo = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        GLES30.glGenFramebuffers(1, fbo, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[0])
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, 2, 2, 0,
            GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null
        )
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo[0])
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D, tex[0], 0
        )
        if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE) {
            GLES30.glViewport(0, 0, 2, 2)
            val rgb = HiBitExportPrecision.probeRgb
            GLES30.glClearColor(rgb[0], rgb[1], rgb[2], 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            GLES30.glFinish()

            val floatBuf = ByteBuffer.allocateDirect(4 * 4).order(ByteOrder.nativeOrder())
            val errBeforeFloat = GLES30.glGetError()
            if (errBeforeFloat == GLES30.GL_NO_ERROR) {
                GLES30.glReadPixels(0, 0, 1, 1, GLES30.GL_RGBA, GLES30.GL_FLOAT, floatBuf)
            }
            val errFloat = if (errBeforeFloat == GLES30.GL_NO_ERROR) GLES30.glGetError() else errBeforeFloat
            if (errFloat == GLES30.GL_NO_ERROR) {
                floatBuf.rewind()
                val r = floatBuf.float
                val g = floatBuf.float
                val b = floatBuf.float
                if (HiBitExportPrecision.matchesProbe(r, g, b)) read16Mode = HiBitExportPrecision.Readback.FLOAT
            }
            if (read16Mode == null && errBeforeFloat == GLES30.GL_NO_ERROR &&
                GLES30.glGetError() == GLES30.GL_NO_ERROR) {
                val halfBuf = ByteBuffer.allocateDirect(4 * 2).order(ByteOrder.nativeOrder())
                GLES30.glReadPixels(0, 0, 1, 1, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, halfBuf)
                val errHalf = GLES30.glGetError()
                if (errHalf == GLES30.GL_NO_ERROR) {
                    halfBuf.rewind()
                    val r = Rgb16Pack.halfToFloat(halfBuf.short.toInt() and 0xFFFF)
                    val g = Rgb16Pack.halfToFloat(halfBuf.short.toInt() and 0xFFFF)
                    val b = Rgb16Pack.halfToFloat(halfBuf.short.toInt() and 0xFFFF)
                    if (HiBitExportPrecision.matchesProbe(r, g, b)) read16Mode = HiBitExportPrecision.Readback.HALF
                }
            }
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDeleteFramebuffers(1, fbo, 0)
        GLES30.glDeleteTextures(1, tex, 0)
        Log.i(TAG, "16-bit RGBA16F read-back mode=$read16Mode (null=no print-master export)")
    }

    private fun loc(prog: Int, name: String): Int {
        val key = "$prog/$name"
        return uniformCache.getOrPut(key) { GLES30.glGetUniformLocation(prog, name) }
    }

    private fun setupQuad() {
        val vertices = floatArrayOf(
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f
        )
        val vaos = IntArray(1)
        val vbos = IntArray(1)
        GLES30.glGenVertexArrays(1, vaos, 0)
        GLES30.glGenBuffers(1, vbos, 0)
        quadVao = vaos[0]
        quadVbo = vbos[0]

        GLES30.glBindVertexArray(quadVao)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quadVbo)
        val fb: FloatBuffer = ByteBuffer.allocateDirect(vertices.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().put(vertices)
        fb.position(0)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, vertices.size * 4, fb, GLES30.GL_STATIC_DRAW)

        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, 8)
        GLES30.glBindVertexArray(0)
    }

    private fun ensureFinalFbo(w: Int, h: Int, use16: Boolean = false) {
        val want16 = use16 && hdrInternalFormat == GLES30.GL_RGBA16F
        if (finalFbo != 0 && finalW == w && finalH == h && finalIs16 == want16) return
        if (finalFbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(finalFbo), 0)
        if (finalTex != 0) GLES30.glDeleteTextures(1, intArrayOf(finalTex), 0)
        finalFbo = 0; finalTex = 0; finalIs16 = false
        val fin = if (want16) {
            createFboChecked(w, h, GLES30.GL_RGBA16F, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT)
        } else {
            createFboChecked(w, h, GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE)
        }
        finalFbo = fin.fbo
        finalTex = fin.tex
        finalW = w
        finalH = h
        finalIs16 = fin.isHalfFloat
    }

    private fun ensureLutOutFbo(w: Int, h: Int, use16: Boolean = false) {
        val want16 = use16 && hdrInternalFormat == GLES30.GL_RGBA16F
        if (lutOutFbo != 0 && lutOutW == w && lutOutH == h && lutOutIs16 == want16) return
        if (lutOutFbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(lutOutFbo), 0)
        if (lutOutTex != 0) GLES30.glDeleteTextures(1, intArrayOf(lutOutTex), 0)
        lutOutFbo = 0; lutOutTex = 0; lutOutIs16 = false
        val out = if (want16) {
            createFboChecked(w, h, GLES30.GL_RGBA16F, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT)
        } else {
            createFboChecked(w, h, GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE)
        }
        lutOutFbo = out.fbo
        lutOutTex = out.tex
        lutOutW = w
        lutOutH = h
        lutOutIs16 = out.isHalfFloat
    }

    /** Reusable read-back buffer holding [w] x [rows] RGBA8 pixels (>= requested capacity). */
    private fun ensureReadBuffer(w: Int, rows: Int): ByteBuffer {
        val need = w * rows * 4
        val existing = readBuf
        if (existing != null && existing.capacity() >= need && readBufW == w) {
            existing.rewind()
            return existing
        }
        val buf = ByteBuffer.allocateDirect(maxOf(need, w * 256 * 4)).order(ByteOrder.nativeOrder())
        readBuf = buf
        readBufW = w
        readBufRows = 0
        buf.rewind()
        return buf
    }

    /**
     * Reads the currently bound framebuffer into a new ARGB_8888 Bitmap using row strips, so the
     * persistent read-back scratch stays around 4 MB instead of a full 4096x4096 frame (~64 MB).
     * [downsample] > 1 picks every Nth column/row (used for lightweight progress snapshots).
     * Row order matches the previous full-frame `copyPixelsFromBuffer` path (bitmap row index ==
     * GL read row index), preserving the engine's existing orientation convention.
     */
    private fun readFramebufferToBitmap(srcW: Int, srcH: Int, downsample: Int = 1): Bitmap {
        val ds = downsample.coerceIn(1, maxOf(1, minOf(srcW, srcH)))
        val outW = (srcW / ds).coerceAtLeast(1)
        val outH = (srcH / ds).coerceAtLeast(1)
        val targetPixels = 1024 * 1024
        val maxRows = ((targetPixels / srcW.coerceAtLeast(1)) / ds) * ds
        val stripRows = minOf(srcH, maxOf(ds, maxRows.coerceAtLeast(ds)))
        val buf = ensureReadBuffer(srcW, stripRows)
        var ints = readInts
        if (ints == null || ints.size < srcW * stripRows) {
            ints = IntArray(srcW * stripRows)
            readInts = ints
        }
        val maxOutRows = (stripRows + ds - 1) / ds
        if (ints.size < outW * maxOutRows) {
            ints = IntArray(maxOf(ints.size, outW * maxOutRows))
            readInts = ints
        }
        val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        var glY = 0
        while (glY < srcH) {
            val sh = minOf(stripRows, srcH - glY)
            buf.rewind()
            GLES30.glReadPixels(0, glY, srcW, sh, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
            buf.rewind()
            val firstJ = (ds - (glY % ds)) % ds
            var outRows = 0
            var j = firstJ
            while (j < sh) {
                val base = j * srcW * 4
                val o = outRows * outW
                if (ds == 1) {
                    for (x in 0 until outW) {
                        val p = base + x * 4
                        val r = buf.get(p).toInt() and 0xFF
                        val g = buf.get(p + 1).toInt() and 0xFF
                        val b = buf.get(p + 2).toInt() and 0xFF
                        val a = buf.get(p + 3).toInt() and 0xFF
                        ints[o + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
                    }
                } else {
                    for (x in 0 until outW) {
                        val p = base + x * ds * 4
                        val r = buf.get(p).toInt() and 0xFF
                        val g = buf.get(p + 1).toInt() and 0xFF
                        val b = buf.get(p + 2).toInt() and 0xFF
                        val a = buf.get(p + 3).toInt() and 0xFF
                        ints[o + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
                outRows++
                j += ds
            }
            if (outRows > 0) {
                val bitmapY = glY / ds
                val rowsToWrite = minOf(outRows, outH - bitmapY)
                if (rowsToWrite > 0) {
                    bmp.setPixels(ints, 0, outW, 0, bitmapY, outW, rowsToWrite)
                }
            }
            glY += sh
        }
        return bmp
    }

    /** One transient row per axis, no second raster and no dependence on EXIF rotation. */
    private fun bindDngBlackDeltas(delta: DngBlackDeltas, width: Int, height: Int, program: Int, ids: IntArray) {
        checkDngBlackGl("before texture upload")
        val pitch = maxOf(width, height)
        check((delta.horizontal?.size ?: width) == width && (delta.vertical?.size ?: height) == height)
        val packed = ByteBuffer.allocateDirect(pitch * 2 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (i in 0 until pitch) packed.put(delta.horizontal?.getOrNull(i) ?: 0f)
        for (i in 0 until pitch) packed.put(delta.vertical?.getOrNull(i) ?: 0f)
        packed.position(0)
        GLES30.glGenTextures(1, ids, 0)
        check(ids[0] != 0) { "Could not allocate DNG black-level texture" }
        // Unit 0 is unsigned raw; unit 1 is the existing optional lens shading map.
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ids[0])
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        // Float rows are already divisible by the current unpack alignment (2 or 4).
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R32F, pitch, 2, 0, GLES30.GL_RED, GLES30.GL_FLOAT, packed)
        GLES30.glUniform1i(loc(program, "uDngBlackDeltas"), 2)
        GLES30.glUniform1f(loc(program, "uDngWhiteSpan"), delta.whiteSpan)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        checkDngBlackGl("texture upload")
    }

    private fun checkDngBlackGl(stage: String) {
        val error = GLES30.glGetError()
        check(error == GLES30.GL_NO_ERROR) { "DNG black-level $stage: GL 0x${error.toString(16)}" }
    }

    private fun uploadAndLinearizeFrame(frame: RawFrame, maxDimension: Int, minimumSize: Int = 64) {
        deleteTexturesAndFbos()

        val rotated = frame.rotationDegrees == 90 || frame.rotationDegrees == 270
        val srcW = if (rotated) frame.height else frame.width
        val srcH = if (rotated) frame.width else frame.height

        val scale = if (maxOf(srcW, srcH) > maxDimension) {
            maxDimension.toFloat() / maxOf(srcW, srcH).toFloat()
        } else 1.0f

        linearWidth = (srcW * scale).toInt().coerceAtLeast(minimumSize)
        linearHeight = (srcH * scale).toInt().coerceAtLeast(minimumSize)
        halWidth = (linearWidth / 4).coerceAtLeast(32)
        halHeight = (linearHeight / 4).coerceAtLeast(32)

        val rawLin = createFboChecked(linearWidth, linearHeight, hdrInternalFormat, hdrFormat, hdrType)
        bufAFbo = rawLin.fbo
        bufATex = rawLin.tex
        rawLinearIs16 = rawLin.isHalfFloat

        val lin = createFboChecked(linearWidth, linearHeight, hdrInternalFormat, hdrFormat, hdrType)
        bufBFbo = lin.fbo
        bufBTex = lin.tex
        denoisedLinearIs16 = lin.isHalfFloat

        val halA = createFboChecked(halWidth, halHeight, hdrInternalFormat, hdrFormat, hdrType)
        halationFboA = halA.fbo
        halationTexA = halA.tex
        val halB = createFboChecked(halWidth, halHeight, hdrInternalFormat, hdrFormat, hdrType)
        halationFboB = halB.fbo
        halationTexB = halB.tex
        halationIs16 = halA.isHalfFloat && halB.isHalfFloat

        if (frame.isPureBayer && frame.bayerData != null) {
            val dngBlack = frame.dngBlackDeltas
            val demosaic = when {
                dngBlack == null -> progDemosaic
                dngBlack.hasAxes -> {
                    if (progDemosaicDngBlack == 0) progDemosaicDngBlack = buildProgram(
                        FilmShaders.FULLSCREEN_VERT, FilmShaders.DEMOSAIC_DNG_BLACK_FRAG
                    )
                    progDemosaicDngBlack
                }
                else -> {
                    if (progDemosaicDngPhaseSpan == 0) progDemosaicDngPhaseSpan = buildProgram(
                        FilmShaders.FULLSCREEN_VERT, FilmShaders.DEMOSAIC_DNG_PHASE_SPAN_FRAG
                    )
                    progDemosaicDngPhaseSpan
                }
            }
            val rawTexIds = IntArray(1)
            val blackTexIds = if (dngBlack?.hasAxes == true) IntArray(1) else null
            var lsmTex = 0
            try {
                GLES30.glGenTextures(1, rawTexIds, 0)
                val rawTex = rawTexIds[0]
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTex)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 2)

                val sb: ShortBuffer = ByteBuffer.allocateDirect(frame.bayerData.size * 2)
                    .order(ByteOrder.nativeOrder()).asShortBuffer()
                sb.put(frame.bayerData)
                sb.position(0)

                GLES30.glTexImage2D(
                    GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R16UI,
                    frame.width, frame.height, 0,
                    GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_SHORT, sb
                )

                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, bufAFbo)
                GLES30.glViewport(0, 0, linearWidth, linearHeight)
                GLES30.glUseProgram(demosaic)

                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTex)
                GLES30.glUniform1i(loc(demosaic, "uRawTex"), 0)
                GLES30.glUniform2i(loc(demosaic, "uRawSize"), frame.width, frame.height)
                GLES30.glUniform1i(loc(demosaic, "uCfaPattern"), frame.cfaPattern.code)
                val blackRemainder = dngBlack?.phaseBlackRemainder
                if (dngBlack != null && blackRemainder != null) {
                    GLES30.glUniform4f(loc(demosaic, "uBlackLevel"), dngBlack.phaseBlackAnchor(0),
                        dngBlack.phaseBlackAnchor(1), dngBlack.phaseBlackAnchor(2), dngBlack.phaseBlackAnchor(3))
                    GLES30.glUniform4f(loc(demosaic, "uDngBlackRemainder"), blackRemainder[0],
                        blackRemainder[1], blackRemainder[2], blackRemainder[3])
                    GLES30.glUniform1f(loc(demosaic, "uDngWhiteSpan"), dngBlack.whiteSpan)
                } else {
                    val black = dngBlack?.baseBlack ?: frame.blackLevel
                    GLES30.glUniform4f(loc(demosaic, "uBlackLevel"), black[0], black[1], black[2], black[3])
                    if (dngBlack == null) GLES30.glUniform1f(loc(demosaic, "uWhiteLevel"), frame.whiteLevel)
                }
                GLES30.glUniform3f(
                    loc(demosaic, "uWbGains"),
                    frame.wbGains[0], frame.wbGains[1], frame.wbGains[2]
                )
                GLES30.glUniformMatrix3fv(
                    loc(demosaic, "uColorMatrix"),
                    1, false, toGlMat3(frame.colorMatrix), 0
                )
                GLES30.glUniform1i(loc(demosaic, "uRotation"), frame.rotationDegrees)

                // v3.6: Upload Camera2 Lens Shading Map if present (fixes edge color tint / vignette on RAW sensors)
                val lsm = frame.lensShadingMap
                // v0.39.2 audit: Camera2 STATISTICS_LENS_SHADING_CORRECTION_MAP on OnePlus PJZ110 is not
                // usable as a multiplicative gain here (median ~2.0 while the image centre is ~1.0, and
                // the sampled centre picked up ~2x gain -> RAW linear median doubled, +1 EV mismatch
                // against the saved DNG/ExposureMatcher). Apply it only behind an opt-in flag until the
                // grid orientation/normalisation is calibrated per device.
                if (APPLY_LENS_SHADING_MAP && lsm != null && frame.lsmWidth > 0 && frame.lsmHeight > 0 && lsm.size >= frame.lsmWidth * frame.lsmHeight * 4) {
                    val lsmIds = IntArray(1)
                    GLES30.glGenTextures(1, lsmIds, 0)
                    lsmTex = lsmIds[0]
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lsmTex)
                    GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
                    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
                    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
                    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
                    val normLsm = normalizeLensShadingMap(lsm, frame.lsmWidth, frame.lsmHeight)
                    val lsmFb = ByteBuffer.allocateDirect(normLsm.size * 4)
                        .order(ByteOrder.nativeOrder()).asFloatBuffer().put(normLsm)
                    lsmFb.position(0)
                    GLES30.glTexImage2D(
                        GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F,
                        frame.lsmWidth, frame.lsmHeight, 0,
                        GLES30.GL_RGBA, GLES30.GL_FLOAT, lsmFb
                    )
                    GLES30.glUniform1i(loc(demosaic, "uLensShadingTex"), 1)
                    GLES30.glUniform1i(loc(demosaic, "uHasLensShading"), 1)
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                } else {
                    // The sampler must not default to texture unit 0: unit 0 holds the R16UI raw
                    // texture (usampler2D), and two different sampler types on one unit is undefined
                    // in GLES (Adreno returned an all-zero demosaic when LSM was disabled this way).
                    GLES30.glUniform1i(loc(demosaic, "uLensShadingTex"), 1)
                    GLES30.glUniform1i(loc(demosaic, "uHasLensShading"), 0)
                }

                if (dngBlack != null && blackTexIds != null) {
                    bindDngBlackDeltas(dngBlack, frame.width, frame.height, demosaic, blackTexIds)
                }
                drawQuad()
                if (dngBlack != null) checkDngBlackGl("demosaic")
            } finally {
                if (blackTexIds != null) {
                    if (blackTexIds[0] != 0) GLES30.glDeleteTextures(1, blackTexIds, 0)
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                }
                if (lsmTex != 0) GLES30.glDeleteTextures(1, intArrayOf(lsmTex), 0)
                if (rawTexIds[0] != 0) GLES30.glDeleteTextures(1, rawTexIds, 0)
            }
        } else if (frame.isLinearRgb16 && frame.linearRgb16Data != null) {
            val numPx = frame.width * frame.height
            val rgba16 = ShortArray(numPx * 4)
            val src = frame.linearRgb16Data
            for (i in 0 until numPx) {
                rgba16[i * 4] = src[i * 3]
                rgba16[i * 4 + 1] = src[i * 3 + 1]
                rgba16[i * 4 + 2] = src[i * 3 + 2]
                rgba16[i * 4 + 3] = 0
            }

            val rgbTexIds = IntArray(1)
            GLES30.glGenTextures(1, rgbTexIds, 0)
            val rgbTex = rgbTexIds[0]
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rgbTex)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)

            val sb: ShortBuffer = ByteBuffer.allocateDirect(rgba16.size * 2)
                .order(ByteOrder.nativeOrder()).asShortBuffer()
            sb.put(rgba16)
            sb.position(0)

            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16UI,
                frame.width, frame.height, 0,
                GLES30.GL_RGBA_INTEGER, GLES30.GL_UNSIGNED_SHORT, sb
            )

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, bufAFbo)
            GLES30.glViewport(0, 0, linearWidth, linearHeight)
            GLES30.glUseProgram(progLinearRgb16)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rgbTex)
            GLES30.glUniform1i(loc(progLinearRgb16, "uRgb16Tex"), 0)
            GLES30.glUniform2i(loc(progLinearRgb16, "uRawSize"), frame.width, frame.height)
            GLES30.glUniform3f(
                loc(progLinearRgb16, "uBlackLevel"),
                frame.blackLevel[0], frame.blackLevel[1], frame.blackLevel[2]
            )
            GLES30.glUniform1f(loc(progLinearRgb16, "uWhiteLevel"), frame.whiteLevel)
            GLES30.glUniform3f(
                loc(progLinearRgb16, "uWbGains"),
                frame.wbGains[0], frame.wbGains[1], frame.wbGains[2]
            )
            GLES30.glUniformMatrix3fv(
                loc(progLinearRgb16, "uColorMatrix"),
                1, false, toGlMat3(frame.colorMatrix), 0
            )
            GLES30.glUniform1i(loc(progLinearRgb16, "uRotation"), frame.rotationDegrees)

            drawQuad()
            GLES30.glDeleteTextures(1, rgbTexIds, 0)
        } else if (frame.linearBitmap != null) {
            val bmpTexIds = IntArray(1)
            GLES30.glGenTextures(1, bmpTexIds, 0)
            val bmpTex = bmpTexIds[0]
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, bmpTex)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, frame.linearBitmap, 0)

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, bufAFbo)
            GLES30.glViewport(0, 0, linearWidth, linearHeight)
            GLES30.glUseProgram(progLinearize)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, bmpTex)
            GLES30.glUniform1i(loc(progLinearize, "uBitmapTex"), 0)

            drawQuad()
            GLES30.glDeleteTextures(1, bmpTexIds, 0)
        }
    }

    private fun runChromaDenoise(strength: Float, frame: RawFrame) {
        // Pass 1.5: edge-preserving CMOS chroma denoiser: bufA (raw linear, immutable) -> bufB.
        // Turbidity/chemical field (former pass 2.5) is evaluated inline in pass 3 from bufB.
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, bufBFbo)
        GLES30.glViewport(0, 0, linearWidth, linearHeight)
        GLES30.glUseProgram(progChromaDenoise)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, bufATex)
        GLES30.glUniform1i(loc(progChromaDenoise, "uRawLinearTex"), 0)
        GLES30.glUniform2f(
            loc(progChromaDenoise, "uTexelSize"),
            1.0f / linearWidth.toFloat(),
            1.0f / linearHeight.toFloat()
        )
        GLES30.glUniform1f(loc(progChromaDenoise, "uStrength"), strength)
        val noise = frame.sensorNoise?.chroma(frame)
        GLES30.glUniform2f(loc(progChromaDenoise, "uSensorNoise"), noise?.get(0) ?: 0f, noise?.get(1) ?: 0f)
        drawQuad()
    }

    private fun renderHalation(settings: DevelopmentSettings, useVulkanFft: Boolean = false, hp5Ev: Float = 0f) {
        val stock = settings.stock

        if (useVulkanFft && stock.halationStrength * settings.halationScale > 0.005f) {
            // Render highlights into a temporary 512x512 RGBA16F FBO, run Vulkan 2D Radix-2 FFT PSF,
            // and upload the physical Lorentzian halation map straight into halationTexA.
            val (fftFbo, fftTex) = createFbo(512, 512, hdrInternalFormat, hdrFormat, hdrType)
            try {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fftFbo)
                GLES30.glViewport(0, 0, 512, 512)
                GLES30.glUseProgram(progHalationExtract)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, bufBTex)
                GLES30.glUniform1i(loc(progHalationExtract, "uLinearTex"), 0)
                GLES30.glUniform1f(loc(progHalationExtract, "uThreshold"), stock.halationThreshold)
                GLES30.glUniform1f(loc(progHalationExtract, "uExposureEv"), settings.exposureEv + hp5Ev)
                drawQuad()

                val buf = ByteBuffer.allocateDirect(512 * 512 * 4 * 4).order(ByteOrder.nativeOrder())
                GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 4)
                GLES30.glReadPixels(0, 0, 512, 512, GLES30.GL_RGBA, GLES30.GL_FLOAT, buf)
                val err = GLES30.glGetError()
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

                val aspect = linearWidth.toFloat() / linearHeight.coerceAtLeast(1).toFloat()
                if (err == GLES30.GL_NO_ERROR && VulkanComputeBridge.runFftHalationInPlace(buf, aspect, stock)) {
                    buf.rewind()
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, halationTexA)
                    GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
                    GLES30.glTexImage2D(
                        GLES30.GL_TEXTURE_2D, 0, hdrInternalFormat,
                        512, 512, 0,
                        GLES30.GL_RGBA, GLES30.GL_FLOAT, buf
                    )
                    halWidth = 512
                    halHeight = 512
                    return
                }
            } finally {
                GLES30.glDeleteFramebuffers(1, intArrayOf(fftFbo), 0)
                GLES30.glDeleteTextures(1, intArrayOf(fftTex), 0)
            }
        }

        // Standard separable Gaussian halation fallback (re-ensure halationTexA size matches halWidth/halHeight)
        val expectedHalW = (linearWidth / 4).coerceAtLeast(32)
        val expectedHalH = (linearHeight / 4).coerceAtLeast(32)
        if (halWidth != expectedHalW || halHeight != expectedHalH) {
            halWidth = expectedHalW
            halHeight = expectedHalH
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, halationTexA)
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, hdrInternalFormat, halWidth, halHeight, 0, hdrFormat, hdrType, null)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, halationTexB)
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, hdrInternalFormat, halWidth, halHeight, 0, hdrFormat, hdrType, null)
        }

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, halationFboA)
        GLES30.glViewport(0, 0, halWidth, halHeight)
        GLES30.glUseProgram(progHalationExtract)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, bufBTex)
        GLES30.glUniform1i(loc(progHalationExtract, "uLinearTex"), 0)
        GLES30.glUniform1f(loc(progHalationExtract, "uThreshold"), stock.halationThreshold)
        // Halation follows the light actually reaching the film (exposure only, not tank push)
        GLES30.glUniform1f(loc(progHalationExtract, "uExposureEv"), settings.exposureEv + hp5Ev)
        drawQuad()

        GLES30.glUseProgram(progBlur)
        val texLoc = loc(progBlur, "uTex")
        val dirLoc = loc(progBlur, "uDirection")

        // v0.39.2: radii are calibrated for the 512-px preview halation buffer (linearWidth 2048).
        // HQ/export uses a 1024-px halation buffer at 4096; without this scale the Gaussian halo
        // covered half the physical image width and "disappeared" in HQ renders.
        val radiusScale = (halWidth / 512f).coerceAtLeast(0.5f)
        val radii = floatArrayOf(1.6f * radiusScale, 3.4f * radiusScale)
        for (radius in radii) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, halationFboB)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, halationTexA)
            GLES30.glUniform1i(texLoc, 0)
            GLES30.glUniform2f(dirLoc, radius / halWidth.toFloat(), 0f)
            drawQuad()

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, halationFboA)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, halationTexB)
            GLES30.glUniform1i(texLoc, 0)
            GLES30.glUniform2f(dirLoc, 0f, radius / halHeight.toFloat())
            drawQuad()
        }
    }

    private fun renderEmulsionToBitmap(
        settings: DevelopmentSettings,
        sceneCct: Int,
        cropUvRect: FloatArray,
        renderW: Int,
        renderH: Int,
        monteCarloSamples: Int,
        field: GrainField,
        sourceRaster: Rms48Geometry,
        grainMat: FloatArray?,
        vkGrainDirTex: Int = 0,
        isCancelled: (() -> Boolean)?,
        onProgress: ((percent: Int, partialBitmap: Bitmap?, billionsDone: Float) -> Unit)?,
        densityTarget: Int = 0,
        hdrOutput: Boolean = false,
        on16BitStrip: Rgb16StripSink? = null,
        hp5Ev: Float = 0f,
        makeMasterPreview: Boolean = true
    ): FrameResult? {
        val stock = settings.stock
        val scanner = settings.scanner
        val p = progEmulsion
        val filmBalance = ColorScience.filmBalanceGains(sceneCct, stock.balanceCct, settings.scannerWb)

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, if (densityTarget != 0) densityTarget else finalFbo)
        GLES30.glUseProgram(p)

        // Prepare curve & paper LUTs BEFORE binding texture units 0..4 so texture uploads can
        // never clobber GL_TEXTURE1 (uHalationTex) when switching stocks (fixes orange rect artifact).
        val profile = FilmProfileRepository.profileFor(stock)
        val hasSampledProfile = ensureCurveLut(profile)
        val scan = com.silverlab.film.engine.ScanCalibration.matrix(settings, profile)
        // IT8 matrices were fitted on the legacy exposure pipeline.
        val spectrum = if (settings.spectral81 && scan == null && hasSampledProfile)
            profile?.physical?.spectrum else null
        val print = if (spectrum != null && !settings.viewAsNegative)
            profile?.spectralPrint?.takeIf { it.scannerId == scanner.id } else null
        val dyes = if (settings.viewAsNegative) spectrum?.dyeTexture else print?.texture
        GLES30.glUniform1i(loc(p, "uSpectralPrint"), if (print != null) 1 else 0)
        GLES30.glUniform1i(loc(p, "uUse81"), if (spectrum != null) 1 else 0)
        GLES30.glUniform1i(loc(p, "uUseDyes"), if (dyes != null) 1 else 0)
        GLES30.glUniform1i(loc(p, "uDyeTex"), if (dyes != null) 6 else 0)
        if (dyes != null) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE6)
            if (spectralTex == 0) {
                val ids = IntArray(1)
                GLES30.glGenTextures(1, ids, 0)
                spectralTex = ids[0]
            }
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, spectralTex)
            if (dyes !== spectralData) {
                val buf = ByteBuffer.allocateDirect(dyes.size*4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                buf.put(dyes).rewind()
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
                GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA32F,
                    SpectralModel.N, 2, 0, GLES30.GL_RGBA, GLES30.GL_FLOAT, buf)
                spectralData = dyes
            }
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        }
        GLES30.glUniform1i(loc(p, "uInspectD65"), if (scan != null) 1 else 0)
        if (scan != null) GLES30.glUniformMatrix3fv(loc(p, "uScanNetD"), 1, false, toGlMat3(scan), 0)
        val paperLutPair = if (settings.viewAsNegative) null else PaperLutRepository.renderPairFor(stock, scanner)
        val hasPaperLut = ensurePaperLut(paperLutPair)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        // Ordinary emulsion reads denoised linear B. The early D-76 reference
        // bypasses that pass and must read the original oriented linear buffer A.
        // In particular, a cold high-bit/native-density export has no valid B.
        val d76Linear = settings.referenceD76Minutes != null
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, if (d76Linear) bufATex else bufBTex)
        GLES30.glUniform1i(loc(p, "uTurbidTex"), 0)
        GLES30.glUniform1i(loc(p, "uD76Linear"), 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, halationTexA)
        GLES30.glUniform1i(loc(p, "uHalationTex"), 1)

        // v3.4: sampled film profile (1D curve LUT) + optional sampled paper LUT stage
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, curveLutTex)
        GLES30.glUniform1i(loc(p, "uCurveLut"), 2)
        GLES30.glUniform1i(loc(p, "uHasSampledProfile"), if (hasSampledProfile) 1 else 0)
        val pushScale = ProfileCurveLut.pushScale(settings.chemicalPushStops)
        GLES30.glUniform1f(loc(p, "uPushScale"), pushScale)
        if (hasSampledProfile && profile != null) {
            val w = profile.whiteNormalizedDensity()
            GLES30.glUniform3f(loc(p, "uDWhiteRaw"), w[0], w[1], w[2])
            GLES30.glUniform3fv(loc(p, "uCurveMin"), 1, FloatArray(3) { profile.curveForChannel(it).densityMin }, 0)
            GLES30.glUniform3fv(loc(p, "uCurveMax"), 1, FloatArray(3) { profile.curveForChannel(it).densityMax }, 0)
        } else {
            GLES30.glUniform3f(loc(p, "uDWhiteRaw"), 0f, 0f, 0f)
        }
        GLES30.glUniform1i(loc(p, "uHasPaperLut"), if (hasPaperLut) 1 else 0)
        // Always bind the sampler3D units to dedicated texture units so no sampler aliases unit 0.
        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, paperTexC1)
        GLES30.glUniform1i(loc(p, "uPaperLutC1"), 3)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE4)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, paperTexC2)
        GLES30.glUniform1i(loc(p, "uPaperLutC2"), 4)
        if (hasPaperLut && paperLutPair != null) {
            val c1 = paperLutPair.c1
            val c2 = paperLutPair.c2
            val cal = paperLutPair.computeEnlargerCalibration(profile)
            GLES30.glUniform3f(loc(p, "uC1InLo"), c1.inLo[0], c1.inLo[1], c1.inLo[2])
            GLES30.glUniform3f(loc(p, "uC1InHi"), c1.inHi[0], c1.inHi[1], c1.inHi[2])
            GLES30.glUniform3f(loc(p, "uC2InLo"), c2.inLo[0], c2.inLo[1], c2.inLo[2])
            GLES30.glUniform3f(loc(p, "uC2InHi"), c2.inHi[0], c2.inHi[1], c2.inHi[2])
            GLES30.glUniform1f(loc(p, "uC1N"), paperLutN1.toFloat())
            GLES30.glUniform1f(loc(p, "uC2N"), paperLutN2.toFloat())
            GLES30.glUniform3f(loc(p, "uPaperDensityScale"), cal.densityScale[0], cal.densityScale[1], cal.densityScale[2])
            GLES30.glUniform3f(loc(p, "uPaperPrinterBias"), cal.printerBias[0], cal.printerBias[1], cal.printerBias[2])
            GLES30.glUniform3fv(loc(p, "uPaperMidLogE"), 1, cal.midLogE, 0)
            GLES30.glUniform3f(loc(p, "uPaperFloor"), cal.paperFloor[0], cal.paperFloor[1], cal.paperFloor[2])
        }

        GLES30.glUniform2f(loc(p, "uFullFilmSize"), linearWidth.toFloat(), linearHeight.toFloat())
        GLES30.glUniform2f(loc(p, "uOpticalSourceRaster"), sourceRaster.width.toFloat(), sourceRaster.height.toFloat())
        GLES30.glUniform2f(loc(p, "uOutputSize"), renderW.toFloat(), renderH.toFloat())
        GLES30.glUniform1i(loc(p, "uMonteCarloSamples"), monteCarloSamples)

        // Development & Chemistry
        GLES30.glUniform1f(loc(p, "uExposureEv"), settings.exposureEv + hp5Ev)
        GLES30.glUniform3f(loc(p, "uFilmBalance"), filmBalance[0], filmBalance[1], filmBalance[2])
        GLES30.glUniform1f(loc(p, "uChemicalPush"), settings.chemicalPushStops)
        GLES30.glUniform1f(loc(p, "uGrainScale"), settings.grainScale)
        GLES30.glUniform1f(loc(p, "uFormatScale"), settings.filmFormat.grainCellsScale)
        GLES30.glUniform1i(loc(p, "uConservativeOptics"), if (settings.conservativeOptics) 1 else 0)
        GLES30.glUniform1f(loc(p, "uHalationScale"), settings.halationScale)
        GLES30.glUniform1f(loc(p, "uPrintContrast"), settings.printContrast)
        GLES30.glUniform1f(loc(p, "uD76Minutes"), settings.referenceD76Minutes ?: 0f)
        GLES30.glUniform1i(loc(p, "uViewAsNegative"), if (settings.displaysNegative) 1 else 0)
        GLES30.glUniform1i(loc(p, "uVintageLens"), if (settings.vintageLensEnabled) 1 else 0)

        // v0.39.1: Bind precomputed Vulkan 64-ray Sobol/R2 3D AgX + shared-memory DIR Eberhard RGBA16F field
        GLES30.glActiveTexture(GLES30.GL_TEXTURE5)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, vkGrainDirTex)
        GLES30.glUniform1i(loc(p, "uVkGrainDirTex"), 5)
        GLES30.glUniform1i(loc(p, "uHasVkGrainDir"), if (vkGrainDirTex != 0) 1 else 0)

        GLES30.glUniform1i(loc(p, "uDensityOnly"), if (densityTarget != 0) 1 else 0)
        GLES30.glUniform4fv(loc(p, "uGrainGrid"), 1, field.grid, 0)
        GLES30.glUniform4fv(loc(p, "uGrainModel"), 1, field.model, 0)
        GLES30.glUniform1i(loc(p,"uRms48PhaseVersion"),field.phaseVersion)
        field.phases?.let { GLES30.glUniform4fv(loc(p,"uRms48Phases[0]"),8,it.words,0) }

        // Datasheet Film Stock
        GLES30.glUniform1i(loc(p, "uIsMonochrome"), if (stock.isMonochrome) 1 else 0)
        GLES30.glUniform1i(loc(p, "uIsReversal"), if (stock.isReversal) 1 else 0)
        GLES30.glUniform3f(loc(p, "uGamma"), stock.gammaR, stock.gammaG, stock.gammaB)
        GLES30.glUniform3f(loc(p, "uDMin"), stock.dMinR, stock.dMinG, stock.dMinB)
        GLES30.glUniform3f(loc(p, "uDMax"), stock.dMaxR, stock.dMaxG, stock.dMaxB)
        GLES30.glUniform1f(loc(p, "uToeSoftness"), stock.toeSoftness)
        GLES30.glUniform1f(loc(p, "uShoulderSoftness"), stock.shoulderSoftness)
        GLES30.glUniformMatrix3fv(
            loc(p, "uSpectralMatrix"),
            1, false, toGlMat3(spectrum?.exposure ?: stock.spectralMatrix), 0
        )
        GLES30.glUniform1f(loc(p, "uDirStrength"), stock.dirCouplerStrength)
        GLES30.glUniform1f(loc(p, "uCrystalRadius"), stock.crystalRadius)
        GLES30.glUniform1f(loc(p, "uGrainStrength"), stock.grainStrength)
        GLES30.glUniform1f(loc(p, "uCrystalClumping"), stock.crystalClumping)
        GLES30.glUniform1f(loc(p, "uHalationStrength"), stock.halationStrength)
        GLES30.glUniform3f(
            loc(p, "uHalationTint"),
            stock.halationTintR, stock.halationTintG, stock.halationTintB
        )
        GLES30.glUniform1f(loc(p, "uDyeSaturation"), stock.dyeSaturation)

        // Scanner / Optical Paper
        GLES30.glUniform1f(loc(p, "uPaperGamma"), scanner.paperGamma)
        GLES30.glUniform1f(loc(p, "uScannerShoulder"), scanner.shoulderRoll)
        GLES30.glUniform1f(loc(p, "uBlackCrush"), scanner.blackPointCrush)
        GLES30.glUniform1f(loc(p, "uShadowLift"), scanner.shadowLift)
        GLES30.glUniformMatrix3fv(
            loc(p, "uScannerMatrix"),
            1, false, toGlMat3(scanner.colorMatrix), 0
        )
        GLES30.glUniform3f(
            loc(p, "uShadowSplit"),
            scanner.shadowSplitR, scanner.shadowSplitG, scanner.shadowSplitB
        )
        GLES30.glUniform3f(
            loc(p, "uMidWarmth"),
            scanner.midtoneWarmthR, scanner.midtoneWarmthG, scanner.midtoneWarmthB
        )
        GLES30.glUniform3f(
            loc(p, "uPaperWhite"),
            scanner.paperWhiteR, scanner.paperWhiteG, scanner.paperWhiteB
        )
        GLES30.glUniform1f(loc(p, "uScannerSat"), scanner.saturationBoost)
        GLES30.glUniform1f(loc(p, "uScannerAcutance"), scanner.microAcutance)

        val vpLoc = loc(p, "uViewportSize")
        val cropLoc = loc(p, "uCropRect")

        GLES30.glViewport(0, 0, renderW, renderH)
        GLES30.glUniform4fv(cropLoc, 1, cropUvRect, 0)
        if (densityTarget != 0) {
            drawQuad()
            return null
        }

        // Estimated grain samples evaluated (pixels * rays * strata/channels * 9 cells * mean grains/cell)
        val strataFactor = if (stock.isMonochrome) 3.0 * 9.0 * 2.2 else 3.0 * 2.0 * 9.0 * 2.2
        val totalCrystalsBillions = ((renderW.toDouble() * renderH.toDouble() * monteCarloSamples * strataFactor) / 1_000_000_000.0).toFloat()

        if (monteCarloSamples <= 2 || vkGrainDirTex != 0) {
            GLES30.glViewport(0, 0, renderW, renderH)
            GLES30.glUniform2f(vpLoc, renderW.toFloat(), renderH.toFloat())
            GLES30.glUniform4f(cropLoc, cropUvRect[0], cropUvRect[1], cropUvRect[2], cropUvRect[3])
            drawQuad()
            GLES30.glFinish()
            if (vkGrainDirTex != 0) {
                onProgress?.invoke(100, null, totalCrystalsBillions)
            }
        } else {
            // Progressive band rendering: streams intermediate snapshots to the Darkroom screen
            // while staying responsive to cancellation.
            GLES30.glViewport(0, 0, renderW, renderH)
            GLES30.glClearColor(0.03f, 0.025f, 0.02f, 1.0f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

            val numBands = 16
            for (b in 0 until numBands) {
                if (isCancelled?.invoke() == true) return null

                val y0 = (renderH * b) / numBands
                val y1 = (renderH * (b + 1)) / numBands
                val bandH = (y1 - y0).coerceAtLeast(1)
                // Scissor without remapping UVs. Band boundaries must not alter grain or colour.
                GLES30.glEnable(GLES30.GL_SCISSOR_TEST)
                GLES30.glScissor(0, y0, renderW, bandH)
                drawQuad()
                GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
                GLES30.glFinish()

                val pct = ((b + 1) * 100) / numBands
                val doneB = totalCrystalsBillions * ((b + 1).toFloat() / numBands.toFloat())

                var partialBmp: Bitmap? = null
                // 16-bit export targets are RGBA16F (or read via float strips below); skip the
                // 8-bit preview read-back so it can never fail on a float buffer.
                if (onProgress != null && !hdrOutput && (b % 4 == 3) && b < numBands - 1) {
                    // F-08: strip read-back with optional downsample; avoids allocating a full
                    // 4096x4096 temporary ARGB_8888 bitmap (~64 MB) on every progress tick.
                    val ds = if (renderW > 2048) 2 else 1
                    partialBmp = readFramebufferToBitmap(renderW, renderH, ds)
                }
                onProgress?.invoke(pct, partialBmp, doneB)
            }
        }

        if (isCancelled?.invoke() == true) return null

        // v3.5: Optional post-display-encoding sRGB 3D Output LUT (MIT _sl / CC BY-SA _sk /
        // latent 7-EV table) and/or latent dye-grain table finish. Applied strictly AFTER sRGB
        // display encoding (never on scene-linear RAW) and skipped when inspecting raw negative.
        if (!settings.displaysNegative) {
            var activeLut: Lut3D? = null
            var activeCacheKey: String? = null
            val lutId = settings.outputLutId
            if (!lutId.isNullOrBlank()) {
                if (lutId.startsWith("latent:")) {
                    val latentId = lutId.removePrefix("latent:")
                    val lp = LatentProfileRepository.profileForId(latentId)
                    if (lp != null) {
                        val ev = settings.exposureEv
                        activeLut = lp.lutAtEv(ev)
                        activeCacheKey = "latent:${lp.id}:$ev"
                    }
                } else {
                    val lut = Lut3DRepository.lutForId(lutId)
                    if (lut != null) {
                        activeLut = lut
                        activeCacheKey = "olut:$lutId"
                    }
                }
            }

            if (activeLut != null || grainMat != null) {
                lut3dRenderer.ensureInitialized(::buildProgram)
                if (activeLut != null && activeCacheKey != null) {
                    lut3dRenderer.uploadLutIfNeeded(activeCacheKey, activeLut)
                }
                ensureLutOutFbo(renderW, renderH, hdrOutput)
                if (hdrOutput) HiBitExportPrecision.requireTarget(lutOutIs16, "active output LUT/table")
                lut3dRenderer.render(
                    inputTexId = finalTex,
                    targetFbo = lutOutFbo,
                    width = renderW,
                    height = renderH,
                    strength = if (activeLut != null) 1.0f else 0.0f,
                    grainMatrix3x3 = grainMat,
                    grainAmount = if (grainMat != null) 0.045f * settings.grainScale.coerceIn(0f, 2f) else 0f,
                    drawQuad = ::drawQuad
                )
                GLES30.glFinish()
                // lutOutFbo is currently bound, so readFramebufferToBitmap reads the LUT-graded output.
            }
        }

        // A float attachment need not support GL_UNSIGNED_BYTE readback. A second read
        // left GL_INVALID_OPERATION queued on Adreno and poisoned the following export.
        val bmp = if (hdrOutput && on16BitStrip != null) {
            readFramebuffer16BitRows(renderW, renderH, on16BitStrip, makeMasterPreview)
        } else readFramebufferToBitmap(renderW, renderH, 1)
        return FrameResult(bmp, totalCrystalsBillions)
    }

    /**
     * Reads the currently bound framebuffer in row strips and emits big-endian RGB16 rows.
     * Strip height is sized to keep the direct read-back buffer near 8 MB.
     */
    private fun readFramebuffer16BitRows(
        srcW: Int, srcH: Int, sink: Rgb16StripSink, makePreview: Boolean
    ): Bitmap? {
        val bound = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_FRAMEBUFFER_BINDING, bound, 0)
        val srcIs16 = when {
            lutOutFbo != 0 && bound[0] == lutOutFbo -> lutOutIs16
            finalFbo != 0 && bound[0] == finalFbo -> finalIs16
            else -> false
        }
        HiBitExportPrecision.requireTarget(srcIs16, "bound readback target")
        val mode = HiBitExportPrecision.requireReadback(read16Mode)
        val bytesPerRow = srcW * mode.bytesPerPixel
        val stripRows = Rgb16Pack.maxStripRows(srcW, srcH, mode.bytesPerPixel)
        val buf = ByteBuffer.allocateDirect(stripRows * bytesPerRow).order(ByteOrder.nativeOrder())
        val preview = if (makePreview) Bitmap.createBitmap(srcW, srcH, Bitmap.Config.ARGB_8888) else null
        val pixels = if (preview != null) IntArray(stripRows * srcW) else null
        val out = ByteArray(stripRows * srcW * 6)
        val floatRow = if (mode == HiBitExportPrecision.Readback.FLOAT) FloatArray(srcW * 4) else null
        val readType = when (mode) {
            HiBitExportPrecision.Readback.FLOAT -> GLES30.GL_FLOAT
            HiBitExportPrecision.Readback.HALF -> GLES30.GL_HALF_FLOAT
        }
        // As with readFramebufferToBitmap: this offscreen pipeline maps source top row
        // to texture v=0 and then to framebuffer row 0. DNG rotation is already baked
        // into the uploaded linear frame. The output LUT uses the same fullscreen UV quad.
        // Do not reverse bands or rows: PNG/TIFF need the same logical order as JPEG.
        Rgb16Pack.forEachTopDownStrip(srcH, stripRows) { firstRow, rows ->
            buf.rewind()
            HiBitExportPrecision.readStrip(firstRow, { GLES30.glGetError() }) {
                GLES30.glReadPixels(0, firstRow, srcW, rows, GLES30.GL_RGBA, readType, buf)
            }
            buf.rewind()
            when (mode) {
                HiBitExportPrecision.Readback.FLOAT -> Rgb16Pack.rgbaFloatsToRgb16Be(buf, srcW, rows, out, checkNotNull(floatRow))
                HiBitExportPrecision.Readback.HALF -> Rgb16Pack.rgbaHalvesToRgb16Be(buf, srcW, rows, out)
            }
            if (preview != null && pixels != null) {
                Rgb16Pack.toPreview(out, srcW * rows, pixels)
                preview.setPixels(pixels, 0, srcW, 0, firstRow, srcW, rows)
            }
            sink.onStrip(out, srcW, srcH, rows)
        }
        return preview
    }



    private fun toGlMat3(m: FloatArray): FloatArray = floatArrayOf(
        m[0], m[3], m[6],
        m[1], m[4], m[7],
        m[2], m[5], m[8]
    )

    private fun drawQuad() {
        GLES30.glBindVertexArray(quadVao)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)
    }

    private data class FboAlloc(val fbo: Int, val tex: Int, val isHalfFloat: Boolean)

    private fun createFbo(w: Int, h: Int, internalFormat: Int, format: Int, type: Int): Pair<Int, Int> {
        val a = createFboChecked(w, h, internalFormat, format, type)
        return a.fbo to a.tex
    }

    private fun createFboChecked(w: Int, h: Int, internalFormat: Int, format: Int, type: Int): FboAlloc {
        val texIds = IntArray(1)
        val fboIds = IntArray(1)
        GLES30.glGenTextures(1, texIds, 0)
        GLES30.glGenFramebuffers(1, fboIds, 0)

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texIds[0])
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, internalFormat, w, h, 0, format, type, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[0])
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D, texIds[0], 0
        )
        var status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        var isHalfFloat = internalFormat == GLES30.GL_RGBA16F
        if (status != GLES30.GL_FRAMEBUFFER_COMPLETE && internalFormat == GLES30.GL_RGBA16F) {
            // Runtime fallback if the probe succeeded but a large allocation did not
            Log.w(TAG, "RGBA16F FBO incomplete at ${w}x$h, retrying RGBA8")
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D, texIds[0], 0
            )
            status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
            isHalfFloat = false
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            GLES30.glDeleteFramebuffers(1, fboIds, 0)
            GLES30.glDeleteTextures(1, texIds, 0)
            throw RuntimeException("FBO incomplete: 0x${Integer.toHexString(status)}")
        }
        return FboAlloc(fboIds[0], texIds[0], isHalfFloat)
    }

    private fun deleteTexturesAndFbos() {
        val fbos = intArrayOf(bufAFbo, bufBFbo, halationFboA, halationFboB, finalFbo, lutOutFbo)
            .filter { it != 0 }.toIntArray()
        if (fbos.isNotEmpty()) GLES30.glDeleteFramebuffers(fbos.size, fbos, 0)
        val texs = intArrayOf(bufATex, bufBTex, halationTexA, halationTexB, finalTex, lutOutTex)
            .filter { it != 0 }.toIntArray()
        if (texs.isNotEmpty()) GLES30.glDeleteTextures(texs.size, texs, 0)
        bufAFbo = 0; bufBFbo = 0; halationFboA = 0; halationFboB = 0; finalFbo = 0; lutOutFbo = 0
        bufATex = 0; bufBTex = 0; halationTexA = 0; halationTexB = 0; finalTex = 0; lutOutTex = 0
        finalW = 0; finalH = 0; lutOutW = 0; lutOutH = 0
        finalIs16 = false; lutOutIs16 = false
        rawLinearIs16 = false; denoisedLinearIs16 = false; halationIs16 = false
    }

    private fun buildProgram(vertSrc: String, fragSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertSrc)
        var fs = 0
        var prog = 0
        var linked = false
        try {
            fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragSrc)
            prog = GLES30.glCreateProgram()
            check(prog != 0) { "Could not allocate shader program" }
            GLES30.glAttachShader(prog, vs)
            GLES30.glAttachShader(prog, fs)
            GLES30.glLinkProgram(prog)
            val status = IntArray(1)
            GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, status, 0)
            if (status[0] == 0) throw RuntimeException("Shader link error: ${GLES30.glGetProgramInfoLog(prog)}")
            linked = true
            return prog
        } finally {
            if (!linked && prog != 0) GLES30.glDeleteProgram(prog)
            GLES30.glDeleteShader(vs)
            if (fs != 0) GLES30.glDeleteShader(fs)
        }
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        check(shader != 0) { "Could not allocate shader" }
        var compiled = false
        try {
            GLES30.glShaderSource(shader, src)
            GLES30.glCompileShader(shader)
            val status = IntArray(1)
            GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) throw RuntimeException("Shader compile error: ${GLES30.glGetShaderInfoLog(shader)}")
            compiled = true
            return shader
        } finally {
            if (!compiled) GLES30.glDeleteShader(shader)
        }
    }
}
