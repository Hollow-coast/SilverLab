package com.silverlab.film.engine

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Test

/**
 * Metal consumes the Android profile builder's output directly. Regenerate after
 * changing stock matrices or SLFP inputs with UPDATE_METAL_PROFILES=1 ./gradlew testDebugUnitTest --rerun.
 * Curve data derived from Fotufilm, CC BY-SA 4.0, see filmprofiles/manifest.json.
 */
class MetalProfileTest {
    @Test fun metalProfilesMatchAndroid() {
        val dir = File("src/main/assets/filmprofiles").takeIf { it.isDirectory }
            ?: File("app/src/main/assets/filmprofiles")
        for (stock in FilmStocks.ALL) {
            val profile = stock.profileId?.let { FilmProfileCodec.decode(it, File(dir, "$it.slfp").readBytes()) }
            // Header: sampled flag, matrix rows, minima, maxima and white. Then three rows of 512 samples.
            val data = ByteBuffer.allocate((19 + 3 * ProfileCurveLut.WIDTH) * 4).order(ByteOrder.LITTLE_ENDIAN)
            data.putFloat(if (profile == null) 0f else 1f)
            stock.spectralMatrix.forEach { data.putFloat(it) }
            if (profile != null) {
                for (c in 0..2) data.putFloat(profile.curveForChannel(c).densityMin)
                for (c in 0..2) data.putFloat(profile.curveForChannel(c).densityMax)
                profile.whiteNormalizedDensity().forEach { data.putFloat(it) }
                val lut = ProfileCurveLut.build(profile)
                for (i in 0 until 3 * ProfileCurveLut.WIDTH) data.putFloat(lut[4 * i])
            }
            val file = File(dir, "metal/${stock.id}.slm1")
            if (System.getenv("UPDATE_METAL_PROFILES") == "1") {
                file.parentFile!!.mkdirs()
                file.writeBytes(data.array())
            }
            assertArrayEquals(stock.id, data.array(), file.readBytes())
        }
    }
}
