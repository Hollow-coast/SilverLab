package com.silverlab.film.raw

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

/** End-to-end read of the production DNG decoder, independent of Camera2/GPU. */
class NoiseAssessmentTest {
    private fun fixture(
        reduction: Pair<Int,Int>? = 0 to 1,
        coefficients: DoubleArray? = doubleArrayOf(.0002,.0000002,.0003,.0000003,.0004,.0000004),
        planeOrder: Int = 0x020100,
        planeType: Int = 1,
        cfaPattern: Int = 0x02010100,
        cfaDimensions: Int = 0x00020002,
        model: String = "Synthetic Bayer fixture"
    ): ByteArray {
        val b=ByteBuffer.allocate(1600).order(ByteOrder.LITTLE_ENDIAN)
        fun field(tag:Int,type:Int,value:Int)=intArrayOf(tag,type,1,value)
        fun long(tag:Int,value:Int)=field(tag,4,value)
        fun short(tag:Int,value:Int)=field(tag,3,value)
        val tags=mutableListOf(long(256,16),long(257,16),short(258,16),short(259,1),short(262,32803),
            intArrayOf(272,2,model.length+1,400),long(273,1024),short(277,1),long(278,16),
            long(279,512),intArrayOf(33421,3,2,cfaDimensions),intArrayOf(33422,1,4,cfaPattern),
            intArrayOf(50706,1,4,1025),intArrayOf(50710,planeType,3,planeOrder),
            short(50714,64),long(50717,4095))
        if (reduction != null) tags+=field(50935,5,600)
        if (coefficients != null) tags+=intArrayOf(51041,12,coefficients.size,640)
        b.put(0,'I'.code.toByte()); b.put(1,'I'.code.toByte()); b.putShort(2,42); b.putInt(4,8)
        b.position(8); b.putShort(tags.size.toShort())
        for((tag,type,count,value) in tags.sortedBy { it[0] }) {
            b.putShort(tag.toShort()); b.putShort(type.toShort()); b.putInt(count); b.putInt(value)
        }
        b.putInt(0)
        b.position(400); b.put(model.toByteArray(Charsets.US_ASCII)); b.put(0)
        reduction?.let { b.putInt(600,it.first); b.putInt(604,it.second) }
        coefficients?.forEachIndexed { i,v -> b.putDouble(640+i*8,v) }
        b.position(1024); repeat(256) { b.putShort((64+it).toShort()) }
        return b.array()
    }

    private fun decode(dng:ByteArray)=checkNotNull(DngDecoder.parseHighBitDepthDng(dng,0,null))

    @Test fun explicitMissingAndMalformedDngNoiseAreDistinct() {
        val cases=listOf(
            fixture() to NoiseAssessment.Status.REPORTED,
            fixture(reduction=1 to 3) to NoiseAssessment.Status.RESIDUAL,
            fixture(reduction=0 to 0) to NoiseAssessment.Status.UNKNOWN_PROCESSING,
            fixture(reduction=null) to NoiseAssessment.Status.UNKNOWN_PROCESSING,
            fixture(coefficients=null) to NoiseAssessment.Status.ABSENT,
            fixture(reduction=1 to 0) to NoiseAssessment.Status.MALFORMED,
            fixture(coefficients=doubleArrayOf(-0.01,0.0)) to NoiseAssessment.Status.MALFORMED
        )
        for ((dng,expected) in cases) {
            val frame=decode(dng)
            assertEquals(NoiseAssessment.Source.DNG,frame.noiseAssessment.source)
            assertEquals(expected,frame.noiseAssessment.status)
        }
    }

    @Test fun ordinaryResidualAndUnknownMetadataDoNotChangeLegacyCoefficients() {
        val known=decode(fixture())
        val residual=decode(fixture(reduction=1 to 3))
        val unknown=decode(fixture(reduction=0 to 0))
        assertNotNull(known.sensorNoise)
        for (c in 0..2) {
            assertEquals(known.sensorNoise!!.variance(c,0.2f),residual.sensorNoise!!.variance(c,0.2f),0f)
            assertEquals(known.sensorNoise!!.variance(c,0.2f),unknown.sensorNoise!!.variance(c,0.2f),0f)
        }
    }

    @Test fun orderedPlanesAndRealBayerAreRequiredWithoutBreakingImageDecode() {
        val reordered=decode(fixture(planeOrder=0x010002,cfaPattern=0x00020201))
        assertEquals(NoiseAssessment.Status.UNSUPPORTED,reordered.noiseAssessment.status)
        assertNull(reordered.sensorNoise)
        val wrongType=decode(fixture(planeType=3))
        assertEquals(NoiseAssessment.Status.MALFORMED,wrongType.noiseAssessment.status)
        val badBayer=decode(fixture(cfaPattern=0x02000101))
        assertEquals(NoiseAssessment.Status.UNSUPPORTED,badBayer.noiseAssessment.status)
        val wrongShape=decode(fixture(cfaDimensions=0x00010004))
        assertEquals(NoiseAssessment.Status.UNSUPPORTED,wrongShape.noiseAssessment.status)
        val batch=decode(fixture(model="SilverLab Burst 6x RAW"))
        assertEquals(NoiseAssessment.Status.UNSUPPORTED,batch.noiseAssessment.status)
    }

    @Test fun camera2CoefficientsAreDescriptiveAndNotStackNoise() {
        val values=floatArrayOf(.0002f,.0000002f,.0003f,.0000003f,.0004f,.0000004f,.0005f,.0000005f)
        assertEquals(NoiseAssessment.Status.REPORTED,NoiseAssessment.fromCamera2(values,CfaPattern.RGGB,false).status)
        assertEquals(NoiseAssessment.Status.UNSUPPORTED,NoiseAssessment.fromCamera2(values,CfaPattern.RGGB,true).status)
        assertEquals(NoiseAssessment.Status.ABSENT,NoiseAssessment.fromCamera2(null,CfaPattern.RGGB,false).status)
        assertEquals(NoiseAssessment.Status.MALFORMED,
            NoiseAssessment.fromCamera2(floatArrayOf(Float.NaN,0f),CfaPattern.RGGB,false).status)
    }
}
