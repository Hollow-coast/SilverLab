package com.silverlab.film

import android.os.Bundle
import android.os.Debug
import android.util.Log
import androidx.activity.ComponentActivity
import com.silverlab.film.debug.DebugLogExporter
import com.silverlab.film.engine.*
import com.silverlab.film.raw.DngDecoder
import com.silverlab.film.storage.*
import java.io.File
import java.security.MessageDigest
import java.util.Date

class Probe:ComponentActivity() {
    private val rawSHA="14dc45528376ee8354ccacd658bf7cc94855e0ca2e4dede947e00b0592fb838d"
    private val prof=MODE_PROFILE
    NATIVE_METHODS
    private fun sha(f:File):String {
        val d=MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val w=ByteArray(65536)
            while(true) { val n=input.read(w); if(n<0)break; d.update(w,0,n) }
        }
        return d.digest().joinToString(""){"%02x".format(it)}
    }
    private fun memory():String {
        val lines=File("/proc/self/status").useLines { seq ->
            seq.filter { it.startsWith("VmHWM:") || it.startsWith("VmRSS:") }
                .map { it.substringBefore(':')+"KiB="+it.substringAfter(':').trim().substringBefore(' ') }.toList()
        }
        return lines.joinToString(" ")+" nativeAllocBytes="+Debug.getNativeHeapAllocatedSize()
    }

    override fun onCreate(state:Bundle?) {
        super.onCreate(state)
        check(packageName=="com.silverlab.film.test042")
        val run=requireNotNull(intent.getStringExtra("b1-run"))
        check(Regex("B1-[a-zA-Z0-9]{1,14}").matches(run))
        val filter=requireNotNull(intent.getStringExtra("b1-backend"))
        check(filter in listOf("vk","gles"))
        Thread {
            try {
                val dest=File(filesDir,run)
                check(dest.mkdir()) {"fresh B1 result directory required"}
                val cap=intent.getIntExtra("b1-cap",1024)
                check(cap in listOf(512,1024,2048))
                val raw=File(filesDir,"full.dng")
                val start=System.nanoTime()
                check(sha(raw)==rawSHA) {"requires the pinned public CC0 DNG #4128"}
                val checked=System.nanoTime()
                val frame=DngDecoder.decodeFromFile(raw)
                val decoded=System.nanoTime()
                check(frame.isPureBayer && frame.width==4656 && frame.height==3496 &&
                      frame.bayerData?.size==frame.width*frame.height)
                FilmProfileRepository.init(applicationContext)
                PaperLutRepository.init(applicationContext)
                check(VulkanComputeBridge.probe())
                val s=DevelopmentSettings(stock=FilmStocks.KODAK_PORTRA_400,
                    scanner=ScannerProfiles.KODAK_ENDURA_PREMIER_LUT,spectral81=true,grainScale=1f,halationScale=1f)
                check(PaperLutRepository.renderPairFor(s.stock,s.scanner)!=null)
                val tier=DeviceTier.detect(this)
                val allowed=tier.saveDimension(frame.width,frame.height)
                check(cap<=allowed)
                Log.i("B1Probe","begin run=$run prof=$prof vk=$filter requested=$cap tier=$tier cap=$allowed "+
                      "rawBytes="+raw.length()+" verifyNs="+(checked-start)+" decodeNs="+(decoded-checked)+
                      " bayerBytes="+(frame.width.toLong()*frame.height*2)+" vkDevice="+VulkanComputeBridge.summary)
                val gpu=FilmGpuEngine()
                try {
                    val loops=if(prof && cap<=1024) 7 else 1
                    var reference:String?=null
                    for(i in 0 until loops) {
                        val tag="$run-$i"
                        val renderOut=File(dest,"frame.png")
                        val sink=HiBitExportSink(ExportFormat.PNG16,File(dest,"png-work.tmp")) { w,h ->
                            ExifInfo(Date(0),"SilverLab B1 QA",filter,frame.iso,frame.exposureTimeNs,
                                frame.apertureFNumber,frame.focalLengthMm,w,h)
                        }
                        BEGIN_TIMING
                        val t0=System.nanoTime()
                        val res=requireNotNull(gpu.develop(frame,s,maxDimension=cap,monteCarloRays=16,
                            useVulkanUltraLab=filter=="vk",output16Bit=true,on16BitStrip=sink))
                        val t1=System.nanoTime()
                        check(sink.complete && sink.width*3/4<=sink.height && maxOf(sink.width,sink.height)==cap &&
                              gpu.lastGrainBackend.name==(if(filter=="vk") "VULKAN" else "GLES"))
                        renderOut.outputStream().use { sink.finishTo(it) }
                        val t2=System.nanoTime()
                        res.bitmap.recycle()
                        END_TIMING
                        val digest=sha(renderOut)
                        if (reference!=null) check(reference==digest) {"same-backend export changed in loop"}
                        reference=digest
                        Log.i("B1Probe","sample run=$run tag=$tag pass="+
                              (if(loops>1 && i<2) "warm" else "record")+" backend="+gpu.lastGrainBackend+
                              " w="+sink.width+" h="+sink.height+" developNs="+(t1-t0)+
                              " pngFinishNs="+(t2-t1)+" pipelineNs="+(t2-t0)+" bytes="+renderOut.length()+
                              " sha=$digest "+memory())
                    }
                    Log.i("B1Probe","renderer run=$run gl="+DebugLogExporter.gpuRendererInfo)
                } finally { gpu.release() }
                Log.i("B1Probe","B1_DONE run=$run")
            } catch(t:Throwable) { Log.e("B1Probe","B1_FAILED run=$run",t) }
            runOnUiThread {finish()}
        }.start()
    }
}
