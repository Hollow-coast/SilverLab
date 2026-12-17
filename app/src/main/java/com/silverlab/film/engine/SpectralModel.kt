package com.silverlab.film.engine

/** 380..780 nm in 5 nm steps. Linear sRGB supplies one metamer under D65.
 * Project before rendering: sum(S * E * (basis dot rgb)) is linear in rgb.
 * The existing film-balance transform precedes this operation. */
class SpectralModel private constructor(val projection: FloatArray, val exposure: FloatArray, val dyeTexture: FloatArray?) {
    companion object {
        const val N = 81
        fun from(t: Map<String, PhysicalTable>): SpectralModel? {
            val s = t["SENS"] ?: return null
            val basis = t["BASI"] ?: return null
            val light = t["ILLU"] ?: return null
            val m = FloatArray(9)
            for (layer in 0..2) {
                val row = DoubleArray(3)
                for (i in 0 until N) for (c in 0..2)
                    row[c] += s[i,layer+1].toDouble() * light[i,1] * basis[i,c+1]
                val white = row.sum()
                if (white <= 0.0) return null
                for (c in 0..2) m[3*layer+c] = (row[c]/white).toFloat()
            }
            val exposure = t["PCAL"]?.copyValues() ?: m.copyOf()
            val dye = t["DYES"]
            val observer = t["CMFS"]
            val base = t["BASE"]
            if (dye == null || observer == null) return SpectralModel(m,exposure,null)
            // RGBA32F rows: CMY + minimum D, then normalized D65 observer weights.
            val data = FloatArray(N*8)
            val normalization = (0 until N).sumOf { observer[it,2].toDouble()*light[it,1] }
            if (normalization <= 0.0) return null
            for (i in 0 until N) {
                for (c in 0..2) {
                    data[i*4+c] = dye[i,c+1]
                    data[(N+i)*4+c] = (observer[i,c+1]*light[i,1]/normalization).toFloat()
                }
                data[i*4+3] = base?.get(i,1) ?: 0f
            }
            return SpectralModel(m,exposure,data)
        }
    }
}
