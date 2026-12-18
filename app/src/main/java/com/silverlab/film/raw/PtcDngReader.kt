package com.silverlab.film.raw

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

internal enum class PtcProblem {
    SOURCE, UNREADABLE, STORAGE, CFA, ACTIVE_AREA, LEVELS, PROCESSING, IDENTITY, ISO, EXPOSURE,
    GEOMETRY, ORIENTATION, DUPLICATE, TOO_SMALL,
}

internal class PtcDenied(val reason: PtcProblem) : RuntimeException(null, null, false, false)
internal fun denyPtc(reason: PtcProblem): Nothing = throw PtcDenied(reason)

/** A bounded, known-size, positional source. The Android Files adapter owns its descriptor. */
internal interface PtcReadAt {
    val size: Long
    fun readFully(offset: Long, target: ByteArray, length: Int)
}

internal class PtcMemory(private val bytes: ByteArray) : PtcReadAt {
    override val size = bytes.size.toLong()
    override fun readFully(offset: Long, target: ByteArray, length: Int) {
        if (length !in 0..target.size || offset < 0 || offset > size - length) denyPtc(PtcProblem.STORAGE)
        bytes.copyInto(target, 0, offset.toInt(), offset.toInt() + length)
    }
}

sealed class PtcPrimary {
    internal class Ready(
        val metadata: PtcDngReader.Metadata, val plane: ShortArray,
        val strictPeerMode: PtcDngReader.ScanMode? = null,
        val losslessWitness: RawCodeLevels.LosslessPending? = null,
    ) : PtcPrimary()
    internal class Denied(val reason: PtcProblem) : PtcPrimary()
}

/** Strict portable pilot; neither this reader nor a refusal changes the ordinary RAW decoder. */
internal object PtcDngReader {
    const val MAX_BYTES = 128L * 1024 * 1024
    private const val MAX_PIXELS = 50_000_000L
    private const val MAX_ENTRIES = 512
    private const val MAX_STRIPS = 4096
    private const val MAX_WIDTH = 32768 // at most 64 KiB per U16 row
    private val computed = Regex("pro\\s*raw|hdr|pixel[ -]?shift|multi[ -]?frame|burst|stack|super\\s*resolution", RegexOption.IGNORE_CASE)
    private val incompatible = setOf(255, 288, 289, 322, 323, 324, 325, 330, 347, 50712, 50715, 50716,
        50830, 50974, 50975, 51008, 51009, 51022, 51182, 52547, 52548)

    data class Area(val top: Int, val left: Int, val bottom: Int, val right: Int) {
        val width get() = right - left
        val height get() = bottom - top
    }

    @ConsistentCopyVisibility
    data class Fraction private constructor(val n: Long, val d: Long) {
        val value get() = n.toDouble() / d
        companion object {
            fun of(n: Long, d: Long): Fraction {
                require(n >= 0 && d > 0)
                var a = n
                var b = d
                while (b != 0L) {
                    val r = a % b
                    a = b
                    b = r
                }
                return Fraction(n / a, d / a)
            }
        }
    }

    data class Metadata(
        val width: Int, val height: Int, val active: Area, val cfa: CfaPattern,
        val black: List<Fraction>, val white: Int, val orientation: Int,
        val iso: Int, val shutter: Fraction, val make: String?, val model: String?, val uniqueModel: String?,
    )

    // Optional declarations for the transmission pilot only. Matching these
    // fields never proves the same physical module, light or temperature.
    data class ScanMode(
        val exposureProgram: Long?, val exposureMode: Long?, val gainControl: Long?,
        val fNumber: Fraction?, val focalLength: Fraction?, val lensModel: String?,
        val analogBalance: List<Fraction>?,
    )

    data class DensitySof3(val offset: Long, val length: Int, val precision: Int)

    class Layout internal constructor(
        val metadata: Metadata, val endian: ByteOrder, private val rowsPerStrip: Int,
        private val offsets: LongArray, private val source: PtcReadAt, val scanMode: ScanMode? = null,
        val densitySof3: DensitySof3? = null,
    ) {
        fun walkDensitySof3(rowA: IntArray, rowB: IntArray, check: () -> Unit, sink: StrictLosslessStrip.Sink) {
            val wire = densitySof3 ?: denyPtc(PtcProblem.STORAGE)
            StrictLosslessStrip.walkPositional(source,wire.offset,wire.length,metadata.width,metadata.height,
                wire.precision,rowA,rowB,check,sink)
        }
        /** Exactly the full stored row; ActiveArea is a separate, validated sensor-coordinate window. */
        fun readRow(y: Int, target: ByteArray) {
            if (densitySof3 != null || y !in 0 until metadata.height || target.size < metadata.width * 2) denyPtc(PtcProblem.STORAGE)
            val stride = metadata.width * 2
            source.readFully(offsets[y / rowsPerStrip] + (y % rowsPerStrip).toLong() * stride, target, stride)
        }

        /** A compact stored-pixel span; do not read the rest of the row for D(x). */
        fun readWindowRow(y: Int, x: Int, width: Int, target: ByteArray) {
            if (densitySof3 != null || y !in 0 until metadata.height || width !in 1..metadata.width || x !in 0..metadata.width - width ||
                target.size < width * 2) denyPtc(PtcProblem.STORAGE)
            val stride = metadata.width * 2
            source.readFully(offsets[y / rowsPerStrip] + (y % rowsPerStrip).toLong() * stride + 2L * x,
                target, width * 2)
        }
    }

    private data class Span(val start: Long, val end: Long) {
        fun overlaps(other: Span) = start < other.end && other.start < end
    }
    private data class Field(val type: Int, val count: Int, val start: Long)
    private data class Directory(val values: Map<Int, Field>, val next: Long)

    fun read(source: PtcReadAt, check: () -> Unit = {}): Layout = Parser(source, check, false).layout()

    // Relative CFA/BlackLevel origin is used explicitly by D(x). Keep the
    // existing PTC even-phase contract, duplicate/exposure rules and verdicts.
    fun readDensity(source: PtcReadAt, check: () -> Unit = {}): Layout = Parser(source, check, true).layout()

    // The ordinary U16/U16 pair remains on its original metadata/matching
    // contract. The stricter facts apply only when at least one side is SOF3.
    fun readPairSource(source: PtcReadAt, strictPeer: Boolean = false, check: () -> Unit = {}): Layout =
        Parser(source, check, false, pairSource=true, strictPeer=strictPeer).layout()

    fun bind(
        bytes: ByteArray, plane: ShortArray, fullW: Int, fullH: Int, activeW: Int, activeH: Int,
        cfa: CfaPattern, legacyArea: List<Int>,
    ): PtcPrimary = try {
        val raw = PtcMemory(bytes)
        val m = read(raw).metadata
        verifyOwned(m,plane,fullW,fullH,activeW,activeH,cfa,legacyArea)
        // Only metadata is consulted here, and no input ByteArray/reader is
        // retained. A plain PTC pair does not require this extra attestation.
        val strictMode = try {readPairSource(raw,strictPeer=true).scanMode} catch (_: PtcDenied) {null}
        PtcPrimary.Ready(m,plane,strictPeerMode=strictMode)
    } catch (e: PtcDenied) {
        PtcPrimary.Denied(e.reason)
    }

    fun bindSof3(
        bytes: ByteArray, plane: ShortArray, fullW: Int, fullH: Int, activeW: Int, activeH: Int,
        cfa: CfaPattern, legacyArea: List<Int>, rawLevels: RawCodeLevels,
    ): PtcPrimary = try {
        val input = readPairSource(PtcMemory(bytes),strictPeer=true)
        if (input.densitySof3==null) denyPtc(PtcProblem.STORAGE)
        val m = input.metadata
        verifyOwned(m,plane,fullW,fullH,activeW,activeH,cfa,legacyArea)
        val witness = rawLevels as? RawCodeLevels.LosslessPending ?: denyPtc(PtcProblem.STORAGE)
        PtcPrimary.Ready(m,plane,strictPeerMode=checkNotNull(input.scanMode),losslessWitness=witness)
    } catch (e: PtcDenied) {
        PtcPrimary.Denied(e.reason)
    }

    private fun verifyOwned(m: Metadata, plane: ShortArray, fullW: Int, fullH: Int, activeW: Int, activeH: Int,
                            cfa: CfaPattern, legacyArea: List<Int>) {
        if (m.width != fullW || m.height != fullH || m.active.width != activeW || m.active.height != activeH ||
            listOf(m.active.top,m.active.left,m.active.bottom,m.active.right) != legacyArea ||
            plane.size.toLong() != activeW.toLong() * activeH || cfa != m.cfa) denyPtc(PtcProblem.GEOMETRY)
    }

    fun sameShutter(a: Fraction, b: Fraction): Boolean =
        abs(a.value - b.value) <= maxOf(1e-9, 1e-5 * maxOf(a.value, b.value))

    private class Parser(
        private val source: PtcReadAt, private val check: () -> Unit, private val density: Boolean,
        private val pairSource: Boolean = false, private val strictPeer: Boolean = false,
    ) {
        private lateinit var endian: ByteOrder
        private val occupied = ArrayList<Span>()
        private val directories = ArrayList<Span>()

        private fun span(off: Long, size: Long, reason: PtcProblem = PtcProblem.STORAGE): Span {
            if (off < 0 || size < 0 || off > source.size - size) denyPtc(reason)
            return Span(off, off + size)
        }
        private fun data(off: Long, len: Int): ByteArray {
            span(off, len.toLong())
            check()
            return ByteArray(len).also { source.readFully(off, it, len) }
        }
        private fun buf(off: Long, len: Int) = ByteBuffer.wrap(data(off,len)).order(endian)
        private fun ByteBuffer.u16(offset: Int) = getShort(offset).toInt() and 0xffff
        private fun ByteBuffer.u32(offset: Int) = getInt(offset).toLong() and 0xffffffffL
        private fun unit(t: Int): Int = when(t) {
            1,2,6,7 -> 1
            3,8 -> 2
            4,9,11,13 -> 4
            5,10,12 -> 8
            else -> denyPtc(PtcProblem.STORAGE)
        }
        private fun directory(off: Long): Directory {
            if (off < 8) denyPtc(PtcProblem.STORAGE)
            val n = buf(off, 2).u16(0)
            if (n !in 1..MAX_ENTRIES) denyPtc(PtcProblem.STORAGE)
            val table = span(off, (6 + 12 * n).toLong())
            if (directories.any(table::overlaps) || occupied.any(table::overlaps)) denyPtc(PtcProblem.STORAGE)
            directories.add(table)
            val b = buf(off + 2, n * 12 + 4)
            val tags = HashMap<Int,Field>()
            for (i in 0 until n) {
                val at = i * 12
                val tag = b.u16(at)
                val type = b.u16(at + 2)
                val count = b.u32(at + 4)
                if (count !in 1..MAX_BYTES) denyPtc(PtcProblem.STORAGE)
                val bytes = unit(type) * count
                val start = if (bytes <= 4) off + 2 + at + 8 else b.u32(at + 8)
                val value = span(start, bytes)
                if (bytes > 4) {
                    if (start < 8 || directories.any(value::overlaps)) denyPtc(PtcProblem.STORAGE)
                    occupied.add(value)
                }
                if (tags.put(tag, Field(type, count.toInt(), start)) != null) denyPtc(PtcProblem.STORAGE)
            }
            return Directory(tags,b.u32(n*12))
        }
        private fun get(tags: Map<Int,Field>, tag: Int, n: Int, reason: PtcProblem, vararg types: Int): Field {
            val f = tags[tag] ?: denyPtc(reason)
            if (f.count != n || f.type !in types) denyPtc(reason)
            return f
        }
        private fun scalar(tags: Map<Int,Field>, tag: Int, reason: PtcProblem, vararg types: Int): Long {
            val f = get(tags,tag,1,reason,*types)
            return integers(f)[0]
        }
        private fun optional(tags: Map<Int,Field>, tag: Int, fallback: Long, reason: PtcProblem, vararg types: Int) =
            if (tag in tags) scalar(tags,tag,reason,*types) else fallback
        private fun integers(f: Field): LongArray {
            val size = unit(f.type)
            val b = buf(f.start, size * f.count)
            return LongArray(f.count) {
                when (f.type) {
                    1 -> b[it].toLong() and 255L
                    3 -> b.u16(2*it).toLong()
                    4,13 -> b.u32(4*it)
                    else -> denyPtc(PtcProblem.STORAGE)
                }
            }
        }
        private fun fractions(f: Field, reason: PtcProblem): List<Fraction> {
            val b = buf(f.start, 8*f.count)
            return List(f.count) { i ->
                val den = b.u32(i*8+4)
                if (den == 0L) denyPtc(reason)
                Fraction.of(b.u32(i*8),den)
            }
        }
        private fun words(tags: Map<Int, Field>, tag: Int): String? {
            val f = tags[tag] ?: return null
            if (f.type != 2 || f.count !in 1..1024) denyPtc(PtcProblem.IDENTITY)
            val b = data(f.start,f.count)
            val end = b.indexOf(0.toByte()).let { if (it < 0) b.size else it }
            if ((0 until end).any { (b[it].toInt() and 255) !in 32..126 }) denyPtc(PtcProblem.IDENTITY)
            return String(b,0,end,Charsets.US_ASCII).trim().takeIf { it.isNotEmpty() }
        }

        fun layout(): Layout {
            if (source.size !in 16..MAX_BYTES) denyPtc(PtcProblem.STORAGE)
            val header = data(0,8)
            endian = when {
                header[0] == 73.toByte() && header[1] == 73.toByte() -> ByteOrder.LITTLE_ENDIAN
                header[0] == 77.toByte() && header[1] == 77.toByte() -> ByteOrder.BIG_ENDIAN
                else -> denyPtc(PtcProblem.SOURCE)
            }
            val b = ByteBuffer.wrap(header).order(endian)
            if (b.u16(2) != 42) denyPtc(PtcProblem.SOURCE)
            val root = directory(b.u32(4))
            val t = root.values
            if (root.next != 0L || incompatible.any(t::containsKey) ||
                optional(t,254,0,PtcProblem.SOURCE,4) != 0L) denyPtc(PtcProblem.PROCESSING)
            val exif = if (34665 in t) directory(scalar(t,34665,PtcProblem.STORAGE,4,13)) else null
            val e = exif?.values ?: emptyMap()
            if ((exif?.next ?: 0L) != 0L || e.keys.any { it in incompatible || it in setOf(
                    254,256,257,258,259,262,266,273,277,278,279,284,317,339,33421,33422,34665,
                    50706,50710,50711,50713,50714,50717,50718,50734,50829) })
                denyPtc(PtcProblem.PROCESSING)
            val version = integers(get(t,50706,4,PtcProblem.SOURCE,1))
            if (version[0] != 1L || version[1] > 7L ||
                scalar(t,262,PtcProblem.SOURCE,3) != 32803L) denyPtc(PtcProblem.SOURCE)
            val compression = scalar(t,259,PtcProblem.STORAGE,3)
            val precision = scalar(t,258,PtcProblem.STORAGE,3)
            val sof3 = (density || pairSource) && compression == 7L
            val strictSettings = density || (pairSource && (sof3 || strictPeer))
            if (if (sof3) version[1] < 1L || precision !in listOf(12L,16L)
                else compression != 1L || precision != 16L) denyPtc(PtcProblem.STORAGE)
            if (scalar(t,277,PtcProblem.STORAGE,3) != 1L ||
                listOf(266,284,317,339).any { optional(t,it,1,PtcProblem.STORAGE,3) != 1L })
                denyPtc(PtcProblem.STORAGE)
            val w = scalar(t,256,PtcProblem.STORAGE,3,4)
            val h = scalar(t,257,PtcProblem.STORAGE,3,4)
            if (w !in 1..MAX_WIDTH.toLong() || h < 1 || h > MAX_PIXELS / w ||
                (sof3 && (w < 2 || h > 32768))) denyPtc(PtcProblem.STORAGE)
            val width = w.toInt()
            val height = h.toInt()
            val rows = scalar(t,278,PtcProblem.STORAGE,3,4).coerceAtMost(h).toInt()
            if (rows < 1) denyPtc(PtcProblem.STORAGE)
            val n = 1+(height-1)/rows
            if (n > MAX_STRIPS || (sof3 && n != 1)) denyPtc(PtcProblem.STORAGE)
            val offsets = integers(get(t,273,n,PtcProblem.STORAGE,3,4))
            val counts = integers(get(t,279,n,PtcProblem.STORAGE,3,4))
            val strips=(0 until n).map { i ->
                val len = if (sof3) counts[i] else 2L*width*minOf(rows,height-i*rows)
                if (offsets[i] < 8 || counts[i] != len || (sof3 && len !in 4L..MAX_BYTES))
                    denyPtc(PtcProblem.STORAGE)
                span(offsets[i],len)
            }.sortedBy { it.start }
            if (strips.zipWithNext().any { (a,b) -> a.overlaps(b) }) denyPtc(PtcProblem.STORAGE)
            for (area in occupied + directories) {
                var low=0
                var high=strips.size
                while(low<high) {
                    val mid=(low+high)/2
                    if (strips[mid].end<=area.start) low=mid+1 else high=mid
                }
                if (low<strips.size && strips[low].overlaps(area)) denyPtc(PtcProblem.STORAGE)
            }

            val cfaDim=integers(get(t,33421,2,PtcProblem.CFA,3))
            if (!cfaDim.contentEquals(longArrayOf(2,2)) || optional(t,50711,1,PtcProblem.CFA,3)!=1L ||
                (50710 in t && !integers(get(t,50710,3,PtcProblem.CFA,1)).contentEquals(longArrayOf(0,1,2))))
                denyPtc(PtcProblem.CFA)
            val cfa = when (integers(get(t,33422,4,PtcProblem.CFA,1)).toList()) {
                listOf(0L,1L,1L,2L) -> CfaPattern.RGGB
                listOf(1L,0L,2L,1L) -> CfaPattern.GRBG
                listOf(1L,2L,0L,1L) -> CfaPattern.GBRG
                listOf(2L,1L,1L,0L) -> CfaPattern.BGGR
                else -> denyPtc(PtcProblem.CFA)
            }
            val a = if (50829 in t) integers(get(t,50829,4,PtcProblem.ACTIVE_AREA,3,4)) else longArrayOf(0,0,h,w)
            if (a[0] < 0 || a[1] < 0 || a[2] > h || a[3] > w ||
                a[2] <= a[0] || a[3] <= a[1] || (!density && (a[0] % 2 != 0L || a[1] % 2 != 0L)))
                denyPtc(PtcProblem.ACTIVE_AREA)
            val active = Area(a[0].toInt(),a[1].toInt(),a[2].toInt(),a[3].toInt())

            val blackN = if (50713 in t) when (integers(get(t,50713,2,PtcProblem.LEVELS,3)).toList()) {
                listOf(1L,1L) -> 1
                listOf(2L,2L) -> 4
                else -> denyPtc(PtcProblem.LEVELS)
            } else 1
            val field=get(t,50714,blackN,PtcProblem.LEVELS,3,4,5)
            val blacks=if (field.type==5) fractions(field,PtcProblem.LEVELS) else integers(field).map {Fraction.of(it,1)}
            val black=List(4) {blacks[it%blackN]}
            val white=scalar(t,50717,PtcProblem.LEVELS,3,4)
            if (white !in 1L..((1L shl precision.toInt())-1L) || black.any { it.n>=white*it.d }) denyPtc(PtcProblem.LEVELS)
            val one=Fraction.of(1,1)
            if ((50718 in t && fractions(get(t,50718,2,PtcProblem.PROCESSING,5),PtcProblem.PROCESSING).any {it!=one}) ||
                (50734 in t && fractions(get(t,50734,1,PtcProblem.PROCESSING,5),PtcProblem.PROCESSING)[0]!=one))
                denyPtc(PtcProblem.PROCESSING)
            val both=listOf(t,e)
            val processing=both.filter {50935 in it}.map { fractions(get(it,50935,1,PtcProblem.PROCESSING,5),PtcProblem.PROCESSING)[0] }
            if (processing.isEmpty() || processing.any {it.n!=0L}) denyPtc(PtcProblem.PROCESSING)
            for (tags in both) for (tag in listOf(270,271,272,305,50708)) {
                if (words(tags,tag)?.let(computed::containsMatchIn)==true) denyPtc(PtcProblem.PROCESSING)
            }
            fun identity(tag:Int):String? {
                val values=both.mapNotNull {words(it,tag)}
                if(values.distinct().size>1) denyPtc(PtcProblem.IDENTITY)
                return values.firstOrNull()
            }
            val model=identity(272)
            val unique=identity(50708)
            if(model==null && unique==null) denyPtc(PtcProblem.IDENTITY)
            val iso=both.filter {34855 in it}.map {scalar(it,34855,PtcProblem.ISO,3)}
            if(iso.isEmpty() || iso.any {it<=0L} || iso.distinct().size!=1) denyPtc(PtcProblem.ISO)
            val times=both.filter {33434 in it}.map {fractions(get(it,33434,1,PtcProblem.EXPOSURE,5),PtcProblem.EXPOSURE)[0]}
            if(times.isEmpty() || times.any { it.n == 0L || if (strictSettings) times[0] != it else !sameShutter(times[0], it) })
                denyPtc(PtcProblem.EXPOSURE)
            val orientations=both.filter {274 in it}.map {scalar(it,274,PtcProblem.ORIENTATION,3)}
            if(orientations.any {it !in 1..8} || orientations.distinct().size>1) denyPtc(PtcProblem.ORIENTATION)
            val m=Metadata(width,height,active,cfa,black,white.toInt(),(orientations.firstOrNull()?:1).toInt(),
                iso[0].toInt(),times[0],identity(271),model,unique)
            val mode = if (strictSettings) {
                if (m.uniqueModel == null && (m.make == null || m.model == null)) denyPtc(PtcProblem.IDENTITY)
                if (orientations.isEmpty()) denyPtc(PtcProblem.ORIENTATION)
                fun flag(tag: Int, range: LongRange): Long? {
                    val values = both.filter { tag in it }.map { scalar(it, tag, PtcProblem.PROCESSING, 3) }
                    if (values.distinct().size > 1 || values.any { it !in range }) denyPtc(PtcProblem.PROCESSING)
                    return values.firstOrNull()
                }
                fun optical(tag: Int): Fraction? {
                    val values = both.filter { tag in it }.map {
                        fractions(get(it, tag, 1, PtcProblem.PROCESSING, 5), PtcProblem.PROCESSING)[0]
                    }
                    if (values.distinct().size > 1 || values.any { it.n == 0L }) denyPtc(PtcProblem.PROCESSING)
                    return values.firstOrNull()
                }
                // AnalogBalance, unlike AsShotNeutral, describes gain already
                // applied to stored RAW values. Do not normalize it away.
                if (50727 in e) denyPtc(PtcProblem.PROCESSING)
                val analog = if (50727 in t) fractions(
                    get(t, 50727, 3, PtcProblem.PROCESSING, 5), PtcProblem.PROCESSING
                ) else null
                if (analog?.any { it.n == 0L } == true) denyPtc(PtcProblem.PROCESSING)
                ScanMode(flag(34850, 0L..8L), flag(41986, 0L..2L), flag(41991, 0L..4L),
                    optical(33437), optical(37386), identity(42036), analog)
            } else null
            val wire = if (sof3) DensitySof3(offsets[0],counts[0].toInt(),precision.toInt()) else null
            return Layout(m,endian,rows,offsets,source,mode,wire)
        }
    }
}
