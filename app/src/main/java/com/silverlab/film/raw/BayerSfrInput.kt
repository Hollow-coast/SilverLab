package com.silverlab.film.raw

/**
 * A stricter contract than the code histogram: a checked single Files DNG,
 * with no declared sampling transform or prior noise reduction. It cannot
 * certify handset processing, a target, or a physical response curve.
 */
internal class BayerSfrInput(
    private val original: ShortArray,
    private val nativeArea: RawCodeLevels.Region,
    private val cfa: CfaPattern,
    val white: Int,
    private val black: List<Double>
) {
    data class Roi(
        val originX: Int, val originY: Int, val sampleX: Int, val sampleY: Int,
        val cfaIndex: Int, val width: Int, val height: Int, val white: Int, val black: Double
    )
    data class Patch(val roi: Roi, val words: IntArray)
    data class Measurement(val roi: Roi, val response: SlantedEdgeSfr.Report)

    fun patch(plane: ShortArray, checkActive: () -> Unit = {}): Patch {
        val width=nativeArea.right-nativeArea.left
        val height=nativeArea.bottom-nativeArea.top
        if (plane !== original || plane.size.toLong()!=width.toLong()*height)
            throw SlantedEdgeSfr.Refused(SlantedEdgeSfr.Refusal.SOURCE)
        val nativeSide=2*SIDE
        if(width<nativeSide || height<nativeSide)
            throw SlantedEdgeSfr.Refused(SlantedEdgeSfr.Refusal.SIZE)
        val localX=((width-nativeSide)/2) and -2
        val localY=((height-nativeSide)/2) and -2
        val index=when(cfa) {
            CfaPattern.RGGB -> 1
            CfaPattern.GRBG -> 0
            CfaPattern.GBRG -> 3
            CfaPattern.BGGR -> 2
        }
        val sx=index and 1
        val sy=index ushr 1
        val originX=nativeArea.left+localX
        val originY=nativeArea.top+localY
        val b=black[index]
        val roi=Roi(originX,originY,originX+sx,originY+sy,index,SIDE,SIDE,white,b)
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

    fun analyze(plane: ShortArray, checkActive: () -> Unit): Measurement {
        val patch=patch(plane,checkActive)
        val (roi,words)=patch
        return Measurement(roi,SlantedEdgeSfr.automatic(words,roi.width,roi.height,roi.white,checkActive))
    }

    companion object { const val SIDE=128 }
}
