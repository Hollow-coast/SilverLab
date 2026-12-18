package com.silverlab.film.raw

import java.security.MessageDigest
import kotlin.math.PI

/**
 * Ephemeral per-container RMS48 phase block, eight packed Float32 vec4s.
 * This is a realization of the existing model, not a camera or film profile.
 * Nothing about the digest is retained or exported once the phases are built.
 */
class Rms48Phases private constructor(internal val words: FloatArray) {
    companion object {
        internal const val ABI_VERSION = 1
        internal const val WAVE_COUNT = 32
        internal const val MAX_ORIGINAL_BYTES = 160 * 1024 * 1024
        private val domain = "silverlab-rms48-phase-v1".toByteArray(Charsets.US_ASCII)
        internal fun fromOriginalContainer(original: ByteArray): Rms48Phases? =
            if (original.isNotEmpty() && original.size <= MAX_ORIGINAL_BYTES) {
                fromDigest(MessageDigest.getInstance("SHA-256").digest(original))
            } else null

        // A Camera2 single-shot can calculate the very same digest during its
        // existing DngCreator write. A failed/unbounded stream never gets here.
        internal fun fromDigest(sha: ByteArray): Rms48Phases {
            require(sha.size == 32)
            val hash = MessageDigest.getInstance("SHA-256")
            return Rms48Phases(FloatArray(WAVE_COUNT) { n ->
                hash.update(domain)
                hash.update(0.toByte())
                hash.update(sha)
                hash.update(n.toByte())
                val h = hash.digest()
                val q = ((h[0].toInt() and 255) shl 16) or ((h[1].toInt() and 255) shl 8) or (h[2].toInt() and 255)
                (2.0 * PI * q / 16777216.0).toFloat()
            })
        }
    }
}
