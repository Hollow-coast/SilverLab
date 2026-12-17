package com.silverlab.film.raw

/** Descriptive only; no calibration estimate and no input to the renderer. */
data class NoiseAssessment(val source: Source, val status: Status) {
    enum class Source { NONE, CAMERA2, DNG }
    enum class Status { REPORTED, RESIDUAL, UNKNOWN_PROCESSING, ABSENT, UNSUPPORTED, MALFORMED }
    enum class Processing { UNKNOWN, NONE, APPLIED, MALFORMED }

    val normalized: Boolean get() = status == Status.REPORTED || status == Status.RESIDUAL || status == Status.UNKNOWN_PROCESSING
    fun label(): String = when (status) {
        Status.REPORTED -> if (source == Source.CAMERA2) "Camera2 reported (normalized)" else "DNG reported (normalized)"
        Status.RESIDUAL -> "DNG reported residual (normalized)"
        Status.UNKNOWN_PROCESSING -> "DNG reported; processing unknown"
        Status.ABSENT -> "No noise profile"
        Status.UNSUPPORTED -> "Unsupported RAW noise source"
        Status.MALFORMED -> "Malformed RAW noise metadata"
    }
    companion object {
        val NONE = NoiseAssessment(Source.NONE, Status.ABSENT)

        fun fromCamera2(values: FloatArray?, cfa: CfaPattern, merged: Boolean): NoiseAssessment {
            val status = when {
                merged -> Status.UNSUPPORTED // Camera2 metadata describes the contributing frame, not stack output.
                values == null -> Status.ABSENT
                values.size != 8 || SensorNoise.parse(values,cfa) == null -> Status.MALFORMED
                else -> Status.REPORTED
            }
            return NoiseAssessment(Source.CAMERA2,status)
        }

        fun fromDng(values: FloatArray?, profilePresent: Boolean, planeOrder: ByteArray?,
                    processing: Processing, nativeBayer: Boolean): NoiseAssessment {
            val status = when {
                !nativeBayer -> Status.UNSUPPORTED
                planeOrder != null && planeOrder.sorted() != listOf<Byte>(0,1,2) -> Status.MALFORMED
                !supportedPlaneOrder(planeOrder) -> Status.UNSUPPORTED
                processing == Processing.MALFORMED -> Status.MALFORMED
                !profilePresent -> Status.ABSENT
                values == null || values.size !in listOf(2,6) ||
                    values.withIndex().any { (i,x) -> !x.isFinite() || (if (i % 2 == 0) x <= 0f else x < 0f) } -> Status.MALFORMED
                processing == Processing.APPLIED -> Status.RESIDUAL
                processing == Processing.UNKNOWN -> Status.UNKNOWN_PROCESSING
                else -> Status.REPORTED
            }
            return NoiseAssessment(Source.DNG,status)
        }

        // The app historically assumes RGB planes. An explicitly nonstandard
        // order can still be imported, but must not drive this RGB estimator.
        fun supportedPlaneOrder(order: ByteArray?): Boolean = order == null ||
            order.contentEquals(byteArrayOf(0,1,2))
    }
}
