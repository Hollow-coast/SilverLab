package com.silverlab.film.engine

/** Optional inspection of transmission relative to clear film base, not a print look.
 * Fitted on IT8 bracket scans, Sony ILCE-7RM4 / D65. Rows predict net D in
 * linear Rec.2020 channels. See tools/p2/scan_validation.py for the split and errors.
 */
object ScanCalibration {
    private val netDensity = mapOf(
        "kodak_portra_400" to floatArrayOf(
            0.436465f, 0.262803f,-0.031294f,
           -0.001176f, 0.879686f,-0.047121f,
            0.036788f,-0.133016f, 0.805087f),
        "kodak_portra_160" to floatArrayOf(
            0.369612f, 0.240685f, 0.007834f,
           -0.028808f, 0.781115f,-0.003702f,
            0.090431f,-0.194760f, 0.862774f),
        "kodak_ektar_100" to floatArrayOf(
            0.398216f, 0.194304f,-0.015418f,
           -0.004813f, 0.752479f,-0.052456f,
            0.050737f,-0.164197f, 0.888795f)
    )
    fun available(s: DevelopmentSettings): Boolean =
        s.viewAsNegative && s.chemicalPushStops == 0f && s.stock.id in netDensity

    fun matrix(s: DevelopmentSettings, profile: FilmProfileData?): FloatArray? {
        if (!s.inspectD65 || !available(s) || s.stock.profileId != profile?.id) return null
        return profile?.physical?.tables?.get("SCAN")?.copyValues() ?: netDensity[s.stock.id]
    }
}
