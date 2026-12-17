package com.silverlab.film

import android.graphics.Color
import android.util.Log
import com.silverlab.film.engine.*
import com.silverlab.film.raw.RawFrame
import kotlin.math.*

// Measure green-channel transmission through a 48 um disk at 6 um/pixel.
// Green is a proxy for visual density on colour stocks, not spectral Status M.
fun aperture(gpu: FilmGpuEngine, base: DevelopmentSettings, offset:Float) {
    val n=512
    val rect=floatArrayOf(offset,offset,n*6f/24000,n*6f/24000)
    val flat=RawFrame(n,n,linearRgb16Data=ShortArray(n*n*3){8192},whiteLevel=65535f,
        blackLevel=FloatArray(4),wbGains=FloatArray(3){1f},
        colorMatrix=floatArrayOf(1f,0f,0f,0f,1f,0f,0f,0f,1f))
    fun light(px:Int):Double {
        val x=Color.green(px)/255.0
        return if(x<=0.04045) x/12.92 else ((x+0.055)/1.055).pow(2.4)
    }
    for(stock in FilmStocks.ALL) {
        val profile=FilmProfileRepository.profileFor(stock)
        val fog=profile?.curveForChannel(if(stock.isMonochrome) 0 else 1)?.densityMin ?: stock.dMinG
        val target=if(stock.isReversal) 1.0 else 1.0+fog
        var lo=-6f
        var hi=6f
        fun render(scale:Float)=checkNotNull(gpu.develop(flat,base.copy(stock=stock,
            viewAsNegative=true,grainScale=scale,exposureEv=(lo+hi)/2),
            cropUvRect=rect,monteCarloRays=16)).bitmap
        repeat(10) {
            val b=render(0f)
            if ((-log10(light(b.getPixel(n/2,n/2))) < target) != stock.isReversal) lo=(lo+hi)/2 else hi=(lo+hi)/2
            b.recycle()
        }
        val clean=render(0f)
        val d=-log10(light(clean.getPixel(n/2,n/2)))
        clean.recycle()
        val b=render(1f)
        val pixels=IntArray(n*n)
        b.getPixels(pixels,0,n,0,0,n,n)
        b.recycle()
        val readings=DoubleArray(n*n/64) { k ->
            val start=(k/(n/8))*8*n+(k%(n/8))*8
            var sum=0.0
            var count=0
            for(y in 0..7) for(x in 0..7) if((2*x-7)*(2*x-7)+(2*y-7)*(2*y-7)<=64) {
                sum+=light(pixels[start+y*n+x])
                count++
            }
            -log10(sum/count)
        }
        val mean=readings.average()
        val rms=1000*sqrt(readings.sumOf{(it-mean)*(it-mean)}/readings.size)
        Log.i("Aperture","${stock.id} target=$target d=$d rms=$rms bias=${mean-d}")
    }
}
