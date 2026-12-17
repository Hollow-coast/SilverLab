package com.silverlab.film.raw

/** Per-capture normalized variance. DNG lists color planes, Camera2 lists CFA sites. */
class SensorNoise private constructor(val source: String, private val rgb: FloatArray) {
    fun variance(channel: Int, signal: Float) =
        rgb[2*channel] * signal.coerceIn(0f,1f) + rgb[2*channel+1]

    // Approximate post-WB chroma variance for a neutral patch in linear sRGB.
    // Treat channel errors as independent before applying the camera color matrix.
    fun chroma(frame: RawFrame): FloatArray {
        val result = FloatArray(2)
        for (c in 0..2) {
            val gain = frame.wbGains[c]
            val m = frame.colorMatrix
            val y = .2126f*m[c] + .7152f*m[3+c] + .0722f*m[6+c]
            val dr = m[c]-y
            val db = m[6+c]-y
            val weight = .5f*(dr*dr+db*db)
            result[0] += weight*rgb[2*c]*gain
            result[1] += weight*rgb[2*c+1]*gain*gain
        }
        return result
    }

    companion object {
        fun parse(values: FloatArray?, cfa: CfaPattern? = null, source: String = "DNG"): SensorNoise? {
            if (values == null || values.any { it !in 0f..1f } || values.all { it == 0f }) return null
            val channels = when {
                values.size == 2 -> "W"
                values.size == 6 && cfa == null -> "RGB"
                values.size == 8 && cfa != null -> cfa.label
                else -> return null
            }
            return SensorNoise(source, FloatArray(6) { index ->
                val sites = channels.indices.filter { channels[it] == "RGB"[index/2] || channels[it] == 'W' }
                sites.map { values[2*it + index%2] }.average().toFloat()
            })
        }
    }
}
