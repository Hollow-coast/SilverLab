package com.silverlab.film.engine

import org.junit.Assert.*
import org.junit.Test
import com.silverlab.film.raw.CfaPattern
import com.silverlab.film.raw.SensorNoise
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.*

class PhysicalFoundationTest {
    private val dir = listOf(File("src/main/assets"), File("app/src/main/assets")).first { it.isDirectory }
    private fun bytes(key:String) = File(dir,"filmprofiles/v2/$key.slfp2").readBytes()
    private fun decode(key:String) = FilmProfileCodec.decode(key,bytes(key))
    private val targets=setOf("portra400","ektar100","vision500t","velvia50","hp5plus400","tmax100")

    @Test fun printLayersHaveGreyTimingAndMonotoneTransmission() {
        PaperLutRepository.initFromDirectory(File(dir,"paperluts"))
        val csv = StringBuilder("profile,ev,logR,logG,logB,linearR,linearG,linearB\n")
        for (stock in FilmStocks.DARKROOM_FAVORITES) {
            val p = decode(stock.profileId!!)
            val model = p.spectralPrint
            if (p.id !in listOf("portra400","vision500t")) {
                assertNull(model)
                continue
            }
            val scanner = ScannerProfiles.ALL.single { it.id == model!!.scannerId }
            val pair = PaperLutRepository.renderPairFor(stock,scanner)!!
            val cal = pair.computeEnlargerCalibration(p)
            val prev = FloatArray(3) { Float.POSITIVE_INFINITY }
            for (ev in -4..4) {
                val x = ev*log10(2f)
                val d = FloatArray(3) { p.curveForChannel(it).normalizedDensityAt(x) }
                val net = FloatArray(3) { d[it]*cal.densityScale[it] }
                val offset = model!!.logExposure(net)
                val rgb = Sensitometry.stage2ToLinear(d,stock,scanner,profile=p,paperLut=pair,spectral81=true)
                csv.appendLine("${p.id},$ev,${offset.joinToString(",")},${rgb.joinToString(",")}")
                for (i in 0..2) {
                    assertTrue(offset[i] <= prev[i]+1e-5f)
                    prev[i] = offset[i]
                    assertTrue(rgb[i] in 0f..1f)
                    if (ev==0) assertEquals(0f,offset[i],1e-5f)
                }
                if (ev==0) assertArrayEquals(Sensitometry.stage2ToLinear(d,stock,scanner,profile=p,paperLut=pair),rgb,1e-4f)
            }
        }
        val out = File("build/reports/foundation").apply { mkdirs() }
        File(out,"print.csv").writeText(csv.toString())
    }

    @Test fun portraCorrectionIsBoundedAndNeutralPreserving() {
        val m = decode("portra400").physical!!.spectrum!!
        for (i in 0..2) {
            assertEquals(1f,(0..2).map { m.exposure[3*i+it] }.sum(),1e-5f)
            for (c in 0..2) assertEquals(m.projection[3*i+c],m.exposure[3*i+c],if(i==1) 1e-6f else .060001f)
        }
        assertFalse(m.exposure.contentEquals(m.projection))
    }

    @Test fun projectedExposureMatchesDirectIntegration() {
        val csv = StringBuilder("profile,layer,R,G,B\n")
        for (id in targets) {
            val profile = decode(id)
            val tables = profile.physical!!.tables
            val model = SpectralModel.from(tables)!!
            val s = tables.getValue("SENS")
            val b = tables.getValue("BASI")
            val l = tables.getValue("ILLU")
            val rgb = doubleArrayOf(1.7, .18, .035)
            for (layer in 0..2) {
                val row = model.projection.slice(3*layer..3*layer+2)
                csv.appendLine("$id,$layer,${row.joinToString(",")}")
                assertEquals(1f, row.sum(), 1e-6f)
                val response = (0..80).map { s[it,layer+1].toDouble()*l[it,1] }
                val integral = (0..80).sumOf { i ->
                    response[i]*(0..2).sumOf { c -> b[i,c+1]*rgb[c] }
                } / response.sum()
                assertEquals(integral,(0..2).sumOf { row[it]*rgb[it] },1e-5)
            }
            assertEquals(profile.isMonochrome,model.dyeTexture == null)
            model.dyeTexture?.let { tex ->
                assertEquals(1.0,(0..80).sumOf { tex[4*(81+it)+1].toDouble() },1e-6)
                for (i in 0..80) {
                    assertEquals(tables["BASE"]?.get(i,1) ?: 0f,tex[4*i+3],0f)
                    for (c in 0..2) assertEquals(tables.getValue("DYES")[i,c+1],tex[4*i+c],0f)
                }
            }
        }
        val out = File("build/reports/foundation").apply { mkdirs() }
        File(out,"exposure81.csv").writeText(csv.toString())
        File(out,"spectrum.frag").writeText(FilmShaders.SILVER_EMULSION_FRAG)
        File(out,"denoise.frag").writeText(FilmShaders.CHROMA_DENOISE_FRAG)
    }

    @Test fun sensorNoiseMapsCfaSitesAndRejectsBadMetadata() {
        val v = floatArrayOf(.01f,.001f,.02f,.002f,.04f,.004f,.08f,.008f)
        val noise = SensorNoise.parse(v,CfaPattern.BGGR)!!
        assertEquals(.088f,noise.variance(0,1f),1e-6f)
        assertEquals(.018f,noise.variance(1,.5f),1e-6f)
        assertEquals(.001f,noise.variance(2,0f),1e-6f)
        assertNull(SensorNoise.parse(v))
        assertNull(SensorNoise.parse(null))
        assertNull(SensorNoise.parse(floatArrayOf(Float.NaN,0f)))
        assertNull(SensorNoise.parse(floatArrayOf(.01f,-.1f)))
        val dng = SensorNoise.parse(floatArrayOf(.01f,.001f,.02f,.002f,.04f,.004f))!!
        assertEquals(.024f,dng.variance(2,.5f),1e-6f)
    }

    @Test fun v2PreservesAllLegacyLutsAndMatchesSourceCatalog() {
        val ids=FilmProfileRepository.KNOWN_IDS
        assertEquals(21,ids.size)
        assertEquals(ids.toSet(),File(dir,"filmprofiles/v2").listFiles()!!.filter { it.extension=="slfp2" }.map { it.nameWithoutExtension }.toSet())
        for(id in ids) {
            val p=FilmProfileRepository.loadBest(id){ File(dir,it).readBytes() }!!
            val v1=FilmProfileCodec.decode(id,File(dir,"filmprofiles/$id.slfp").readBytes())
            val extra=p.physical!!
            assertEquals(id,p.id)
            assertEquals(extra.records.keys,extra.tables.keys+"CORE")
            assertEquals(id in targets,"HREF" in extra.tables)
            assertArrayEquals(ProfileCurveLut.build(v1),ProfileCurveLut.build(p),0f)
            assertEquals(v1.isReversal,p.isReversal)
            assertEquals(v1.isMonochrome,p.isMonochrome)
            val stock=FilmStocks.ALL.single { it.profileId==id }
            if("SCAN" in extra.tables) {
                val s=DevelopmentSettings(stock=stock,inspectD65=true,viewAsNegative=true)
                assertArrayEquals(ScanCalibration.matrix(s,v1)!!,ScanCalibration.matrix(s,p)!!,1e-6f)
            }
            extra.tables["RMS4"]?.let { assertEquals(stock.rmsGranularity.toFloat(),it[0,0],0f) }
        }
        assertEquals(22,decode("hp5plus400").physical!!.tables.getValue("ACF1").rows)
        assertEquals(11,decode("vision500t").physical!!.tables.getValue("NPSR").rows)
    }

    @Test fun corruptionIsRejectedEvenWithValidDigestAndFallsBack() {
        val good=bytes("portra400")
        fun reject(b:ByteArray) {
            assertTrue(runCatching{FilmProfileCodec.decode("portra400",b)}.isFailure)
        }
        fun edit(f:(ByteBuffer)->Unit):ByteArray {
            val b=good.clone()
            f(ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN))
            MessageDigest.getInstance("SHA-256").digest(b.copyOf(b.size-32)).copyInto(b,b.size-32)
            return b
        }
        reject(good.copyOf(30))
        reject(good+0.toByte())
        reject(good.clone().also { it[90]=0; it[91]=0 })
        reject(edit { it.putInt(20,Int.MAX_VALUE) })
        reject(edit { it.putInt(8,100) })
        reject(edit { it.putInt(24+it.getInt(20),it.getInt(16)) })
        reject(edit { it.putInt(24+it.getInt(20)+8+4,2) })
        val offset=String(good,Charsets.ISO_8859_1).indexOf("HREF")
        assertTrue(offset>0)
        reject(edit { it.putFloat(offset+16,Float.NaN) })
        reject(edit { it.putInt(offset+8,Int.MAX_VALUE) })
        assertTrue(runCatching{FilmProfileCodec.decode("ektar100",good)}.isFailure)
        val fallback=FilmProfileRepository.loadBest("ektar100"){ if(it.endsWith("slfp2")) good else File(dir,it).readBytes() }
        assertEquals("ektar100",fallback?.id)
        assertNull(fallback?.physical)
        assertNull(FilmProfileRepository.loadBest("ektar100"){good})
    }

    @Test fun referenceDensitiesAndTransferFunctions() {
        val out=File("build/reports/foundation").apply { mkdirs() }
        val csv=StringBuilder("profile,channel,alignment,EV,reference_D,model_D,residual_D\n")
        val mtf=StringBuilder("profile,channel,MTF50_cycles_per_mm,status\n")
        for (id in targets.sorted()) {
            val p=decode(id)
            val src=p.physical!!
            val ref=src.tables.getValue("HREF")
            val meta=src.records.getValue("HREF")
            val align=meta.conditions.substringBefore(" ")
            assertEquals(Evidence.MANUFACTURER,meta.kind)
            assertTrue(align=="grey" || align=="D1")
            val channels=meta.units.substringAfter('_')
            assertEquals(channels.length+1,ref.columns)
            for ((i,ch) in channels.withIndex()) {
                val c=p.curveForChannel(if(ch=='Y') 0 else "RGB".indexOf(ch))
                val sum=c.densityMin+c.densityMax
                val x0=if(align=="grey") 0f else c.logExposureForDensity(if(p.isReversal) sum-1f else 1f)
                for(r in 0 until ref.rows) {
                    val ev=ref[r,0]
                    val expected=ref[r,i+1]
                    val raw=c.densityAt(x0+ev*log10(2f))
                    val actual=if(p.isReversal) sum-raw else raw
                    assertTrue(actual.isFinite())
                    if(r>0) assertTrue((expected-ref[r-1,i+1])*(if(p.isReversal) -1 else 1)>0)
                    csv.append("$id,$ch,$align,$ev,$expected,$actual,${actual-expected}\n")
                }
            }
            val transfer=src.tables["MTFR"]
            if(transfer==null) {
                mtf.append("$id,,,missing\n")
                continue
            }
            for ((i,ch) in src.records.getValue("MTFR").units.substringAfter('_').withIndex()) {
                val j=i+1
                val r=(1 until transfer.rows).firstOrNull { transfer[it-1,j]>=50 && transfer[it,j]<=50 }
                if (r==null) mtf.append("$id,$ch,,outside_sampled_band\n")
                else {
                    val t=(50f-transfer[r-1,j])/(transfer[r,j]-transfer[r-1,j])
                    val f=transfer[r-1,0]*(transfer[r,0]/transfer[r-1,0]).pow(t)
                    mtf.append("$id,$ch,$f,reference_only\n")
                }
            }
        }
        File(out,"density.csv").writeText(csv.toString())
        File(out,"mtf.csv").writeText(mtf.toString())
    }
}
