package com.silverlab.film.raw

import com.silverlab.film.engine.*
import com.silverlab.film.storage.CustomRecipe
import com.silverlab.film.storage.RecipeCodec
import org.junit.Assert.*
import org.junit.Test

class Hp5ReciprocityTest {
    private val hp=Hp5Reciprocity.PROFILE_ID
    @Test fun recommendationAndRecordedExposureHaveOppositeMeanings() {
        for ((metered,expected) in listOf(10.0 to 20.417379,30.0 to 86.105094,60.0 to 213.490295)) {
            val rec=Hp5Reciprocity.recommendedDuration(metered)!!
            assertEquals(expected,rec,1e-6)
            assertEquals(metered,Hp5Reciprocity.equivalentDuration(rec)!!,1e-12)
        }
        val a=Hp5Reciprocity.resolve(hp,true,Hp5Shutter(Hp5ShutterSource.NATIVE_SINGLE_BAYER,10.0),99.0)!!
        assertEquals(5.799076,a.equivalentSeconds,1e-6)
        assertEquals(-0.786105122,a.deltaEv,1e-9)
        assertFalse(a.assumed)
        for(t in listOf(Double.MIN_VALUE,.5,1.0)) {
            assertEquals(t,Hp5Reciprocity.recommendedDuration(t)!!,0.0)
            val short=Hp5Reciprocity.resolve(hp,true,Hp5Shutter(Hp5ShutterSource.NATIVE_SINGLE_BAYER,t),null)!!
            assertEquals(t,short.equivalentSeconds,0.0)
            assertEquals(0.0,short.deltaEv,0.0)
        }
    }

    @Test fun invalidUnsafeSourcesAndUnknownStocksNeverKickIn() {
        for(t in listOf(-1.0,0.0,Double.NaN,Double.NEGATIVE_INFINITY,Double.POSITIVE_INFINITY,214.0))
            assertNull(Hp5Reciprocity.equivalentDuration(t))
        for(t in listOf(-1.0,0.0,Double.NaN,Double.POSITIVE_INFINITY,60.001))
            assertNull(Hp5Reciprocity.recommendedDuration(t))
        val actual=Hp5Shutter(Hp5ShutterSource.NATIVE_SINGLE_BAYER,10.0)
        val imported=Hp5Shutter(Hp5ShutterSource.IMPORTED_CFA_UNVERIFIED,10.0)
        assertNull(Hp5Reciprocity.resolve(hp,true,imported,null))
        assertNull(Hp5Reciprocity.resolve(hp,true,imported,Double.NaN))
        assertNull(Hp5Reciprocity.resolve(hp,true,Hp5Shutter(Hp5ShutterSource.INELIGIBLE,10.0),10.0))
        assertNull(Hp5Reciprocity.resolve("tmax100",true,actual,null))
        assertNull(Hp5Reciprocity.resolve(hp,false,actual,null))
        assertTrue(Hp5Reciprocity.resolve(hp,true,imported,10.0)!!.assumed)
        assertTrue(Hp5Reciprocity.markedComputational("SilverLab Burst 6x RAW"))
        assertFalse(Hp5Reciprocity.markedComputational("Synthetic QA Bayer"))
    }

    @Test fun recipePersistsOptInButNotFrameTimeAndOldVersionsDefaultOff() {
        val codec=RecipeCodec(emptySet())
        val defaults=DevelopmentSettings(stock=FilmStocks.ILFORD_HP5_400)
        val recipe=CustomRecipe("954dddde-1fe7-4817-b56a-8921b84b088d","HP5","#FFFFFF",defaults)
        assertFalse(defaults.activeHp5Reciprocity)
        val old=codec.encode(recipe)
        assertFalse(old.contains("hp5Reciprocity"))
        assertEquals(recipe,codec.decode(old))
        val enabled=recipe.copy(settings=defaults.copy(hp5Reciprocity=true))
        val v4=codec.encode(enabled)
        assertTrue(v4.contains("\"version\": 4"))
        assertFalse(v4.contains("Seconds"))
        assertEquals(enabled,codec.decode(v4))
        for (bad in listOf(v4.replace("ilford_hp5_400","kodak_tmax_100"),v4.replace("\"version\": 4","\"version\": 1"))) {
            try { codec.decode(bad);fail("accepted non-HP5 or old-version opt in") }
            catch (_:IllegalArgumentException) {}
        }
    }
}

