package com.silverlab.film

import android.content.Context
import android.content.ContentUris
import android.provider.MediaStore
import android.util.Log
import com.silverlab.film.engine.*
import com.silverlab.film.raw.DngDecoder
import com.silverlab.film.storage.*
import java.io.File
import java.nio.ByteBuffer

// Requires an explicit "raw" extra and a public fixture copied to the probe sandbox.
fun Context.rawExport(gpu: FilmGpuEngine, vk:Boolean, spectrum:Boolean = false) {
    val tag=if(vk) "VULKAN" else "GLES"
    val t=android.os.SystemClock.elapsedRealtime()
    val frame=DngDecoder.decodeFromFile(File(filesDir,"full.dng"))
    check(frame.bayerData?.size==frame.width*frame.height)
    Log.i("RawExport","$tag Bayer ${frame.width}x${frame.height} rotation=${frame.rotationDegrees}")
    val settings=DevelopmentSettings(grainScale=1f,halationScale=1f,spectral81=spectrum, scanner=if(spectrum) ScannerProfiles.KODAK_ENDURA_PREMIER_LUT else ScannerProfiles.FRONTIER_SP3000)
    Log.i("RawExport","spectrum=$spectrum noise=${frame.sensorNoise?.chroma(frame)?.contentToString()}")
    if (spectrum) {
        check(frame.sensorNoise != null)
        for (stock in FilmStocks.DARKROOM_FAVORITES) {
            val model = checkNotNull(FilmProfileRepository.profileFor(stock)?.physical?.spectrum)
            check((model.dyeTexture == null) == stock.isMonochrome)
            val panel = FilmProfileRepository.profileFor(stock)?.spectralPrint
            if (stock.profileId in listOf("portra400","vision500t")) {
                val scanner = ScannerProfiles.ALL.single { it.id == checkNotNull(panel).scannerId }
                check(PaperLutRepository.renderPairFor(stock,scanner) != null)
                fun hash(enabled:Boolean):Int {
                    val opts = settings.copy(stock=stock, scanner=scanner, spectral81=enabled, grainScale=0f)
                    val b = checkNotNull(gpu.develop(frame,opts,maxDimension=256,monteCarloRays=2,useVulkanUltraLab=false)).bitmap
                    val data = IntArray(b.width*b.height)
                    b.getPixels(data,0,b.width,0,0,b.width,b.height)
                    check(data.any { it != data.first() })
                    return data.contentHashCode()
                }
                val prev=hash(false)
                val now=hash(true)
                check(prev!=now)
                Log.i("RawExport","print=${scanner.id} old=$prev new=$now")
            }
            val test = settings.copy(stock=stock,viewAsNegative=true,grainScale=0f)
            val preview = checkNotNull(gpu.develop(frame,test,maxDimension=256,monteCarloRays=2,useVulkanUltraLab=false)).bitmap
            val pixels = IntArray(preview.width*preview.height)
            preview.getPixels(pixels,0,preview.width,0,0,preview.width,preview.height)
            check(pixels.any { it != pixels[0] })
            Log.i("RawExport","negative=${stock.profileId} hash=${pixels.contentHashCode()}")
        }
    }
    val start=android.os.SystemClock.elapsedRealtime()
    val bitmap=checkNotNull(gpu.develop(frame,settings,maxDimension=DeviceTier.detect(this).saveDimension(frame.width,frame.height),
        monteCarloRays=16,useVulkanUltraLab=vk)).bitmap
    val rendered=android.os.SystemClock.elapsedRealtime()
    Log.i("RawExport","actual=${gpu.lastGrainBackend} ${bitmap.width}x${bitmap.height} decode=${start-t} render=${rendered-start}")
    check(gpu.lastGrainBackend.name==tag)
    check(bitmap.width*bitmap.height==frame.width*frame.height)
    gpu.releaseFrameCache()
    val name=GalleryExporter.saveToGallery(this,bitmap,settings.stock.id,false)
    val exported=android.os.SystemClock.elapsedRealtime()
    val collection=MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    val uri=contentResolver.query(collection,arrayOf("_id"),"_display_name=?",arrayOf(name),null)!!.use {
        check(it.count==1 && it.moveToFirst())
        ContentUris.withAppendedId(collection,it.getLong(0))
    }
    try {
        val jpeg=File(filesDir,"$tag.jpg")
        contentResolver.openInputStream(uri)!!.use { src -> jpeg.outputStream().use { src.copyTo(it) } }
        Log.i("RawExport","$tag JPEG bytes=${jpeg.length()} save=${exported-rendered} ms")
    } finally {
        check(contentResolver.delete(uri,null,null)==1)
    }
    File(filesDir,"$tag.rgb").outputStream().buffered().use { out ->
        val row=IntArray(bitmap.width)
        val bytes=ByteBuffer.allocate(row.size*4)
        repeat(bitmap.height) { y ->
            bitmap.getPixels(row,0,row.size,0,y,row.size,1)
            bytes.asIntBuffer().put(row)
            out.write(bytes.array())
        }
    }
    bitmap.recycle()
    Log.i("RawExport","$tag DONE")
}

// Isolated QA only. No MediaStore writes, all files stay in the probe sandbox.
fun Context.checkMasters(gpu: FilmGpuEngine, vk: Boolean) {
    val tag = if (vk) "VULKAN" else "GLES"
    val frame = DngDecoder.decodeFromFile(File(filesDir,"full.dng"))
    val limit = maxOf(frame.width, frame.height)
    val print = DevelopmentSettings(spectral81=true, scanner=ScannerProfiles.KODAK_ENDURA_PREMIER_LUT)
    for (format in listOf(ExportFormat.PNG16, ExportFormat.TIFF16)) {
        val sink = HiBitExportSink(format, File.createTempFile("master", ".tmp", cacheDir)) { w,h ->
            ExifInfo(java.util.Date(0), "SilverLab QA", tag, frame.iso, frame.exposureTimeNs,
                frame.apertureFNumber, frame.focalLengthMm, w, h)
        }
        try {
            gpu.develop(frame, print, maxDimension=limit, monteCarloRays=16, useVulkanUltraLab=vk,
                output16Bit=true, on16BitStrip=sink)
            check(sink.complete && sink.width==frame.width && sink.height==frame.height)
            check(gpu.lastGrainBackend.name==tag)
            File(filesDir,"$tag.${format.ext}").outputStream().use { sink.finishTo(it) }
            Log.i("RawExport","$tag $format ${sink.width}x${sink.height}")
        } finally { sink.abort() }
    }
    for (stock in listOf(FilmStocks.KODAK_TMAX_100, FilmStocks.FUJI_VELVIA_50)) {
        val cfg = DevelopmentSettings(stock=stock, grainMode=GrainMode.RMS_48, conservativeOptics=true)
        check(cfg.rms48Available)
        val b = checkNotNull(gpu.develop(frame,cfg,maxDimension=1024,monteCarloRays=16,useVulkanUltraLab=vk)).bitmap
        check(gpu.lastGrainBackend.name==tag)
        File(filesDir,"$tag-${stock.profileId}.png").outputStream().use {
            check(b.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it))
        }
        Log.i("RawExport","$tag RMS48 ${stock.id} ${b.width}x${b.height}")
        b.recycle()
    }
    gpu.releaseFrameCache()
    val neg = gpu.renderD76Archive(frame,DevelopmentSettings(stock=FilmStocks.KODAK_TMAX_100,d76Minutes=7.5f),limit){false}
    val file = File(filesDir,"$tag.slneg")
    file.outputStream().use { neg.write(it) }
    val read = file.inputStream().use { NegativeArchive.read(it) }
    check(read.meta==neg.meta)
    Log.i("RawExport","$tag D76 ${read.meta} DONE")
}

fun Context.soak(gpu: FilmGpuEngine) {
    val frame = DngDecoder.decodeFromFile(File(filesDir,"full.dng"))
    val settings = DevelopmentSettings(spectral81=true,scanner=ScannerProfiles.KODAK_ENDURA_PREMIER_LUT)
    val hashes = mutableMapOf<String,Int>()
    repeat(16) { i ->
        val vk = i%2==0
        val backend = if (vk) "VULKAN" else "GLES"
        val start = android.os.SystemClock.elapsedRealtime()
        val bmp = checkNotNull(gpu.develop(frame,settings,maxDimension=maxOf(frame.width,frame.height),
            monteCarloRays=16,useVulkanUltraLab=vk)).bitmap
        val render = android.os.SystemClock.elapsedRealtime()-start
        check(gpu.lastGrainBackend.name==backend && bmp.width==frame.width && bmp.height==frame.height)
        val tmp = File(cacheDir,"soak.jpg")
        try {
            tmp.outputStream().use { check(bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG,96,it)) }
            val hash = tmp.readBytes().contentHashCode()
            check(hashes.getOrPut(backend){hash}==hash)
            Log.i("SoakQA","frame=$i backend=$backend render=$render total=${android.os.SystemClock.elapsedRealtime()-start} pss=${android.os.Debug.getPss()} hash=$hash")
        } finally { bmp.recycle(); tmp.delete() }
        if (i%4==3) gpu.releaseFrameCache()
    }
    Log.i("SoakQA","DONE")
}
