package com.silverlab.film.raw

import java.nio.ByteBuffer
import kotlin.math.round

/** Render-only sample-plane normalization in pre-rotation ActiveArea coordinates (Adobe DNG, §5). */
class DngBlackDeltas private constructor(
    internal val horizontal: FloatArray?,
    internal val vertical: FloatArray?,
    internal val baseBlack: FloatArray,
    internal val whiteSpan: Float,
    // These are populated only by the sampler-free variant to keep sub-DN
    // black differences even when they are smaller than the ULP of the full DN.
    internal val phaseBlackRemainder: FloatArray? = null,
) {
    internal val hasAxes get() = horizontal != null || vertical != null
    internal fun phaseBlackAnchor(phase: Int) = round(baseBlack[phase])

    // Read the payload only after validating the exact active dimensions. A present
    // but unusable field (including a duplicate) is distinct from a missing axis.
    internal data class Field(val type: Int, val count: Int, val valueSlot: Int) {
        fun start(input: ByteBuffer, bytes: Long): Int? {
            if (valueSlot < 8 || valueSlot.toLong() + 4 > input.capacity()) return null
            val p = if (bytes <= 4) valueSlot.toLong() else input.getInt(valueSlot).toLong() and 0xFFFF_FFFFL
            return if (p >= 8 && p + bytes <= input.capacity()) p.toInt() else null
        }
    }

    companion object {
        private const val U16_MAX = 65535.0

        internal fun read(
            input: ByteBuffer, width: Int, height: Int,
            hTag: Field?, vTag: Field?, blackTag: Field?, blackRepeat: IntArray?, whiteTag: Field?, defaultWhite: Float,
            allowPhaseSpan: Boolean,
        ): DngBlackDeltas? {
            if (hTag == null && vTag == null && !allowPhaseSpan) return null
            val h = if (hTag == null) null else signedAxis(input, hTag, width) ?: return null
            val v = if (vTag == null) null else signedAxis(input, vTag, height) ?: return null
            val nonzeroAxes = h?.any { it != 0.0 } == true || v?.any { it != 0.0 } == true
            // No-axis normalization is an opt-in for explicitly declared, trusted
            // phase-varying input. Never treat an invalid present axis as missing.
            if (!nonzeroAxes && (!allowPhaseSpan || blackTag == null || whiteTag == null)) return null

            val n = when (blackRepeat?.toList()) {
                null, listOf(1, 1) -> 1
                listOf(2, 2) -> 4
                else -> return null
            }
            if (!nonzeroAxes && n != 4) return null
            val b = if (blackTag == null) DoubleArray(n) else levels(input, blackTag, n, true) ?: return null
            if (b.any { it !in 0.0..U16_MAX }) return null
            val base = DoubleArray(4) { b[it % n] }
            val white = if (whiteTag == null) defaultWhite.toDouble()
                else (levels(input, whiteTag, 1, false) ?: return null)[0]
            if (white <= 0.0 || white > U16_MAX) return null
            val maxBlack = maximumBlack(width, height, base, h, v)
            if (!nonzeroAxes && base.indices.none { p ->
                    (p and 1) < width && (p ushr 1) < height && base[p] != maxBlack
                }) return null
            val span = (white - maxBlack).toFloat()
            if (!span.isFinite() || span <= 0f) return null
            val baseBlack = FloatArray(4) { base[it].toFloat() }
            // Canonicalize valid explicit zeros to the same sampler-free path as absent axes.
            if (!nonzeroAxes) {
                val remainder = FloatArray(4) { (base[it] - round(baseBlack[it]).toDouble()).toFloat() }
                return DngBlackDeltas(null, null, baseBlack, span, remainder)
            }
            return DngBlackDeltas(h?.let { FloatArray(it.size) { x -> it[x].toFloat() } },
                v?.let { FloatArray(it.size) { y -> it[y].toFloat() } }, baseBlack, span)
        }

        private fun signedAxis(input: ByteBuffer, tag: Field, length: Int): DoubleArray? {
            if (length <= 0 || tag.type != 10 || tag.count != length) return null // SRATIONAL
            val p = tag.start(input, 8L * length) ?: return null
            return DoubleArray(length) { i ->
                val n = input.getInt(p + 8 * i)
                val d = input.getInt(p + 8 * i + 4)
                if (d == 0) return null
                val dn = n.toDouble() / d
                // Stay within the supported U16 DN domain, including signed deltas.
                if (dn !in -U16_MAX..U16_MAX) return null
                dn
            }
        }

        private fun levels(input: ByteBuffer, tag: Field, n: Int, rational: Boolean): DoubleArray? {
            val stride = when (tag.type) { 3 -> 2; 4 -> 4; 5 -> if (rational) 8 else return null; else -> return null }
            if (tag.count != n) return null
            val p = tag.start(input, n.toLong() * stride) ?: return null
            fun u32(i: Int) = input.getInt(i).toLong() and 0xFFFF_FFFFL
            return DoubleArray(n) { i ->
                val q = p + i * stride
                when (tag.type) {
                    3 -> (input.getShort(q).toInt() and 65535).toDouble()
                    4 -> u32(q).toDouble()
                    else -> {
                        val d = u32(q + 4)
                        if (d == 0L) return null
                        u32(q).toDouble() / d
                    }
                }
            }
        }

        internal fun maximumBlack(width: Int, height: Int, base: DoubleArray, h: DoubleArray?, v: DoubleArray?): Double {
            fun peaks(axis: DoubleArray?, size: Int): DoubleArray {
                val peaks = DoubleArray(2) { Double.NEGATIVE_INFINITY }
                if (axis == null) {
                    if (size > 0) peaks[0] = 0.0
                    if (size > 1) peaks[1] = 0.0
                } else for (i in axis.indices) peaks[i and 1] = maxOf(peaks[i and 1], axis[i])
                return peaks
            }
            val x = peaks(h, width)
            val y = peaks(v, height)
            var maximum = Double.NEGATIVE_INFINITY
            for (p in 0..3) maximum = maxOf(maximum, base[p] + x[p and 1] + y[p ushr 1])
            return maximum
        }
    }
}
