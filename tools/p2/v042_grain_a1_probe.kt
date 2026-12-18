package com.silverlab.film

import android.os.Bundle
import android.util.Half
import android.util.Log
import androidx.activity.ComponentActivity
import com.silverlab.film.engine.*
import com.silverlab.film.raw.Rms48Phases
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.floor

class Probe:ComponentActivity() {
    private data class Scene(val stock:FilmStock,val mode:GrainMode,val condition:String,
                             val setting:Float,val push:Float=0f,val seed:Int=-1,val roi:Int=0)
    override fun onCreate(state:Bundle?) {
        super.onCreate(state)
        check(packageName=="com.silverlab.film.test042")
        check(intent.getBooleanExtra("grain-a",false))
        Thread {
            try {
                FilmProfileRepository.init(applicationContext)
                check(VulkanComputeBridge.probe()) {"native Vulkan unavailable"}
                val dest=File(filesDir,"A1")
                check(dest.mkdir()) {"use fresh output directory"}
                runScenes(dest)
                Log.i("GrainA","A1_DENSITY_FIELD_DONE")
            } catch (e:Throwable) { Log.e("GrainA","A1 FAILED",e) }
            runOnUiThread {finish()}
        }.start()
    }

    private fun runScenes(folder:File) {
        val full=Rms48Geometry(3600,2400)
        val widthUm=384f
        val coords=listOf(1900f to 2700f,8000f to 10000f,16000f to 12500f,27000f to 17000f)
        val scenes=mutableListOf<Scene>()
        for (stock in FilmStocks.DARKROOM_FAVORITES) for (ev in listOf(-2f,0f,2f)) {
            scenes+=Scene(stock,GrainMode.PHYSICAL,"slope-logH",ev)
        }
        for (stock in listOf(FilmStocks.FUJI_VELVIA_50,FilmStocks.KODAK_TMAX_100)) {
            for (roi in coords.indices) for (seed in listOf(-1,17,29)) {
                if(stock.isReversal) scenes+=Scene(stock,GrainMode.RMS_48,"absolute-1",1f,seed=seed,roi=roi)
                scenes+=Scene(stock,GrainMode.RMS_48,"net-1",1f,seed=seed,roi=roi)
            }
        }
        scenes+=Scene(FilmStocks.KODAK_VISION3_500T,GrainMode.SCAN_16,"slope-logH",0f)
        scenes+=Scene(FilmStocks.ILFORD_HP5_400,GrainMode.PHYSICAL,"scanner-pushed",0f,push=2f)
        scenes+=Scene(FilmStocks.KODAK_PORTRA_400,GrainMode.PHYSICAL,"zero",0f)
        val header="case,stock,profile,mode,condition,setting,push,seed,roi,pitch,side,rays,grid0,grid1,grid2,grid3,model0,model1,model2,model3,loR,loG,loB,hiR,hiG,hiB,reversal,mono,phase,seedSHA,evidence"
        val rows=mutableListOf(header)
        for ((id,s) in scenes.withIndex()) {
            val p=requireNotNull(FilmProfileRepository.profileFor(s.stock)) {s.stock.id}
            p.physical?.spectrum?.dyeTexture?.let { values ->
                val file=File(folder,"dye-"+p.id+".f32")
                if(!file.exists()) {
                    val bytes=ByteBuffer.allocate(values.size*4).order(ByteOrder.LITTLE_ENDIAN)
                    for(value in values) bytes.putFloat(value)
                    file.writeBytes(bytes.array())
                }
            }
            val lo=FloatArray(3){p.curveForChannel(it).densityMin}
            val hi=FloatArray(3){p.curveForChannel(it).densityMax}
            val phaseDigest=if(s.seed<0) null else MessageDigest.getInstance("SHA-256")
                .digest(("SL-V042-A1-virtual-phase/2026-12-18/"+s.seed).toByteArray(Charsets.US_ASCII))
            val seedHex=phaseDigest?.joinToString(""){"%02x".format(it)} ?: "-"
            val phase=phaseDigest?.let{Rms48Phases.fromDigest(it)}
            val cfg=DevelopmentSettings(stock=s.stock,grainScale=if(s.condition=="zero") 0f else 1f,
                                         grainMode=s.mode,chemicalPushStops=s.push,filmFormat=FilmFormat.FULL_35)
            check(cfg.effectiveGrainMode==s.mode)
            val (ox,oy)=coords[s.roi]
            val crop=floatArrayOf(ox/36000f,oy/24000f,widthUm/36000f,widthUm/24000f)
            for (pitch in listOf(3,6)) {
                val n=widthUm.toInt()/pitch
                val field=GrainField.build(cfg,3600,2400,crop,n,n,p,false,full,phase)
                val label="scene-%03d-%d".format(id,pitch)
                val input=ByteBuffer.allocateDirect(n*n*8).order(ByteOrder.LITTLE_ENDIAN)
                val output=ByteBuffer.allocateDirect(n*n*8).order(ByteOrder.LITTLE_ENDIAN)
                val baseline=ByteBuffer.allocate(n*n*4*4).order(ByteOrder.LITTLE_ENDIAN)
                for(y in 0 until n) for(x in 0 until n) {
                    val logH=0.3010299957f*s.setting+(((x+.5f)*pitch)/widthUm-.5f)*.16f
                    val fromExposure=s.condition in listOf("slope-logH","scanner-pushed","zero")
                    baseline.putFloat(if(fromExposure) logH else Float.NaN)
                    for(c in 0..2) {
                        val rawD=when(s.condition) {
                            "absolute-1" -> s.setting
                            "net-1" -> lo[c]+s.setting
                            else -> p.curveForChannel(c).densityAt(logH)
                        }
                        val q=((rawD-lo[c])/(hi[c]-lo[c])).coerceIn(0f,1f)
                        val norm=if(s.stock.isReversal) 1f-q else q
                        baseline.putFloat(norm)
                        input.putShort(Half.toHalf(floor(norm*2048f+.5f)/2048f))
                    }
                    input.putShort(Half.toHalf(1f))
                }
                input.rewind()
                check(VulkanComputeBridge.runUltraGrainDirField(input,output,n,n,field,16,0)) {label}
                output.rewind()
                val raw=ByteArray(output.capacity());output.get(raw)
                File(folder,label+".half").writeBytes(raw)
                File(folder,label+".base").writeBytes(baseline.array())
                val evidence=p.physical?.records?.keys?.sorted()?.joinToString("+") ?: "-"
                rows+=listOf(label,s.stock.id,p.id,s.mode,s.condition,s.setting,s.push,s.seed,s.roi,pitch,n,16).joinToString(",")+","+
                      (field.grid+field.model+lo+hi).joinToString(",")+","+
                      listOf(s.stock.isReversal,s.stock.isMonochrome,field.phaseVersion,seedHex,evidence).joinToString(",")
                Log.i("GrainA",listOf(label,s.stock.id,s.mode,s.condition,pitch,field.phaseVersion).joinToString(" "))
            }
        }
        File(folder,"manifest.csv").writeText(rows.joinToString("\n")+"\n")
    }
}
