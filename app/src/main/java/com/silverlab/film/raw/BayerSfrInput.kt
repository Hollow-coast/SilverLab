package com.silverlab.film.raw

/**
 * A stricter contract than the code histogram: a checked single Files DNG,
 * with no declared sampling transform or prior noise reduction. It cannot
 * certify handset processing, a target, or a physical response curve.
 */
/** Fixed anchors in stored sensor axes, independent of EXIF and the Darkroom preview. */
internal enum class SfrField(val xQuarter: Int, val yQuarter: Int) {
    TOP_LEFT(1, 1), TOP(2, 1), TOP_RIGHT(3, 1),
    LEFT(1, 2), CENTER(2, 2), RIGHT(3, 2),
    BOTTOM_LEFT(1, 3), BOTTOM(2, 3), BOTTOM_RIGHT(3, 3)
}

internal class BayerSfrInput(
    private val original: ShortArray,
    private val nativeArea: RawCodeLevels.Region,
    private val cfa: CfaPattern,
    val white: Int,
    private val black: List<Double>
) {
    data class Roi(
        val originX: Int, val originY: Int, val sampleX: Int, val sampleY: Int,
        val cfaIndex: Int, val width: Int, val height: Int, val white: Int, val black: Double,
        val nativeArea: RawCodeLevels.Region
    )
    data class Patch(val roi: Roi, val words: IntArray)
    data class Measurement(val roi: Roi, val response: SlantedEdgeSfr.Report)

    fun window(field: SfrField): RawCodeLevels.Region? {
        if (!nativeArea.inside(nativeArea.right, nativeArea.bottom)) return null
        val x = nativeArea.left + (axisOffset(nativeArea.right - nativeArea.left, field.xQuarter) ?: return null)
        val y = nativeArea.top + (axisOffset(nativeArea.bottom - nativeArea.top, field.yQuarter) ?: return null)
        return RawCodeLevels.Region(x, y, x + NATIVE_SIDE, y + NATIVE_SIDE)
    }

    fun patch(plane: ShortArray, checkActive: () -> Unit = {}): Patch =
        patch(plane, SfrField.CENTER, checkActive)

    fun patch(plane: ShortArray, field: SfrField, checkActive: () -> Unit = {}): Patch {
        if (plane !== original) throw SlantedEdgeSfr.Refused(SlantedEdgeSfr.Refusal.SOURCE)
        val window = window(field) ?: throw SlantedEdgeSfr.Refused(SlantedEdgeSfr.Refusal.SIZE)
        val width = nativeArea.right - nativeArea.left
        val height = nativeArea.bottom - nativeArea.top
        if (plane.size.toLong() != width.toLong() * height)
            throw SlantedEdgeSfr.Refused(SlantedEdgeSfr.Refusal.SOURCE)
        val localX = window.left - nativeArea.left
        val localY = window.top - nativeArea.top
        val index=when(cfa) {
            CfaPattern.RGGB -> 1
            CfaPattern.GRBG -> 0
            CfaPattern.GBRG -> 3
            CfaPattern.BGGR -> 2
        }
        val sx=index and 1
        val sy=index ushr 1
        val originX=window.left
        val originY=window.top
        val b=black[index]
        val roi=Roi(originX,originY,originX+sx,originY+sy,index,SIDE,SIDE,white,b,nativeArea)
        val out=IntArray(SIDE*SIDE)
        for(y in 0 until SIDE) {
            checkActive()
            val row=(localY+sy+2*y)*width+localX+sx
            for(x in 0 until SIDE) {
                val q=plane[row+2*x].toInt() and 0xFFFF
                if(q<=b || q>=white)
                    throw SlantedEdgeSfr.Refused(SlantedEdgeSfr.Refusal.LEVELS)
                out[y*SIDE+x]=q
            }
        }
        checkActive()
        return Patch(roi,out)
    }

    fun analyze(plane: ShortArray, checkActive: () -> Unit): Measurement =
        analyze(plane, SfrField.CENTER, checkActive)

    fun analyze(plane: ShortArray, field: SfrField, checkActive: () -> Unit): Measurement {
        val (roi, words) = patch(plane, field, checkActive)
        return Measurement(roi, SlantedEdgeSfr.automatic(words, roi.width, roi.height, roi.white, checkActive))
    }

    companion object {
        const val SIDE = 128
        const val NATIVE_SIDE = 2 * SIDE

        private fun axisOffset(span: Int, quarter: Int): Int? {
            // Check the requested rational centre before rounding; never move a
            // field inward just to make the half-open sensor window fit.
            val centerTimesFour = span.toLong() * quarter
            if (centerTimesFour < 4L * SIDE || centerTimesFour > 4L * (span - SIDE)) return null
            val offset = (centerTimesFour / 4 - SIDE).toInt() and -2 // preserve native CFA phase
            return offset.takeIf { it >= 0 && it <= span - NATIVE_SIDE }
        }
    }
}
