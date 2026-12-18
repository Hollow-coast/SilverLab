package com.silverlab.film.ui

import com.silverlab.film.engine.DevelopmentSettings
import com.silverlab.film.engine.FilmProfileData
import com.silverlab.film.engine.FilmStock
import com.silverlab.film.engine.GrainMode
import com.silverlab.film.engine.ReferenceMeasurements
import com.silverlab.film.engine.scanSpectrumAvailable
import kotlin.math.roundToInt

/** A stock reference, a model target or a proxy: never a measurement of the displayed frame. */
internal object GrainProvenanceCaption {
    private data class Case(val profileId: String, val sourceSha: String, val assetConditions: String,
                            val process: String)
    private data class Reference(val rms: Int, val process: String)

    private val tmax = Case("tmax100",
        "00518d7d1e296d6065f6e41ea3db999e5d8714679fb3d2b76d9a49eb207113be",
        "48 um, net D=1 D-76", "D-76, 20°C")
    // AF3-0221E2 p.7 §17: Dmin+1. The old shared record's brief "D=1" and page
    // link are not the source conditions; only this exact published source gets the erratum.
    private val velvia = Case("velvia50",
        "668844e4cf81d5d234645c90d0b3217ed81c3be925a063b4752f7a71c3954d4c",
        "48 um, D=1", "E-6")

    private fun reference(stock: FilmStock, profile: FilmProfileData?, push: Float): Reference? {
        val case = when (stock.id) {
            "kodak_tmax_100" -> tmax
            "fuji_velvia_50" -> velvia
            else -> return null
        }
        if (push != 0f || stock.profileId != case.profileId || profile?.id != case.profileId) return null
        val physical = profile.physical ?: return null
        val record = physical.records["RMS4"] ?: return null
        val table = physical.tables["RMS4"] ?: return null
        if (record.sha256 != case.sourceSha || record.conditions != case.assetConditions ||
            table.rows != 1 || table.columns != 1) return null
        val sigma = ReferenceMeasurements.rms48(profile, stock, push) ?: return null
        if (!sigma.isFinite() || sigma !in 0.0001f..0.1f) return null
        return Reference((sigma * 1000f).roundToInt(), case.process)
    }

    private fun model(stock: FilmStock, ru: Boolean) =
        if (ru) "RMS модели ≈${stock.rmsGranularity}" else "Model RMS ≈${stock.rmsGranularity}"

    private fun shortRef(rms: Int, ru: Boolean) =
        if (ru) "RMS пасп. $rms" else "Ref RMS $rms"

    // A card describes the stock's nominal reference case, regardless of current settings.
    fun stock(stock: FilmStock, profile: FilmProfileData?, ru: Boolean): String =
        reference(stock, profile, 0f)?.let { shortRef(it.rms, ru) } ?: model(stock, ru)

    fun darkroom(settings: DevelopmentSettings, profile: FilmProfileData?,
                 effectiveMode: GrainMode, ru: Boolean): String {
        if (settings.referenceD76Minutes != null) return if (ru) "Зерно отключено" else "Grain bypass"
        return when (effectiveMode) {
            GrainMode.RMS_48 -> reference(settings.stock, profile, settings.chemicalPushStops)
                ?.let { shortRef(it.rms, ru) } ?: model(settings.stock, ru)
            GrainMode.SCAN_16 -> if (settings.scanSpectrumAvailable) {
                if (ru) "Прокси скана" else "Scan proxy"
            } else model(settings.stock, ru)
            GrainMode.TABLE -> if (ru) "Модель зерна" else "Modeled grain"
            GrainMode.PHYSICAL -> model(settings.stock, ru)
        }
    }

    fun referenceDetails(settings: DevelopmentSettings, profile: FilmProfileData?, ru: Boolean): String? =
        reference(settings.stock, profile, settings.chemicalPushStops)?.let {
            if (ru) "Паспорт плёнки: RMS ${it.rms} · 48 мкм · Dmin+1 · ${it.process} · без push/pull"
            else "Film reference: RMS ${it.rms} · 48 µm · Dmin+1 · ${it.process} · no push/pull"
        }
}
