package com.silverlab.film.raw

import com.silverlab.film.engine.FilmShaders
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.HexFormat

class DngBlackDeltasTest {
    private data class Tag(val type: Int, val count: Int, val bytes: ByteArray)
    private val horizontal = intArrayOf(-22, -3, 62, 74, 206, 10, -18) // quarters of a DN
    private val vertical = intArrayOf(-7, 93, 21, -26, 9)
    private val black = intArrayOf(96, 301, 172, 211)
    private val width = 7
    private val height = 5
    private fun fixture(
        hAxis: IntArray? = null, vAxis: IntArray? = null, white: Int = 4095,
        order: ByteOrder = ByteOrder.LITTLE_ENDIAN, orientation: Int = 1,
        top: Int = 3, left: Int = 5, scalar: Boolean = false, uniform: Boolean = false,
        baseFractions: IntArray? = null, baseDenominator: Int = 8, omitWhite: Boolean = false,
        omitRepeat: Boolean = false, wholeArea: Boolean = false, omitArea: Boolean = false,
        shortArea: Boolean = false,
    ): ByteArray {
        fun bytes(vararg v: Byte) = Tag(1,v.size,v)
        fun shorts(vararg v: Int) = Tag(3,v.size,ByteBuffer.allocate(2*v.size).order(order)
            .apply { v.forEach { putShort(it.toShort()) } }.array())
        fun longs(vararg v: Int) = Tag(4,v.size,ByteBuffer.allocate(4*v.size).order(order)
            .apply { v.forEach(::putInt) }.array())
        fun fractions(type: Int, denominator: Int, vararg v: Int) = Tag(type,v.size,ByteBuffer.allocate(8*v.size).order(order)
            .apply { v.forEach { putInt(it); putInt(denominator) } }.array())
        fun ascii(s: String) = Tag(2, s.length+1, (s+'\u0000').toByteArray(Charsets.US_ASCII))
        val storedW=15; val storedH=11; val start=2048
        val tags=sortedMapOf(
            254 to longs(0),256 to longs(storedW),257 to longs(storedH),258 to shorts(16),259 to shorts(1),
            262 to shorts(32803),273 to longs(start),274 to shorts(orientation),277 to shorts(1),278 to longs(storedH),
            279 to longs(storedW*storedH*2),284 to shorts(1),33421 to shorts(2,2),33422 to bytes(1,0,2,1),
            50706 to bytes(1,4,0,0),50707 to bytes(1,1,0,0),50708 to ascii("Synthetic signed black"),
            50710 to bytes(0,1,2),50711 to shorts(1),50713 to shorts(if(scalar) 1 else 2,if(scalar) 1 else 2),
            50714 to when {
                scalar -> shorts(black[0])
                uniform -> shorts(*IntArray(4) { black[0] })
                baseFractions != null -> fractions(5, baseDenominator, *baseFractions)
                else -> shorts(*black)
            },50717 to longs(white),
            50721 to fractions(10,1,1,0,0,0,1,0,0,0,1),50728 to fractions(5,1,1,1,1),50778 to shorts(21),
            50829 to longs(top,left,top+height,left+width),50935 to fractions(5,1,0)
        )
        if (omitWhite) tags.remove(50717)
        if (omitRepeat) tags.remove(50713)
        if (omitArea) tags.remove(50829)
        else if (shortArea) tags[50829] = shorts(top,left,top+height,left+width)
        else if (wholeArea) tags[50829] = longs(0,0,storedH,storedW)
        if(hAxis!=null) tags[50715]=fractions(10,4,*hAxis)
        if(vAxis!=null) tags[50716]=fractions(10,4,*vAxis)
        val b=ByteBuffer.allocate(start+storedW*storedH*2).order(order)
        val endian=if(order==ByteOrder.LITTLE_ENDIAN) 73.toByte() else 77.toByte()
        b.put(endian).put(endian).putShort(42).putInt(8).putShort(tags.size.toShort())
        var payload=512
        for((id,tag) in tags) {
            b.putShort(id.toShort()).putShort(tag.type.toShort()).putInt(tag.count)
            if(tag.bytes.size<=4) b.put(tag.bytes).put(ByteArray(4-tag.bytes.size))
            else {
                b.putInt(payload); val next=b.position()
                b.position(payload); b.put(tag.bytes); payload=b.position(); b.position(next)
            }
        }
        b.putInt(0); b.position(start)
        for(y in 0 until storedH) for(x in 0 until storedW)
            b.putShort(if(x in left until left+width && y in top until top+height)
                (300+17*((y-top)*width+x-left)).toShort() else 7)
        return b.array()
    }

    private fun decode(bytes: ByteArray) = checkNotNull(DngDecoder.parseHighBitDepthDng(bytes,0,null,fromFilesForSfr=true))
    private fun phase(x: Int, y: Int) = (x and 1)+2*(y and 1)

    @Test fun supportsSignedAxesInTheActiveCropBeforeRotationAndLeavesTheOriginalBayerOwned() {
        for ((h,v) in listOf(horizontal to null,null to vertical,horizontal to vertical)) {
            val f=decode(fixture(h,v,order=if(h==null) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN,orientation=8))
            val d=checkNotNull(f.dngBlackDeltas)
            assertEquals(270,f.rotationDegrees)
            assertEquals(CfaPattern.GRBG,f.cfaPattern)
            assertEquals(width to height,f.width to f.height)
            assertArrayEquals(ShortArray(width*height) { (300+17*it).toShort() },f.bayerData)
            assertArrayEquals(FloatArray(4) { black[it].toFloat() },d.baseBlack,0f)
            if(h==null) assertNull(d.horizontal) else assertArrayEquals(FloatArray(width) { h[it]/4f },d.horizontal,0f)
            if(v==null) assertNull(d.vertical) else assertArrayEquals(FloatArray(height) { v[it]/4f },d.vertical,0f)
            val allMax = (0 until height).maxOf { y -> (0 until width).maxOf { x ->
                4*black[phase(x,y)] + (h?.get(x) ?: 0) + (v?.get(y) ?: 0)
            } }
            assertEquals(4095f-allMax/4f,d.whiteSpan,0f)
        }
    }

    @Test fun archivedDngMatchesImportedPlaneWithoutChangingNativeSamples() {
        for (bytes in listOf(fixture(), fixture(IntArray(width), IntArray(height)), fixture(horizontal,vertical))) {
            val imported = decode(bytes)
            val archived = checkNotNull(DngDecoder.parseHighBitDepthDng(bytes,0,"roll/frame.dng"))
            val expected = checkNotNull(imported.dngBlackDeltas)
            val actual = checkNotNull(archived.dngBlackDeltas)
            assertEquals(expected.whiteSpan,actual.whiteSpan,0f)
            assertArrayEquals(expected.baseBlack,actual.baseBlack,0f)
            assertArrayEquals(imported.bayerData,archived.bayerData)
            assertEquals("roll/frame.dng",archived.savedDngPath)
        }
        for (bytes in listOf(fixture(uniform=true),fixture(omitWhite=true),fixture(omitRepeat=true))) {
            assertNull(checkNotNull(DngDecoder.parseHighBitDepthDng(bytes,0,"roll/frame.dng")).dngBlackDeltas)
        }
    }

    @Test fun maximumBlackUsesThePhasesThatActuallyOccurAndKeepsSubDnHeadroom() {
        val f=decode(fixture(horizontal,vertical,white=325))
        val d=checkNotNull(f.dngBlackDeltas)
        assertEquals(0.25f,d.whiteSpan,0f) // 325 − max_actual(324.75), not 1 and not zero.
        val x=3; val y=2 // Both peaks exist in the phase whose base is 301 DN.
        val b=d.baseBlack[phase(x,y)]
        fun corrected(code: Int) = (((code-b)-d.horizontal!![x])-d.vertical!![y])/d.whiteSpan
        assertEquals(1f,corrected(325),0f)
        assertEquals(0f,corrected(324).coerceIn(0f,1f),0f)
        assertEquals(1f,corrected(326).coerceIn(0f,1f),0f)
        val four=doubleArrayOf(3.0,1000.0,9.0,3000.0)
        assertEquals(7.5,DngBlackDeltas.maximumBlack(1,1,four,doubleArrayOf(2.5),doubleArrayOf(2.0)),0.0)
        assertEquals(11.5,DngBlackDeltas.maximumBlack(1,2,four,doubleArrayOf(2.5),null),0.0)
    }

    @Test fun benignLegacyFallbacksNeverOptInOrChangeLegacySamples() {
        val uniform=decode(fixture(uniform=true))
        val uniformZero=decode(fixture(IntArray(width),IntArray(height),uniform=true))
        assertNull(uniform.dngBlackDeltas)
        assertNull(uniformZero.dngBlackDeltas)
        assertArrayEquals(uniform.bayerData,uniformZero.bayerData)
        assertArrayEquals(uniform.blackLevel,uniformZero.blackLevel,0f)

        val bare=decode(fixture())
        val mismatch=decode(fixture(horizontal,IntArray(height-1)))
        val exhausted=decode(fixture(horizontal,vertical,white=324))
        val noWhite=decode(fixture(omitWhite=true))
        val noRepeat=decode(fixture(omitRepeat=true))
        val noPositiveSpan=decode(fixture(white=301))
        val camera=checkNotNull(DngDecoder.parseHighBitDepthDng(fixture(),0,null,fromFilesForSfr=false))
        val saved=checkNotNull(DngDecoder.parseHighBitDepthDng(fixture(),0,"test.dng",fromFilesForSfr=true))
        for(f in listOf(mismatch,exhausted,noWhite,noRepeat,noPositiveSpan,camera,saved)) {
            assertNull(f.dngBlackDeltas)
            assertArrayEquals(bare.bayerData,f.bayerData)
            assertArrayEquals(bare.blackLevel,f.blackLevel,0f)
        }
        val scalar=checkNotNull(decode(fixture(horizontal,vertical,scalar=true)).dngBlackDeltas)
        assertArrayEquals(FloatArray(4) { 96f },scalar.baseBlack,0f)
        assertNull(scalar.phaseBlackRemainder)
    }

    @Test fun missingAndExplicitZeroAxesHaveSameSamplerFreeNormalizationAtActivePhase() {
        val variants=listOf(
            fixture(),fixture(IntArray(width)),fixture(vAxis=IntArray(height)),
            fixture(IntArray(width),IntArray(height),order=ByteOrder.BIG_ENDIAN,orientation=6),
            fixture(shortArea=true,order=ByteOrder.BIG_ENDIAN)
        )
        for (bytes in variants) {
            val f=decode(bytes)
            val black=checkNotNull(f.dngBlackDeltas)
            assertFalse(black.hasAxes)
            assertEquals(CfaPattern.GRBG,f.cfaPattern)
            assertEquals(width to height,f.width to f.height)
            assertArrayEquals(ShortArray(width*height) { (300+17*it).toShort() },f.bayerData)
            assertArrayEquals(FloatArray(4) { this.black[it].toFloat() },black.baseBlack,0f)
            assertArrayEquals(FloatArray(4),black.phaseBlackRemainder,0f)
            assertEquals(3794f,black.whiteSpan,0f)
            assertTrue(f.rawCodeLevels is RawCodeLevels.Unavailable)
        }
        assertEquals(90,decode(variants[3]).rotationDegrees)
        val whole=decode(fixture(wholeArea=true))
        val omitted=decode(fixture(omitArea=true))
        assertArrayEquals(whole.bayerData,omitted.bayerData)
        assertEquals(15 to 11,whole.width to whole.height)
        assertEquals(3794f,checkNotNull(whole.dngBlackDeltas).whiteSpan,0f)
        assertEquals(3794f,checkNotNull(omitted.dngBlackDeltas).whiteSpan,0f)
    }

    @Test fun fractionalBlackAndVerySmallWhiteSpansStayNumericallyDistinct() {
        val f=decode(fixture(white=301,baseFractions=intArrayOf(771,2406,1379,1691)))
        val d=checkNotNull(f.dngBlackDeltas)
        assertArrayEquals(floatArrayOf(.375f,-.25f,.375f,.375f),d.phaseBlackRemainder,0f)
        assertEquals(.25f,d.whiteSpan,0f)
        fun normalize(code: Int, phase: Int, m: DngBlackDeltas): Float =
            (((code-m.phaseBlackAnchor(phase))-m.phaseBlackRemainder!![phase])/m.whiteSpan).coerceIn(0f,1f)
        assertEquals(1f,normalize(301,1,d),0f)
        assertEquals(0f,normalize(300,1,d),0f)

        // 65535 - 1/10000 would be exactly 65535 when converted as one FP32 DN.
        // Another phase has B = 62000 - 1/20000, i.e. half that signal at integer code 62000.
        val q=decode(fixture(white=65535,baseDenominator=20000,
            baseFractions=intArrayOf(1240000000-1,1310700000-2,250*20000,300*20000)))
        val narrow=checkNotNull(q.dngBlackDeltas)
        assertEquals(65535f,narrow.baseBlack[1],0f)
        assertEquals(.0001f,narrow.whiteSpan,1e-10f)
        assertEquals(-.0001f,narrow.phaseBlackRemainder!![1],1e-10f)
        assertEquals(0.5f,normalize(62000,0,narrow),1e-6f)
        assertEquals(1f,normalize(65535,1,narrow),0f)
        assertEquals(0f,normalize(65534,1,narrow),0f)
    }

    @Test fun deltaMetadataKeepsTheStrictRawDiagnosticsUnavailableEvenOnAnEvenCrop() {
        val f=decode(fixture(horizontal,vertical,top=2,left=4))
        assertNotNull(f.dngBlackDeltas)
        assertEquals(RawCodeLevels.Unavailable(RawCodeLevels.Reason.TRANSFORM),f.rawCodeLevels)
        assertTrue(f.ptcPrimary is PtcPrimary.Denied)
        assertTrue(f.densityPrimary is DensityPrimary.Denied)
    }

    @Test fun ordinaryVariantIsByteIdenticalAndOnlyDeltaVariantSamplesTwoFloatAxes() {
        val orig=FilmShaders.DEMOSAIC_BAYER_FRAG
        val hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(orig.toByteArray()))
        assertEquals("9f55124673fefea0afe90f4da7b58edb62c798b78bb3bd86b3775763d65d6547",hash)
        assertFalse(orig.contains("uDngBlackDeltas"))
        val delta=FilmShaders.DEMOSAIC_DNG_BLACK_FRAG
        assertTrue(delta.contains("uniform highp sampler2D uDngBlackDeltas"))
        assertTrue(delta.contains("texelFetch(uDngBlackDeltas, ivec2(c.x, 0), 0).r"))
        assertTrue(delta.contains("texelFetch(uDngBlackDeltas, ivec2(c.y, 1), 0).r"))
        assertTrue(delta.contains("clamp(signal / uDngWhiteSpan, 0.0, 1.0)"))
        assertEquals("9cd4ee23323b9c00964cfe845c5a0c8b905aa667cedc143bca4e052ab7a2116b",
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(delta.toByteArray())))
        val span=FilmShaders.DEMOSAIC_DNG_PHASE_SPAN_FRAG
        assertTrue(span.contains("(float(rawVal) - bl) - uDngBlackRemainder[phase]"))
        assertTrue(span.contains("clamp(signal / uDngWhiteSpan, 0.0, 1.0)"))
        assertFalse(span.contains("uDngBlackDeltas"))
    }
}
