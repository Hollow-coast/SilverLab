package com.silverlab.film.raw

import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.log10

sealed class DensityPrimary {
    internal class Ready(
        val captureId: UUID,
        val metadata: PtcDngReader.Metadata,
        val mode: PtcDngReader.ScanMode,
        val storageX: Int,
        val storageY: Int,
        val stride: Int,
        val plane: ShortArray?,
        val pending: RawCodeLevels.LosslessPending? = null,
        val compact: DngDensityProfile.CodePatch? = null,
    ) : DensityPrimary()

    internal class Denied(val reason: PtcProblem) : DensityPrimary()
}

/** Local G_R transmission profile from three explicitly chosen native exposures. */
internal object DngDensityProfile {
    const val SITE_SIDE = 64
    const val SENSOR_STEP = 2
    const val STRIP_SITES = 8
    const val STRIP_SENSOR_WIDTH = STRIP_SITES * SENSOR_STEP
    private const val WINDOW = SITE_SIDE * SENSOR_STEP
    private const val SAMPLES_PER_STRIP = STRIP_SITES * SITE_SIDE
    private const val STRIPS = SITE_SIDE / STRIP_SITES
    private const val MIN_OPEN_DN = 32
    private const val MIN_SAMPLE_DN = 8

    enum class Role { NEGATIVE, OPEN, DARK }
    enum class Problem { CLIPPED, DUPLICATE, RANGE, WEAK_OPEN, WEAK_NEGATIVE }
    class Refused(
        val problem: Problem, val strip: Int? = null, val role: Role? = null,
    ) : RuntimeException(null, null, false, false)

    data class Region(val firstX: Int, val firstY: Int)
    data class Band(
        val index: Int, val firstX: Int, val signalDn: Double, val openDn: Double,
        val transmission: Double, val density: Double,
    )
    data class Report(val region: Region, val bands: List<Band>)

    // Lifetime-bound to one validated capture; callers never mutate the array.
    internal class CodePatch(val region: Region, val values: ShortArray)

    /** Explicit sensor coordinates. No dependency on EXIF, cropping or the renderer. */
    internal class PatchCollector(private val r: Region) {
        private val words = ShortArray(SITE_SIDE * SITE_SIDE)
        private var count = 0

        fun take(x: Int, y: Int, value: Int) {
            val dx = x-r.firstX
            val dy = y-r.firstY
            if (dx in 0 until WINDOW && dy in 0 until WINDOW && ((dx or dy) and 1) == 0) {
                words[(dy/2)*SITE_SIDE + dx/2] = value.toShort()
                count++
            }
        }

        /** Call only after the complete verifier has returned past its terminal EOI. */
        fun complete(): CodePatch {
            if (count != words.size) denyPtc(PtcProblem.STORAGE)
            return CodePatch(r,words)
        }
    }

    private const val ODD_INGRESS_PIXELS = 12_000_000L

    internal fun prepareSof3(
        bytes: ByteArray, planeSize: Int, storedWidth: Int, storedHeight: Int,
        bufferWidth: Int, bufferHeight: Int, pattern: CfaPattern, declaredArea: List<Int>,
        check: () -> Unit,
    ): PtcDngReader.Layout {
        val layout = PtcDngReader.readDensity(PtcMemory(bytes),check)
        if (layout.densitySof3 == null) denyPtc(PtcProblem.STORAGE)
        val m = layout.metadata
        val a = m.active
        if (m.width != storedWidth || m.height != storedHeight || pattern != m.cfa ||
            declaredArea != listOf(a.top, a.left, a.bottom, a.right) ||
            bufferWidth != a.right - (a.left and -2) || bufferHeight != a.bottom - (a.top and -2) ||
            bufferWidth.toLong() * bufferHeight != planeSize.toLong()) denyPtc(PtcProblem.GEOMETRY)
        region(m)  // Fail too-small before any original entropy processing.
        if (isOdd(m) && m.width.toLong() * m.height > ODD_INGRESS_PIXELS) denyPtc(PtcProblem.STORAGE)
        return layout
    }

    internal fun isOdd(metadata: PtcDngReader.Metadata): Boolean =
        ((metadata.active.left or metadata.active.top) and 1) != 0

    internal fun bindSof3(
        layout: PtcDngReader.Layout, plane: ShortArray, levels: RawCodeLevels, check: () -> Unit,
    ): DensityPrimary = try {
        val m = layout.metadata
        val mode = checkNotNull(layout.scanMode)
        if (isOdd(m)) {
            // Already on the Files IO worker. Retain only the 8192-byte
            // patch, never a new compressed snapshot or a second raster.
            val patch = readSof3(layout,region(m),IntArray(m.width),IntArray(m.width),check)
            DensityPrimary.Ready(UUID.randomUUID(),m,mode,0,0,0,null,compact=patch)
        } else {
            // Another action might already be proving this source. Use the
            // same once-per-capture lock and authoritative terminal result.
            val pending = levels as? RawCodeLevels.LosslessPending ?: denyPtc(PtcProblem.STORAGE)
            DensityPrimary.Ready(UUID.randomUUID(),m,mode,0,0,0,plane,pending=pending)
        }
    } catch (e: PtcDenied) {
        DensityPrimary.Denied(e.reason)
    }

    /**
     * Bind to the already-owned, unchanged native U16 crop, not a render.
     * The legacy crop stores row/column immediately before an odd ActiveArea
     * origin. Map actual sensor offsets back to that storage (never move the
     * measurement origin or change the legacy crop). The strict reader proves
     * contiguous exact-depth untransformed strips before trusting this plane.
     */
    fun bind(
        bytes: ByteArray, plane: ShortArray, storedWidth: Int, storedHeight: Int,
        bufferWidth: Int, bufferHeight: Int, pattern: CfaPattern, declaredArea: List<Int>,
    ): DensityPrimary = try {
        val layout = PtcDngReader.readDensity(PtcMemory(bytes))
        if (layout.densitySof3 != null) denyPtc(PtcProblem.STORAGE)
        val m = layout.metadata
        val a = m.active
        val storageX = a.left and -2
        val storageY = a.top and -2
        if (m.width != storedWidth || m.height != storedHeight || pattern != m.cfa ||
            declaredArea != listOf(a.top, a.left, a.bottom, a.right) ||
            bufferWidth != a.right - storageX || bufferHeight != a.bottom - storageY ||
            bufferWidth.toLong() * bufferHeight != plane.size.toLong()) denyPtc(PtcProblem.GEOMETRY)
        DensityPrimary.Ready(UUID.randomUUID(), m, checkNotNull(layout.scanMode), storageX, storageY, bufferWidth, plane)
    } catch (e: PtcDenied) {
        DensityPrimary.Denied(e.reason)
    }

    private fun matching(a: DensityPrimary.Ready, b: PtcDngReader.Layout) {
        val p = a.metadata
        val q = b.metadata
        if (p.make != q.make || p.model != q.model || p.uniqueModel != q.uniqueModel) denyPtc(PtcProblem.IDENTITY)
        if (p.iso != q.iso) denyPtc(PtcProblem.ISO)
        if (p.shutter != q.shutter) denyPtc(PtcProblem.EXPOSURE)
        if (p.orientation != q.orientation) denyPtc(PtcProblem.ORIENTATION)
        if (p.width != q.width || p.height != q.height || p.active != q.active) denyPtc(PtcProblem.GEOMETRY)
        if (p.cfa != q.cfa) denyPtc(PtcProblem.CFA)
        if (p.black != q.black || p.white != q.white) denyPtc(PtcProblem.LEVELS)
        if (a.mode != b.scanMode) denyPtc(PtcProblem.PROCESSING)
    }

    internal fun region(m: PtcDngReader.Metadata): Region {
        val area = m.active
        if (area.width < WINDOW || area.height < WINDOW) denyPtc(PtcProblem.TOO_SMALL)
        val site = when (m.cfa) {
            CfaPattern.RGGB -> 1
            CfaPattern.GRBG -> 0
            CfaPattern.GBRG -> 3
            CfaPattern.BGGR -> 2
        }
        // Snap relative to the declared ActiveArea origin, not to (0,0).
        val dx = ((area.width - WINDOW) / 2) and -2
        val dy = ((area.height - WINDOW) / 2) and -2
        return Region(area.left + dx + (site and 1), area.top + dy + (site ushr 1))
    }

    private fun readWindow(
        layout: PtcDngReader.Layout, region: Region, row: ByteArray, check: () -> Unit,
    ): ShortArray {
        val little = layout.endian == ByteOrder.LITTLE_ENDIAN
        val result = ShortArray(SITE_SIDE * SITE_SIDE)
        for (y in 0 until SITE_SIDE) {
            check()
            layout.readWindowRow(region.firstY + SENSOR_STEP * y, region.firstX, WINDOW - 1, row)
            for (x in 0 until SITE_SIDE) {
                val offset = x * SENSOR_STEP * 2
                val a = row[offset].toInt() and 255
                val b = row[offset + 1].toInt() and 255
                result[y * SITE_SIDE + x] = (if (little) a or (b shl 8) else (a shl 8) or b).toShort()
            }
        }
        return result
    }

    private fun readSof3(layout: PtcDngReader.Layout, r: Region,
                         rowA: IntArray, rowB: IntArray, check: () -> Unit): CodePatch {
        val collector = PatchCollector(r)
        try {
            layout.walkDensitySof3(rowA,rowB,check,collector::take)
        } catch (_: StrictLosslessStrip.Rejected) {
            denyPtc(PtcProblem.STORAGE)
        }
        check()
        return collector.complete()
    }

    internal fun readCodes(
        primary: DensityPrimary.Ready, open: PtcReadAt, dark: PtcReadAt, check: () -> Unit = {},
    ): Triple<CodePatch,CodePatch,CodePatch> {
        check()
        val o = PtcDngReader.readDensity(open, check)
        val b = PtcDngReader.readDensity(dark, check)
        // Both reference metadata sets must match the owned current data before
        // any pixels are indexed/read for this diagnostic.
        matching(primary, o)
        matching(primary, b)
        val r = region(primary.metadata)
        val n = primary.compact ?: when (val proof = primary.pending) {
            null -> {
                val samePlane = checkNotNull(primary.plane)
                val words = ShortArray(SITE_SIDE * SITE_SIDE)
                for (y in 0 until SITE_SIDE) {
                    check()
                    val offset = (r.firstY - primary.storageY + SENSOR_STEP * y) * primary.stride +
                        r.firstX - primary.storageX
                    for (x in 0 until SITE_SIDE) words[y * SITE_SIDE + x] = samePlane[offset + SENSOR_STEP * x]
                }
                CodePatch(r,words)
            }
            else -> {
                val verdict = proof.verify(checkNotNull(primary.plane),check) as? RawCodeLevels.Verified
                verdict?.densityPatch ?: denyPtc(PtcProblem.STORAGE)
            }
        }
        if (n.region != r) denyPtc(PtcProblem.GEOMETRY)
        val anySof3 = o.densitySof3 != null || b.densitySof3 != null
        val rowA = if (anySof3) IntArray(primary.metadata.width) else IntArray(0)
        val rowB = if (anySof3) IntArray(primary.metadata.width) else IntArray(0)
        val row = ByteArray((WINDOW - 1) * 2)
        fun codes(layout: PtcDngReader.Layout): CodePatch =
            if (layout.densitySof3 != null) readSof3(layout,r,rowA,rowB,check)
            else CodePatch(r,readWindow(layout,r,row,check))
        val exposed = codes(o)
        val darkened = codes(b)
        check()
        return Triple(n,exposed,darkened)
    }

    fun evaluate(
        primary: DensityPrimary.Ready, open: PtcReadAt, dark: PtcReadAt, check: () -> Unit = {},
    ): Report {
        val (n,o,b) = readCodes(primary,open,dark,check)
        return fromCodes(n.region,primary.metadata.white,n.values,o.values,b.values,check)
    }

    /** Exact integer sums of means; no source hashes, no dark substitution or average of log pixels. */
    internal fun fromCodes(
        r: Region, white: Int, negative: ShortArray, open: ShortArray, dark: ShortArray, check: () -> Unit = {},
    ): Report {
        check()
        require(white in 1..65535 && listOf(negative, open, dark).all { it.size == SITE_SIDE * SITE_SIDE })
        // Equality is on the 4096 actual G_R samples used, not filenames,
        // container hashes, timestamps, endianness or unused mosaic colors.
        if (negative.contentEquals(open) || negative.contentEquals(dark) || open.contentEquals(dark))
            throw Refused(Problem.DUPLICATE)
        val roles = listOf(Role.NEGATIVE to negative, Role.OPEN to open, Role.DARK to dark)
        // Refuse the whole readout; do not present a surviving subset as a profile.
        val bands = (0 until STRIPS).map { k ->
            check()
            val sum = LongArray(3)
            for (y in 0 until SITE_SIDE) {
                check()
                for (x in (k * STRIP_SITES) until ((k + 1) * STRIP_SITES)) {
                    for (j in roles.indices) {
                        val q = roles[j].second[y * SITE_SIDE + x].toInt() and 65535
                        if (q >= white) throw Refused(Problem.CLIPPED, k + 1, roles[j].first)
                        sum[j] += q
                    }
                }
            }
            val numer = sum[0] - sum[2]
            val denom = sum[1] - sum[2]
            if (numer <= 0 || denom <= 0 || numer > denom) throw Refused(Problem.RANGE, k + 1)
            // Small differences are dominated by a few code levels: exclude
            // this corner of the logarithm. These are operational code floors,
            // not sensitivity, SNR, full-well or guarantees of scanner stability.
            if (denom < SAMPLES_PER_STRIP * MIN_OPEN_DN) throw Refused(Problem.WEAK_OPEN, k + 1)
            if (numer < SAMPLES_PER_STRIP * MIN_SAMPLE_DN) throw Refused(Problem.WEAK_NEGATIVE, k + 1)
            val ratio = numer.toDouble() / denom
            Band(k + 1, r.firstX + k * STRIP_SENSOR_WIDTH,
                numer.toDouble() / SAMPLES_PER_STRIP, denom.toDouble() / SAMPLES_PER_STRIP,
                ratio, if (numer == denom) 0.0 else -log10(ratio))
        }
        check()
        return Report(r, bands)
    }
}
