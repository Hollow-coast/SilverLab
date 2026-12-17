package com.silverlab.film.engine

import kotlin.math.*

/** Relative log exposure of print layers under a model 3200 K enlarger.
 * The second texture row includes lamp, receiver and per-layer grey timing.
 * Negative net densities approximate dye quantities, not measured concentrations. */
class SpectralPrint private constructor(val scannerId: String, val texture: FloatArray) {
    fun logExposure(net: FloatArray) = FloatArray(3) { c ->
        val light = (0 until 81).sumOf { i ->
            val j = 4*i
            val d = texture[j+3] + (0..2).sumOf { texture[j+it].toDouble()*net[it] }
            texture[324+j+c]*10.0.pow(-max(0.0,d))
        }
        log10(max(light,1e-12)).toFloat()
    }

    companion object {
        fun build(profile: FilmProfileData): SpectralPrint? {
            val (tag,id) = when (profile.id) {
                "portra400" -> "E407" to ScannerProfiles.KODAK_ENDURA_PREMIER_LUT.id
                "vision500t" -> "P238" to ScannerProfiles.KODAK_2383_LUT.id
                else -> return null
            }
            val p = profile.physical ?: return null
            val receiver = p.tables[tag] ?: return null
            if ("BASE" !in p.tables) return null
            val tex = p.spectrum?.dyeTexture?.copyOf() ?: return null
            val mid = FloatArray(3) { profile.curveForChannel(it).run { densityAt(0f)-densityMin } }
            val model = SpectralPrint(id,tex)
            for (i in 0 until 81) {
                val nm = receiver[i,0].toDouble()
                val power = (550.0/nm).pow(5)/expm1(1.438776877e7/(3200*nm))
                for (c in 0..2) tex[324+4*i+c] = (receiver[i,c+1]*power).toFloat()
            }
            val grey = model.logExposure(mid)
            if (grey.any { it <= -12f }) return null
            for (i in 0 until 81) for (c in 0..2) tex[324+4*i+c] /= 10f.pow(grey[c])
            return model
        }
    }
}
