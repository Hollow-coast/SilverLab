package com.silverlab.film
import com.silverlab.film.engine.*
import com.silverlab.film.raw.RawFrame
import kotlin.math.*
import android.util.Log
import android.graphics.Color
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import com.silverlab.film.storage.*
import java.io.File

class Probe: androidx.activity.ComponentActivity() {
 override fun onCreate(state:android.os.Bundle?) {
  super.onCreate(state)
  Thread {
   try {
    FilmProfileRepository.init(applicationContext)
    PaperLutRepository.init(applicationContext)
    if (intent.getBooleanExtra("lab",false)) {
        verifyLab()
        return@Thread
    }
    val gpu=FilmGpuEngine()
    if(intent.getBooleanExtra("soak",false)) {
        try { soak(gpu) } finally { gpu.release() }
        runOnUiThread { finish() }
        return@Thread
    }
    if(intent.hasExtra("masters")) {
        try { checkMasters(gpu,intent.getBooleanExtra("masters",false)) } finally { gpu.release() }
        runOnUiThread { finish() }
        return@Thread
    }
    if(intent.hasExtra("raw")) {
        try { rawExport(gpu,intent.getBooleanExtra("raw",false),intent.getBooleanExtra("spectrum",false)) } finally { gpu.release() }
        runOnUiThread { finish() }
        return@Thread
    }
    var frame=RawFrame(128,128,linearRgb16Data=ShortArray(128*128*3){5243},whiteLevel=65535f,blackLevel=FloatArray(4),wbGains=FloatArray(3){1f},colorMatrix=floatArrayOf(1f,0f,0f,0f,1f,0f,0f,0f,1f))
    val base=DevelopmentSettings(grainScale=0f,halationScale=0f,printContrast=1f,chromaDenoise=0f,vintageLensEnabled=false)
    fun run(s:DevelopmentSettings,vk:Boolean=false):Int {
     val bmp=checkNotNull(gpu.develop(frame,s,monteCarloRays=2,useVulkanUltraLab=vk)).bitmap
     val px=bmp.getPixel(64,64)
     bmp.recycle()
     return px
    }
    val lut=base.copy(scanner=ScannerProfiles.KODAK_ENDURA_PREMIER_LUT)
    check(PaperLutRepository.renderPairFor(lut.stock,lut.scanner)!=null)
    val push=listOf(-1f,0f,1f).map{Color.green(run(lut.copy(chemicalPushStops=it)))}
    val contrast=listOf(0.8f,1.2f).map{Color.green(run(lut.copy(printContrast=it)))}
    val high=listOf(4f,5f,6f).map{Color.green(run(base.copy(viewAsNegative=true,exposureEv=it)))}
    Log.i("P1Probe","green codes push=$push contrast=$contrast high=$high")
    var delta=0
    for(stock in FilmStocks.ALL){
     val prof=FilmProfileRepository.profileFor(stock)
     check(prof!=null || stock.profileId==null)
     val s=base.copy(stock=stock,scannerWb=1f,viewAsNegative=true)
     val px=run(s)
     val lin=Sensitometry.developedDensity(FloatArray(3){5243f/65535f},stock,sceneCct=5500,scannerWb=1f,profile=prof)
     val ref=Sensitometry.stage2ToLinear(lin,stock,s.scanner,viewAsNegative=true,profile=prof).map{(255*Sensitometry.linearToSrgb(it)+0.5f).toInt()}
     val actual=listOf(Color.red(px),Color.green(px),Color.blue(px))
     delta=maxOf(delta,actual.zip(ref).maxOf{kotlin.math.abs(it.first-it.second)})
     Log.i("P1Probe","stock=${stock.id} gpu=$actual cpu=$ref")
    }
    val negativeDelta=delta
    var checks=0
    var printDelta=0
    for (rgb in listOf(listOf(0.7f,0.2f,0.05f),listOf(0.18f,0.18f,0.18f), listOf(0.4f,0.1f,0.03f),listOf(0.01f,0.04f,0.08f))) {
     frame=frame.copy(linearRgb16Data=ShortArray(128*128*3){(rgb[it%3]*65535f).toInt().toShort()})
     for(stock in FilmStocks.ALL) for(pushEv in listOf(-1f,0f,1f)) {
      val prof=FilmProfileRepository.profileFor(stock)
      val s=base.copy(stock=stock,scannerWb=1f,chemicalPushStops=pushEv)
      val lin=Sensitometry.developedDensity(rgb.toFloatArray(),stock,sceneCct=5500,scannerWb=1f,push=pushEv,profile=prof)
      for (neg in listOf(true,false)) {
       val px=run(s.copy(viewAsNegative=neg))
       val ref=Sensitometry.stage2ToLinear(lin,stock,s.scanner,push=pushEv,viewAsNegative=neg,profile=prof).map{(255*Sensitometry.linearToSrgb(it)+0.5f).toInt()}
       val actual=listOf(Color.red(px),Color.green(px),Color.blue(px))
       val diff=actual.zip(ref).maxOf{kotlin.math.abs(it.first-it.second)}
       if (neg) delta=maxOf(delta,diff) else printDelta=maxOf(printDelta,diff)
       if(diff>3)Log.w("P1Probe","diff=$diff ${stock.id} push=$pushEv neg=$neg rgb=$rgb actual=$actual ref=$ref")
       checks++
      }
     }
    }
    Log.i("P1Probe","checks=$checks initial=$negativeDelta printDelta=$printDelta")
    Log.i("P1Probe","maxDelta=$delta vk=${run(base,true).toUInt().toString(16)}")

    check(push[0]>push[1] && push[1]>push[2] && contrast[0]>contrast[1] && high[0]>high[1] && high[1]>high[2] && delta<=3 && printDelta<=3)
    Log.i("P1Probe","PASS")
    if(intent.hasExtra("aperture")) aperture(gpu,base,intent.getFloatExtra("aperture",0f))
    grainChecks(gpu,base)
    gpu.release()
   }catch(t:Throwable){Log.e("P1Probe","FAIL",t)}
   runOnUiThread { finish() }
  }.start()
 }
 private fun grainChecks(gpu: FilmGpuEngine, base: DevelopmentSettings) {
    LatentProfileRepository.init(applicationContext)
    val n = 256
    val full = floatArrayOf(0f,0f,1f,1f)
    val span = n * 6.35f / 24000f
    val crop = floatArrayOf(0f,0f,span,span)
    fun frame(h: Float) = RawFrame(n,n,linearRgb16Data=ShortArray(n*n*3) {
        val x = it / 3 % n
        val v = if (h >= 0f) h else if (x > 181) 0.96f else 0.02f + 0.55f * x / n
        (v*65535).toInt().toShort()
    }, whiteLevel=65535f,blackLevel=FloatArray(4),wbGains=FloatArray(3){1f},
        colorMatrix=floatArrayOf(1f,0f,0f,0f,1f,0f,0f,0f,1f))
    fun image(f:RawFrame,s:DevelopmentSettings,vk:Boolean,rect:FloatArray,rays:Int):IntArray {
        val bmp=checkNotNull(gpu.develop(f,s,monteCarloRays=rays,useVulkanUltraLab=vk,cropUvRect=rect)).bitmap
        val pixels=IntArray(n*n)
        bmp.getPixels(pixels,0,n,0,0,n,n)
        bmp.recycle()
        return pixels
    }
    fun compare(f:RawFrame,s:DevelopmentSettings,rect:FloatArray,rays:Int) {
        val gl=image(f,s,false,rect,rays)
        check(gpu.lastGrainBackend==FilmGpuEngine.GrainBackend.GLES)
        val vk=image(f,s,true,rect,rays)
        val backend=gpu.lastGrainBackend
        val diffs=gl.indices.map { i -> (0..16 step 8).maxOf { abs(((gl[i] shr it) and 255)-((vk[i] shr it) and 255)) } }
        check(backend == FilmGpuEngine.GrainBackend.VULKAN)
        check(diffs.max() <= 1)
        Log.i("P2Probe","stock=${s.stock.id} backend=$backend rays=$rays crop=${rect[2]} max=${diffs.max()} mean=${diffs.average()} unequal=${diffs.count{it>0}}")
    }
    val hp=base.copy(stock=FilmStocks.ILFORD_HP5_400,chemicalPushStops=2f,grainScale=1f,viewAsNegative=true)
    val f=frame(-1f)
    compare(f,hp,crop,4)
    compare(f,base.copy(stock=FilmStocks.KODAK_PORTRA_160,grainScale=1f),full,16)
    for (stock in listOf(FilmStocks.KODAK_VISION3_250D,FilmStocks.KODAK_VISION3_500T)) {
        compare(f,base.copy(stock=stock,grainScale=1f,grainMode=GrainMode.SCAN_16),crop,16)
    }
    for (stock in listOf(base.stock,hp.stock)) {
        val s=base.copy(stock=stock,grainScale=1f,halationScale=1f,exposureEv=1f)
        compare(f,s,full,4)
        compare(f,s,crop,8)
    }
    compare(f, base.copy(grainScale=1f, viewAsNegative=true, inspectD65=true),
        floatArrayOf(0.237f,0.377f,0.25f,0.25f),16)
    val mid=frame(0.18f)
    for(stock in listOf(base.stock,hp.stock)) {
        val settings = base.copy(stock=stock,viewAsNegative=true)
        fun meanD(img:IntArray) = img.map {
            val x=Color.green(it)/255.0
            -log10(if(x<=0.04045) x/12.92 else ((x+0.055)/1.055).pow(2.4))
        }.average()
        val clean=meanD(image(mid,settings,false,crop,8))
        val grain=meanD(image(mid,settings.copy(grainScale=1f),true,crop,8))
        Log.i("P2Probe","bias ${stock.id} clean=$clean grain=$grain delta=${grain-clean}")
    }
    for (h in listOf(0.08f,0.18f,0.35f,0.65f)) {
        val flat=frame(h)
        val img=image(flat,hp,false,crop,4)
        val density=img.map {
            val x=Color.green(it)/255.0
            -log10(if(x<=0.04045) x/12.92 else ((x+0.055)/1.055).pow(2.4))
        }
        val mean=density.average()
        val z=density.map{it-mean}
        val variance=z.sumOf{it*it}/z.size
        fun corr(step:Int)= (0 until z.size-step).filter{step!=1 || (it+1)%n!=0}.map{z[it]*z[it+step]}.average()/variance
        Log.i("P2Probe","HP5 h=$h D=$mean sigma=${sqrt(variance)} x=${corr(1)} y=${corr(n)}")
    }
    image(mid,base.copy(grainScale=1f,grainMode=GrainMode.TABLE,outputLutId="latent:portrait400"),true,full,4)
    Log.i("P2Probe","table backend=${gpu.lastGrainBackend}")
    check(gpu.lastGrainBackend==FilmGpuEngine.GrainBackend.TABLE)
    val size=768
    val flat=RawFrame(size,size,linearRgb16Data=ShortArray(size*size*3){11000},whiteLevel=65535f,
        blackLevel=FloatArray(4),wbGains=FloatArray(3){1f})
    val s=base.copy(grainScale=1f)
    fun tiled(vk:Boolean):IntArray {
        val bmp=checkNotNull(gpu.develop(flat,s,monteCarloRays=16,useVulkanUltraLab=vk)).bitmap
        if(vk) check(gpu.lastGrainBackend==FilmGpuEngine.GrainBackend.VULKAN)
        val px=IntArray(size*size)
        bmp.getPixels(px,0,size,0,0,size,size)
        bmp.recycle()
        return px
    }
    val gl=tiled(false)
    val vk=tiled(true)
    val errors=gl.indices.map { i->(0..16 step 8).maxOf{abs(((gl[i] shr it) and 255)-((vk[i] shr it) and 255))} }
    Log.i("P2Probe","tiles max=${errors.max()} mean=${errors.average()} unequal=${errors.count{it>0}}")
    check(errors.max() <= 1)
    val part = checkNotNull(gpu.develop(flat,s,monteCarloRays=16,useVulkanUltraLab=true,
        cropUvRect=floatArrayOf(.25f,.25f,.5f,.5f),targetViewportWidth=384,targetViewportHeight=384)).bitmap
    val diff = (0 until 384*384).maxOf {
        val x=it%384
        val y=it/384
        val a=gl[(192+y)*768+192+x]
        val b=part.getPixel(x,y)
        (0..16 step 8).maxOf { shift -> abs(((a shr shift) and 255)-((b shr shift) and 255)) }
    }
    part.recycle()
    Log.i("P2Probe","crop vs full max=$diff")
    if (assets.list("it8")?.isNotEmpty()==true) {
        for (name in listOf("Portra400","Portra160","Ektar100")) {
            val stock=FilmStocks.byId("kodak_"+name.dropLast(3).lowercase()+"_"+name.takeLast(3))
            val rows=assets.open("it8/$name.txt").bufferedReader().use { it.readLines() }
            val txt=StringBuilder()
            for(line in rows) {
                val row=line.split(' ').map{it.toFloat()}
                val src=frame(0f).copy(width=64,height=64,linearRgb16Data=ShortArray(64*64*3){
                    (row[1+it%3]*65535f).roundToInt().coerceIn(0,65535).toShort()
                })
                val config=base.copy(stock=stock,viewAsNegative=true,inspectD65=true,
                    exposureEv=row[0],scannerWb=1f)
                val bmp=checkNotNull(gpu.develop(src,config,monteCarloRays=1)).bitmap
                val px=bmp.getPixel(32,32)
                bmp.recycle()
                txt.append("%06x".format(px and 0xffffff))
            }
            Log.i("P2IT8","$name $txt")
        }
    }
    Log.i("P2Probe","DONE")
 }
}

private fun Probe.verifyLab() {
    val cfg = DevelopmentSettings(stock=FilmStocks.KODAK_TMAX_100, d76Minutes=7.5f)
    val store = CustomRecipeStore(File(cacheDir,"recipes"),RecipeCodec(emptySet()))
    val recipe = store.create("T-Max QA","#F3A011",cfg)
    val encoded = store.codec.encode(recipe)
    store.delete(recipe.id)
    check(store.import(encoded.byteInputStream()).settings==cfg)
    store.delete(recipe.id)
    val thumb = File(filesDir,"GLES-tmax100.png")
    check(thumb.exists())
    val exposure = RollExposure("a",1,0L,"",thumb.path,cfg.stock.id,cfg.scanner.id,100,null,"1024x768")
    val sheet = ContactSheetExporter.render(this,FilmRoll("qa","QA",cfg.stock.id,createdAtMs=0,
        exposures=listOf(exposure,exposure.copy(id="b",frameNumber=2,thumbPath=File(filesDir,"GLES-velvia50.png").path))))
    File(filesDir,"contact.png").outputStream().use { check(sheet.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)) }
    sheet.recycle()
    val neg = File(filesDir,"GLES.slneg").inputStream().use { NegativeArchive.read(it) }
    checkNotNull(NegativeDensityStats.measure(neg))
    File(filesDir,"transmission.png").outputStream().use { LinearTransmissionPng.write(neg,it) }
    val frame=com.silverlab.film.raw.DngDecoder.decodeFromFile(File(filesDir,"full.dng"))
    runOnUiThread {
        setContent {
            androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize(),
                contentAlignment = androidx.compose.ui.Alignment.Center) {
                com.silverlab.film.ui.RawCodeLevelsAction(frame)
            }
        }
    }
    Log.i("LabQA","recipe, contact, density, transmission OK")
}
