package com.silverlab.film.raw

import android.graphics.Bitmap
import java.util.Locale

/**
 * Bayer CFA (Color Filter Array) pattern index:
 * 0 = RGGB, 1 = GRBG, 2 = GBRG, 3 = BGGR
 *
 * The [fromCamera2] mapping follows the platform constants of
 * [android.hardware.camera2.CameraMetadata]:
 *   SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB = 0, GRBG = 1, GBRG = 2, BGGR = 3,
 *   RGB = 4, MONO = 5, NIR = 6.
 * Non-Bayer arrangements (RGB/MONO/NIR) have no RGGB-style mosaic; they fall back to RGGB
 * and are flagged via [isBayerSensor] so the capture path can warn instead of silently mis-colouring.
 */
enum class CfaPattern(val code: Int, val label: String) {
    RGGB(0, "RGGB"),
    GRBG(1, "GRBG"),
    GBRG(2, "GBRG"),
    BGGR(3, "BGGR");

    companion object {
        fun fromCamera2(value: Int?): CfaPattern = when (value) {
            0 -> RGGB
            1 -> GRBG
            2 -> GBRG
            3 -> BGGR
            else -> RGGB
        }

        /** True for values 0..3, i.e. a real 2x2 Bayer mosaic. Values 4/5/6 are RGB/MONO/NIR. */
        fun isBayerSensor(value: Int?): Boolean = value != null && value in 0..3
    }
}

/**
 * Represents a captured or imported RAW negative ready for the GPU film pipeline:
 *  - [bayerData]: Pure 10/12/14/16-bit Bayer CFA mosaic (uncompressed or Lossless JPEG SOF3 decoded)
 *  - [linearRgb16Data]: Pure 12/14/16-bit 3-channel LinearRaw DNG (computational multi-frame Master/Pro RAW)
 *  - [linearBitmap]: Fallback decoded via Android ImageDecoder
 */
data class RawFrame(
    val width: Int,
    val height: Int,
    val bayerData: ShortArray? = null,
    val linearRgb16Data: ShortArray? = null, // length = width * height * 3 (interleaved RGB 16-bit)
    val linearBitmap: Bitmap? = null,
    val cfaPattern: CfaPattern = CfaPattern.RGGB,
    val blackLevel: FloatArray = floatArrayOf(64f, 64f, 64f, 64f),
    val whiteLevel: Float = 1023f,
    val wbGains: FloatArray = floatArrayOf(1.8f, 1.0f, 1.6f),
    val colorMatrix: FloatArray = floatArrayOf(
        1.65f, -0.55f, -0.10f,
        -0.25f, 1.35f, -0.10f,
        -0.05f, -0.35f, 1.40f
    ),
    val rotationDegrees: Int = 0,
    val sourceLabel: String = "RAW_SENSOR",
    val iso: Int? = null,
    val exposureTimeNs: Long? = null,
    val apertureFNumber: Float? = null,
    val focalLengthMm: Float? = null,
    val bitDepth: Int = 12,
    /** Estimated scene illuminant from the RAW neutral point; 5500 K when unavailable. */
    val sceneCct: Int = 5500,
    val savedDngPath: String? = null,
    /** v3.6: Camera2 STATISTICS_LENS_SHADING_MAP (R, Geven, Godd, B gains) to remove RAW color shading / edge tint. */
    val lensShadingMap: FloatArray? = null,
    val lsmWidth: Int = 0,
    val lsmHeight: Int = 0,
    /** Number of RAW frames merged (1 = single shot, 4..6 = Night Halide burst stack). */
    val burstFrameCount: Int = 1,
    /**
     * v0.39.2: hidden exposure offset (EV) matching the RAW to the live film preview median
     * luminance (camera OES stream is brighter than RAW on some phone HALs). Applied by
     * FilmGpuEngine.develop on top of the visible user exposureEv; 0 for manual/imported frames.
     */
    val autoExposureEv: Float = 0f,
    val sensorNoise: SensorNoise? = null,
    val hp5Shutter: Hp5Shutter = Hp5Shutter.UNKNOWN,
    val noiseAssessment: NoiseAssessment = NoiseAssessment.NONE,
    val rms48Phases: Rms48Phases? = null,
    val rawCodeLevels: RawCodeLevels = RawCodeLevels.Unavailable(RawCodeLevels.Reason.SOURCE),
    internal val ptcPrimary: PtcPrimary? = null,
    internal val densityPrimary: DensityPrimary? = null,
    internal val dngBlackDeltas: DngBlackDeltas? = null
) {
    val isPureBayer: Boolean get() = bayerData != null
    val isLinearRgb16: Boolean get() = linearRgb16Data != null

    fun summaryString(): String {
        val mode = when {
            isPureBayer -> "${bitDepth}-bit Bayer (${cfaPattern.label})"
            isLinearRgb16 -> "${bitDepth}-bit LinearRaw RGB"
            else -> "sRGB->Linear Fallback"
        }
        val isoStr = iso?.let { "ISO $it" } ?: ""
        val cctStr = "Scene ${sceneCct}K"
        val expStr = exposureTimeNs?.let { ns ->
            if (ns <= 0L) "" else {
                val sec = ns / 1_000_000_000.0
                if (sec >= 0.5) String.format(Locale.US, "%.1fs", sec)
                else "1/${(1.0 / sec).toInt()}s"
            }
        } ?: ""
        return listOf(sourceLabel, "${width}×${height}", mode, isoStr, cctStr, expStr)
            .filter { it.isNotBlank() }
            .joinToString(" • ")
    }
}
