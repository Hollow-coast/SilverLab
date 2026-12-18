package com.silverlab.film.engine

import org.junit.Assert.*
import org.junit.Test

class MasterPreviewTest {
    @Test fun rgb16RoundTripAndShortStrip() {
        val bytes = ByteArray(256*6)
        for (i in 0..255) for (j in 0..1) {
            bytes[i*6+j] = i.toByte()
            bytes[i*6+j+2] = (255-i).toByte()
            bytes[i*6+j+4] = 127
        }
        val original = bytes.copyOf()
        val pixels = IntArray(257)
        Rgb16Pack.toPreview(bytes,256,pixels)
        for (i in 0..255) assertEquals(0xff00007f.toInt() or (i shl 16) or ((255-i) shl 8),pixels[i])
        assertEquals(0,pixels.last())
        Rgb16Pack.toPreview(byteArrayOf(0,128.toByte(),0,129.toByte(),-1,-1),1,pixels)
        assertEquals(0xff0001ff.toInt(),pixels[0])
        assertEquals(0xff01fe7f.toInt(),pixels[1])
        assertArrayEquals(original,bytes)
    }
}
