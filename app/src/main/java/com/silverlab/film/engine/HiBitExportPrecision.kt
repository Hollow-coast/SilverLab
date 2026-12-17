package com.silverlab.film.engine

/** Only the high-bit export path uses this failure; JPEG/preview may still use RGBA8. */
internal class HiBitExportException(
    val reason: Reason,
    val stage: String,
    val glError: Int? = null
) : IllegalStateException(
    "High-bit export $reason at $stage" + (glError?.let { " (GL 0x" + it.toString(16) + ")" } ?: "")
) {
    enum class Reason { LOW_PRECISION_TARGET, NO_FLOAT_READBACK, GL_FAILURE }
}

internal object HiBitExportPrecision {
    enum class Readback(val bytesPerPixel: Int) { FLOAT(16), HALF(8) }

    fun requireTarget(isHalfFloat: Boolean, stage: String) {
        if (!isHalfFloat) throw HiBitExportException(HiBitExportException.Reason.LOW_PRECISION_TARGET, stage)
    }

    fun requireReadback(mode: Readback?): Readback =
        mode ?: throw HiBitExportException(HiBitExportException.Reason.NO_FLOAT_READBACK, "readback capability")

    fun requireInputs(raw16: Boolean, denoised16: Boolean, scatter16: Boolean, d76: Boolean, usesLegacyHalation: Boolean) {
        requireTarget(raw16, "linear source")
        if (!d76) requireTarget(denoised16, "linear denoise")
        if (!d76 && usesLegacyHalation) requireTarget(scatter16, "active legacy halation")
    }

    // All three values are exactly representable in Float16 and noticeably off the UNORM8 grid.
    val probeRgb = floatArrayOf(0.5f, 0.251953125f, 0.751953125f)
    fun matchesProbe(r: Float, g: Float, b: Float): Boolean =
        kotlin.math.abs(r - probeRgb[0]) < 0.00025f &&
            kotlin.math.abs(g - probeRgb[1]) < 0.00025f &&
            kotlin.math.abs(b - probeRgb[2]) < 0.00025f

    fun requireCleanGl(error: Int, stage: String) {
        if (error != 0) throw HiBitExportException(HiBitExportException.Reason.GL_FAILURE, stage, error)
    }

    inline fun readStrip(row: Int, getGlError: () -> Int, read: () -> Unit) {
        // Reject a queued render error before the read. Never discard it to accept stale pixels.
        requireCleanGl(getGlError(), "before readback row $row")
        read()
        requireCleanGl(getGlError(), "readback row $row")
    }
}
