package com.silverlab.film.engine

/** Oriented source raster before intermediate downsampling. Not a real camera/sensor scale. */
internal data class Rms48Geometry(val width: Int, val height: Int) {
    init {
        require(width > 0 && height > 0)
    }

    fun extentUm(gateShortUm: Float): Pair<Float, Float> {
        val pitch = gateShortUm / minOf(width, height)
        return width * pitch to height * pitch
    }

    /** xy = crop origin in virtual film μm; zw = one output pixel's box footprint in μm. */
    fun grid(gateShortUm: Float, crop: FloatArray, outputWidth: Int, outputHeight: Int): FloatArray {
        // Keep the original arithmetic order when the working size equals source size.
        val pitch = gateShortUm / minOf(width, height)
        return floatArrayOf(crop[0] * width * pitch, crop[1] * height * pitch,
            crop[2] * width * pitch / outputWidth, crop[3] * height * pitch / outputHeight)
    }

    companion object {
        fun fromSource(width: Int, height: Int, rotationDegrees: Int): Rms48Geometry =
            if (rotationDegrees == 90 || rotationDegrees == 270) Rms48Geometry(height, width)
            else Rms48Geometry(width, height)
    }
}
