package com.silverlab.film.raw

import java.nio.ByteBuffer

/**
 * A fail-closed witness for code-space diagnostics, not a replacement for DngDecoder.
 * Uncompressed stays on the established path; SOF3 requires a separate lazy witness.
 * The app's existing renderer still opens any formats it previously supported.
 */
internal object DngCodeLevels {
    private data class Tag(val type: Int, val count: Int, val start: Int)
    private data class Strip(val offset: Int, val length: Int, val top: Int, val rows: Int)

    private const val MAX_WITNESS_PIXELS = 60_000_000L
    private const val MAX_WITNESS_BYTES = 128 * 1024 * 1024
    private const val MAX_WITNESS_STRIPS = 4096
    private class Declined(val reason: RawCodeLevels.Reason) : RuntimeException(null, null, false, false)
    private fun reject(reason: RawCodeLevels.Reason): Nothing = throw Declined(reason)
    private val source = RawCodeLevels.Reason.SOURCE
    private val storage = RawCodeLevels.Reason.STORAGE
    private val cfaFailure = RawCodeLevels.Reason.CFA
    private val activeFailure = RawCodeLevels.Reason.ACTIVE_AREA
    private val levelsFailure = RawCodeLevels.Reason.DECLARED_LEVELS
    private val transform = RawCodeLevels.Reason.TRANSFORM

    fun inspect(
        b: ByteBuffer, ifd0: Int, fullWidth: Int, fullHeight: Int, outputWidth: Int, outputHeight: Int,
        isUnambiguousPrimaryBayer: Boolean, losslessPlane: ShortArray? = null, sfrFilesPlane: ShortArray? = null,
        densityRegion: DngDensityProfile.Region? = null,
    ): RawCodeLevels {
        if (!isUnambiguousPrimaryBayer) return RawCodeLevels.Unavailable(source)
        return try {
            validate(b, ifd0, fullWidth, fullHeight, outputWidth, outputHeight, losslessPlane, sfrFilesPlane, densityRegion)
        } catch (e: Declined) {
            RawCodeLevels.Unavailable(e.reason)
        } catch (_: IndexOutOfBoundsException) {
            RawCodeLevels.Unavailable(storage)
        }
    }

    private fun validate(
        b: ByteBuffer, start: Int, w: Int, h: Int, outW: Int, outH: Int, losslessPlane: ShortArray?, sfrFilesPlane: ShortArray?,
        densityRegion: DngDensityProfile.Region?,
    ): RawCodeLevels {
        val capacity = b.capacity()
        if (start < 8 || start.toLong() + 2 > capacity || w !in 2..32768 || h !in 2..32768) reject(storage)
        fun ushort(at: Int) = b.getShort(at).toInt() and 0xFFFF
        fun uint(at: Int) = b.getInt(at).toLong() and 0xFFFF_FFFFL
        val entries = ushort(start)
        val endOfIfd = start.toLong() + 2L + entries * 12L + 4L
        if (entries !in 1..4096 || endOfIfd > capacity) reject(storage)
        if (uint(endOfIfd.toInt() - 4) != 0L) reject(source)
        val tags = HashMap<Int, Tag>(entries)
        val occupied = ArrayList<LongRange>()
        occupied.add(0L until 8L)
        occupied.add(start.toLong() until endOfIfd)
        for (i in 0 until entries) {
            val at = start + 2 + i * 12
            val id = ushort(at)
            val type = ushort(at + 2)
            val count = uint(at + 4)
            val unit = when (type) {
                1, 2, 6, 7 -> 1
                3, 8 -> 2
                4, 9, 11, 13 -> 4
                5, 10, 12 -> 8
                else -> reject(storage)
            }
            val size = count * unit
            if (size == 0L || size > capacity) reject(storage)
            val payload = if (size <= 4) (at + 8).toLong() else uint(at + 8)
            if (payload < 8 || payload + size > capacity) reject(storage)
            if (tags.put(id, Tag(type, count.toInt(), payload.toInt())) != null) reject(storage)
            if (size > 4) occupied.add(payload until (payload + size))
        }

        fun integral(t: Tag, i: Int): Long = when (t.type) {
            1 -> (b.get(t.start + i).toInt() and 0xFF).toLong()
            3 -> ushort(t.start + 2 * i).toLong()
            4 -> uint(t.start + 4 * i)
            else -> reject(storage)
        }
        fun intValue(t: Tag, i: Int, reason: RawCodeLevels.Reason): Int {
            val q = integral(t, i)
            if (q > Int.MAX_VALUE) reject(reason)
            return q.toInt()
        }
        fun integralTag(id: Int, count: Int, reason: RawCodeLevels.Reason, vararg types: Int): Tag {
            val t = tags[id] ?: reject(reason)
            if (t.count != count || t.type !in types) reject(reason)
            return t
        }
        fun scalar(id: Int, reason: RawCodeLevels.Reason, vararg types: Int): Int =
            intValue(integralTag(id, 1, reason, *types), 0, reason)
        fun rational(t: Tag, i: Int): Double {
            val n = uint(t.start + 8 * i)
            val d = uint(t.start + 8 * i + 4)
            if (d == 0L) reject(levelsFailure)
            return n.toDouble() / d
        }

        val version = integralTag(50706, 4, source, 1)
        if (integral(version, 0) != 1L || 330 in tags ||
            scalar(277, source, 3) != 1 || scalar(262, source, 3) != 32803) reject(source)
        val compression = scalar(259, storage, 3)
        if (compression !in listOf(1, 7) || listOf(322, 323, 324, 325).any { it in tags } ||
            (317 in tags && scalar(317, storage, 3) != 1) ||
            (284 in tags && scalar(284, storage, 3) != 1) ||
            (266 in tags && scalar(266, storage, 3) != 1) ||
            (339 in tags && scalar(339, storage, 3) != 1)) reject(storage)
        if (compression == 7) {
            if (losslessPlane == null || (254 in tags && scalar(254, source, 4) != 0)) reject(source)
            if (integral(version, 1) < 1L || capacity > MAX_WITNESS_BYTES ||
                w.toLong() * h > MAX_WITNESS_PIXELS || 347 in tags) reject(storage)
            // Conservative diagnostic subset: do not infer native sample ordering or
            // physical site when a DNG declares special layout or processing operators.
            if (listOf(50974, 50975, 52547, 51008, 51009, 51022).any { it in tags }) reject(transform)
        }
        if (scalar(256, storage, 3, 4) != w || scalar(257, storage, 3, 4) != h) reject(storage)
        val depth = scalar(258, storage, 3)
        if (depth !in setOf(10, 12, 14, 16)) reject(storage)
        val rows = scalar(278, storage, 3, 4)
        if (rows < 1) reject(storage)
        val nStrips = (h - 1) / rows + 1
        if (compression == 7 && nStrips > MAX_WITNESS_STRIPS) reject(storage)
        val offsets = integralTag(273, nStrips, storage, 3, 4)
        val lengths = integralTag(279, nStrips, storage, 3, 4)
        val rowBytes = (w.toLong() * depth + 7) / 8
        val ranges = ArrayList<LongRange>(nStrips)
        val strips = if (compression == 7) ArrayList<Strip>(nStrips) else null
        for (i in 0 until nStrips) {
            val off = integral(offsets, i)
            val len = integral(lengths, i)
            val top = i * rows
            val stripRows = minOf(rows, h - top)
            if (off < 8 || off + len > capacity ||
                (if (compression == 7) len < 4 else len != rowBytes * stripRows)) reject(storage)
            ranges.add(off until off + len)
            strips?.add(Strip(off.toInt(), len.toInt(), top, stripRows))
        }
        ranges.sortBy { it.first }
        for (i in 1 until ranges.size) if (ranges[i].first <= ranges[i-1].last) reject(storage)
        // Tag payloads must not overlap a raw strip. Binary search to avoid a metadata×strips loop.
        for (meta in occupied) {
            var l = 0
            var r = ranges.size
            while (l < r) {
                val mid = (l + r) / 2
                if (ranges[mid].last < meta.first) l = mid + 1 else r = mid
            }
            if (l < ranges.size && ranges[l].first <= meta.last) reject(storage)
        }

        val repeatCfa = integralTag(33421, 2, cfaFailure, 3)
        if (integral(repeatCfa, 0) != 2L || integral(repeatCfa, 1) != 2L ||
            (50711 in tags && scalar(50711, cfaFailure, 3) != 1)) reject(cfaFailure)
        if (50710 in tags) {
            val map = integralTag(50710, 3, cfaFailure, 1)
            if ((0..2).any { integral(map, it) != it.toLong() }) reject(cfaFailure)
        }
        val cfaTag = integralTag(33422, 4, cfaFailure, 1)
        val cfa = when (List(4) { integral(cfaTag, it).toInt() }) {
            listOf(0,1,1,2) -> CfaPattern.RGGB
            listOf(1,0,2,1) -> CfaPattern.GRBG
            listOf(1,2,0,1) -> CfaPattern.GBRG
            listOf(2,1,1,0) -> CfaPattern.BGGR
            else -> reject(cfaFailure)
        }

        if (50830 in tags) reject(activeFailure)
        val area = if (50829 in tags) {
            val a = integralTag(50829, 4, activeFailure, 3, 4)
            fun get(i: Int) = intValue(a, i, activeFailure)
            RawCodeLevels.Region(get(1), get(0), get(3), get(2))
        } else RawCodeLevels.Region.full(w, h)
        if (!area.inside(w,h) || area.right - area.left != outW || area.bottom - area.top != outH)
            reject(activeFailure)

        if (50715 in tags || 50716 in tags) reject(transform)
        val maximum = (1 shl depth) - 1
        if (50712 in tags) {
            // The legacy decoder maps all samples (and clamps to the end). A
            // partial identity table is therefore not enough to preserve codes.
            val linear = integralTag(50712, maximum + 1, transform, 3)
            for (i in 0..maximum) if (integral(linear, i) != i.toLong()) reject(transform)
        }
        val nBlack = if (50713 in tags) {
            val repeat = integralTag(50713, 2, levelsFailure, 3)
            when (val row = integral(repeat, 0)) {
                1L, 2L -> if (row == integral(repeat, 1)) (row * row).toInt() else reject(levelsFailure)
                else -> reject(levelsFailure)
            }
        } else 1
        val k = integralTag(50714, nBlack, levelsFailure, 3, 4, 5)
        val black = List(4) { i ->
            val at = i % nBlack
            if (k.type == 5) rational(k, at) else integral(k, at).toDouble()
        }
        val white = scalar(50717, levelsFailure, 3, 4)
        val limit = if (50734 in tags) rational(integralTag(50734, 1, levelsFailure, 5), 0) else null

        // The shader/renderer uses DngDecoder's pre-existing cropped array.
        // Without a fractional/odd origin its first sample preserves CFA and black phase.
        val checked = RawLevelEligibility.checked(
            RawCodeLevels.Origin.DNG_DECLARED, cfa, RawCodeLevels.Region.full(outW, outH),
            outW, outH, white, black, limit, maximum
        )
        // Extra e-SFR gates are deliberately not gates for the existing
        // per-site RAW histogram. Neither a raw label nor NoiseProfile certifies
        // whether a saved RAW underwent resampling, companding or denoising.
        if (checked !is RawCodeLevels.Verified) return checked
        val sfr = sfrFilesPlane?.takeIf {
            (strips == null || it === losslessPlane) &&
                limit?.let { it < 1.0 } != true && white >= 256 &&
                sfrStorage(b, tags, occupied, ranges)
        }
        fun verified(patch: DngDensityProfile.CodePatch? = null): RawCodeLevels.Verified {
            if (sfr == null && patch == null) return checked
            return RawCodeLevels.Verified(checked.origin, checked.cfa, checked.region,
                checked.white, checked.black, checked.responseLimit,
                sfr?.let { BayerSfrInput(it, area, cfa, white, black) },patch)
        }
        if (strips == null) return verified()
        val plane = losslessPlane ?: reject(source)

        // Same owned original bytes already read by the DNG importer. Neither
        // copy nor re-open the path. The completed verdict retains only the
        // existing Bayer plane, and never enables e-SFR on a partial proof.
        val snapshot = b.asReadOnlyBuffer()
        return RawCodeLevels.LosslessPending(plane) { active ->
            try {
                val collector = densityRegion?.let { DngDensityProfile.PatchCollector(it) }
                proveStrips(snapshot, w, depth, strips, area, outW, outH, plane, active,collector)
                val patch = try { collector?.complete() } catch (_: PtcDenied) { null }
                verified(patch)
            } catch (_: StrictLosslessStrip.Rejected) {
                RawCodeLevels.Unavailable(storage)
            }
        }
    }

    private fun sfrStorage(
        b: ByteBuffer, tags: Map<Int, Tag>, metadata: List<LongRange>, raster: List<LongRange>
    ): Boolean {
        // Known code/spatial alterations, alternate layout, reconstructed
        // geometry or disabled raw semantics. An identity LUT tolerated by the
        // histogram is unnecessary for this stricter pilot.
        val rawTransforms = setOf(255, 288, 289, 347, 50712, 50715, 50716,
            50974, 50975, 51008, 51009, 51022, 51182, 52547, 52548)
        if (rawTransforms.any(tags::containsKey)) return false
        if (tags[254]?.let { it.type!=4 || it.count!=1 || b.getInt(it.start)!=0 } == true) return false
        // Non-unit DefaultScale encodes a different intended sample geometry.
        if (tags[50718]?.let {
                if (it.type!=5 || it.count!=2) true
                else (0..1).any { i ->
                    val at=it.start+8*i
                    b.getInt(at)==0 || b.getInt(at)!=b.getInt(at+4)
                }
            } == true) return false
        val nr=tags[50935] ?: return false
        if (nr.type!=5 || nr.count!=1 || b.getInt(nr.start)!=0 || b.getInt(nr.start+4)==0)
            return false // explicit 0/nonzero only; absent, 0/0, malformed and applied refuse.
        val exif=tags[34665] ?: return true
        if (exif.type !in listOf(4,13) || exif.count!=1) return false
        val start=b.getInt(exif.start).toLong() and 0xFFFF_FFFFL
        if (start<8 || start+2>b.limit()) return false
        val count=b.getShort(start.toInt()).toInt() and 0xFFFF
        val end=start+2+12L*count+4
        if (count !in 1..4096 || end>b.limit()) return false
        fun intersectsRaster(lo: Long, hi: Long): Boolean {
            var l=0
            var r=raster.size
            while(l<r) {
                val mid=(l+r)/2
                if(raster[mid].last<lo) l=mid+1 else r=mid
            }
            return l<raster.size && raster[l].first<hi
        }
        if (metadata.any { it.first<end && it.last>=start } || intersectsRaster(start,end)) return false
        val conflicting=rawTransforms+setOf(254,256,257,258,259,262,273,277,278,279,330,
            33422,34665,50706,50713,50714,50717,50718,50829,50935)
        val seen=HashSet<Int>()
        for(i in 0 until count) {
            val at=start.toInt()+2+12*i
            val key=b.getShort(at).toInt() and 0xFFFF
            if(key in conflicting || !seen.add(key)) return false
            val unit=when(b.getShort(at+2).toInt() and 0xFFFF) {
                1,2,6,7 -> 1
                3,8 -> 2
                4,9,11,13 -> 4
                5,10,12 -> 8
                else -> return false
            }
            val size=(b.getInt(at+4).toLong() and 0xFFFF_FFFFL)*unit
            if(size==0L || size>b.limit()) return false
            if(size>4) {
                val offset=b.getInt(at+8).toLong() and 0xFFFF_FFFFL
                if(offset<8 || offset+size>b.limit() || intersectsRaster(offset,offset+size)) return false
            }
        }
        return b.getInt(start.toInt()+2+12*count)==0
    }

    private fun proveStrips(
        snapshot: ByteBuffer, width: Int, depth: Int, strips: List<Strip>,
        area: RawCodeLevels.Region, outW: Int, outH: Int, plane: ShortArray, checkActive: () -> Unit,
        collector: DngDensityProfile.PatchCollector?,
    ) {
        checkActive()
        if (plane.size.toLong() != outW.toLong() * outH)
            throw StrictLosslessStrip.Rejected(StrictLosslessStrip.Stage.LEGACY_MISMATCH)
        val rowA = IntArray(width)
        val rowB = IntArray(width)
        for (strip in strips) {
            StrictLosslessStrip.walk(
                snapshot, strip.offset, strip.length, width, strip.rows, depth, rowA, rowB, checkActive
            ) { x, y, value ->
                val imageY = strip.top + y
                collector?.take(x,imageY,value)
                if (imageY >= area.top && imageY < area.bottom && x >= area.left && x < area.right) {
                    val i = (imageY - area.top) * outW + x - area.left
                    if ((plane[i].toInt() and 0xFFFF) != value)
                        throw StrictLosslessStrip.Rejected(StrictLosslessStrip.Stage.LEGACY_MISMATCH)
                }
            }
        }
        checkActive()
    }
}
