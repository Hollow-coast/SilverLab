package com.silverlab.film.engine

import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln

/** Only publish bracketed crossings of the manufacturer's actual samples. No extrapolation. */
object ReferenceMeasurements {
    /** First downward crossing in log spatial frequency; null if not bracketed. */
    fun crossing(table: PhysicalTable, channel: Int, percent: Float): Float? {
        require(channel in 1 until table.columns && percent.isFinite() && percent > 0f)
        for (r in 1 until table.rows) {
            val left = table[r-1,channel]
            val right = table[r,channel]
            if (left >= percent && right <= percent && left > right) {
                val x0 = table[r-1,0].toDouble()
                val x1 = table[r,0].toDouble()
                return exp(ln(x0) + (ln(x1)-ln(x0)) * (left-percent)/(left-right)).toFloat()
            }
        }
        return null
    }

    /** Film reference, not lens MTF. All manufacturer channels; never label a missing crossing zero. */
    fun mtfSummary(profile: PhysicalProfile?): String? {
        val table=profile?.tables?.get("MTFR") ?: return null
        val record=profile.records["MTFR"] ?: return null
        if(record.kind != Evidence.MANUFACTURER) return null
        val labels=if(table.columns==4) listOf("R","G","B") else listOf(if(record.units.endsWith("Y")) "Y" else "G")
        return "MTF50/10 · " + labels.mapIndexed { i,label ->
            fun value(t:Float)=crossing(table,i+1,t)?.let { String.format(Locale.US,"%.1f",it) } ?: "—"
            "$label ${value(50f)}/${value(10f)}"
        }.joinToString("   ") + " cy/mm"
    }

    fun mtfRange(profile:PhysicalProfile?):String? {
        val t=profile?.tables?.get("MTFR") ?: return null
        return String.format(Locale.US,"%.0f–%.0f",t[0,0],t[t.rows-1,0])
    }

    fun rms48(profile: FilmProfileData?, stock: FilmStock, push: Float): Float? {
        if(push != 0f || stock.profileId !in setOf("tmax100","velvia50") || profile?.id != stock.profileId) return null
        val p=profile?.physical ?: return null
        val record=p.records["RMS4"] ?: return null
        if(record.kind != Evidence.MANUFACTURER || record.units!="1000_sigma_D" || !record.conditions.startsWith("48 um,")) return null
        return p.tables["RMS4"]?.get(0,0)?.times(0.001f)
    }
}

