package com.silverlab.film.raw

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Same active RAW codes at different origins; margins never supply visible or measured samples. */
class DngActiveAreaTest {
    private data class Tag(val type: Int, val count: Int, val bytes: ByteArray)
    private val colors = listOf(
        byteArrayOf(0, 1, 1, 2), byteArrayOf(1, 0, 2, 1),
        byteArrayOf(1, 2, 0, 1), byteArrayOf(2, 1, 1, 0)
    )
    private val base = intArrayOf(2400, 6100, 9300, 13400)
    private fun code(x: Int, y: Int) = base[2 * (y and 1) + (x and 1)] + x * 53 + y * 37 + (x * y) % 47
    private val blackLevels = intArrayOf(353, 419, 571, 709)

    private fun fixture(
        top: Int, left: Int, activeW: Int, activeH: Int,
        cfa: ByteArray, order: ByteOrder, scalarBlack: Boolean
    ): ByteArray {
        val storedW = 20
        val storedH = 19
        val rowsPerStrip = 7
        val stripAt = 2048
        val raster = ByteBuffer.allocate(stripAt + storedW * storedH * 2).order(order)
        fun shorts(vararg a: Int) = Tag(3, a.size, ByteBuffer.allocate(a.size * 2).order(order)
            .apply { a.forEach { putShort(it.toShort()) } }.array())
        fun longs(vararg a: Int) = Tag(4, a.size, ByteBuffer.allocate(a.size * 4).order(order)
            .apply { a.forEach(::putInt) }.array())
        fun rational(type: Int, vararg a: Int) = Tag(type, a.size, ByteBuffer.allocate(8 * a.size).order(order)
            .apply { a.forEach { putInt(it); putInt(1) } }.array())
        fun ascii(s: String) = Tag(2, s.length + 1, (s + '\u0000').toByteArray(Charsets.US_ASCII))
        fun bytes(vararg a: Byte) = Tag(1, a.size, a)
        val tags = sortedMapOf(
            254 to longs(0), 256 to longs(storedW), 257 to longs(storedH), 258 to shorts(16), 259 to shorts(1),
            262 to shorts(32803), 273 to longs(stripAt, stripAt + 2 * storedW * 7, stripAt + 2 * storedW * 14),
            274 to shorts(1), 277 to shorts(1), 278 to longs(rowsPerStrip), 279 to longs(storedW * 14, storedW * 14, storedW * 10),
            284 to shorts(1), 33421 to shorts(2, 2), 33422 to bytes(*cfa),
            50706 to bytes(1, 4, 0, 0), 50707 to bytes(1, 1, 0, 0), 50708 to ascii("Synthetic active Bayer"),
            50710 to bytes(0, 1, 2), 50711 to shorts(1),
            50713 to shorts(if (scalarBlack) 1 else 2, if (scalarBlack) 1 else 2),
            50714 to if (scalarBlack) shorts(blackLevels[0]) else shorts(*blackLevels),
            50717 to longs(48000), 50721 to rational(10, 1, 0, 0, 0, 1, 0, 0, 0, 1),
            50728 to rational(5, 1, 1, 1), 50778 to shorts(21),
            50829 to longs(top, left, top + activeH, left + activeW), 50935 to rational(5, 0)
        )
        val magic = if (order == ByteOrder.LITTLE_ENDIAN) 73.toByte() else 77.toByte()
        raster.put(magic).put(magic).putShort(42).putInt(8).putShort(tags.size.toShort())
        var payloadAt = 512
        for ((key, tag) in tags) {
            raster.putShort(key.toShort()).putShort(tag.type.toShort()).putInt(tag.count)
            if (tag.bytes.size <= 4) {
                raster.put(tag.bytes).put(ByteArray(4 - tag.bytes.size))
            } else {
                raster.putInt(payloadAt)
                val next = raster.position()
                raster.position(payloadAt); raster.put(tag.bytes); payloadAt = raster.position()
                raster.position(next)
            }
        }
        raster.putInt(0)
        raster.position(stripAt)
        for (y in 0 until storedH) for (x in 0 until storedW) {
            val q = if (x in left until left + activeW && y in top until top + activeH) code(x-left,y-top)
                else 59000 + y * storedW + x
            raster.putShort(q.toShort())
        }
        return raster.array()
    }

    @Test fun exactActiveAreaPreservesDeclaredCfaAndBlackForAllOriginParities() {
        val mismatches = mutableListOf<String>()
        for ((index,cfa) in colors.withIndex()) for (top in 2..3) for (left in 4..5)
            for ((w,h) in listOf(11 to 10, 12 to 9)) for (scalarBlack in listOf(false,true)) {
                val pattern = CfaPattern.entries[index]
                val order = if ((top + left + index) % 2 == 0) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
                val wire = fixture(top,left,w,h,cfa,order,scalarBlack)
                val decoded = checkNotNull(DngDecoder.parseHighBitDepthDng(wire,0,null,fromFilesForSfr=true))
                assertEquals(pattern,decoded.cfaPattern)
                assertArrayEquals(FloatArray(4) { blackLevels[if (scalarBlack) 0 else it].toFloat() }, decoded.blackLevel,0f)
                assertEquals(48000f,decoded.whiteLevel,0f)
                assertNotNull(decoded.rms48Phases)
                assertArrayEquals(Rms48Phases.fromOriginalContainer(wire)!!.words, decoded.rms48Phases!!.words, 0f)
                val buffer = checkNotNull(decoded.bayerData)
                val expected = ShortArray(w*h) { code(it % w,it / w).toShort() }
                if (decoded.width != w || decoded.height != h || !buffer.contentEquals(expected)) {
                    mismatches += "$pattern origin=($left,$top) active=${w}x$h actual=${decoded.width}x${decoded.height} " +
                        "first=${buffer[0].toInt() and 65535} expected=${code(0,0)} black=${decoded.blackLevel.toList()}"
                }
                if ((top or left) and 1 != 0) {
                    assertEquals(RawCodeLevels.Unavailable(RawCodeLevels.Reason.ACTIVE_AREA),decoded.rawCodeLevels)
                    assertEquals(PtcProblem.ACTIVE_AREA,(decoded.ptcPrimary as PtcPrimary.Denied).reason)
                } else {
                    val proof = decoded.rawCodeLevels as RawCodeLevels.Verified
                    assertEquals(pattern,proof.cfa)
                    assertNotNull(proof.sfrInput)
                }
            }
        mismatches.forEach(::println)
        assertTrue("Only ActiveArea samples may reach the renderer; ${mismatches.size} wrong crops",mismatches.isEmpty())
    }
}
