package com.silverlab.film.engine

import com.silverlab.film.raw.Rms48Phases
import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest

class Rms48PhasesTest {
    // Python hashlib/struct vectors on ASCII synthetic bytes only.
    private val vectors=listOf(
        Triple("SilverLab synthetic RMS48 wire vector 0","3a6419d7609d53edc7e8bb08b480f8178642b17d6860928cf44f6ab59d635e7c","401082a4 3ff8cffa 40acb115 3f5c57c9 40b6da86 3f11652c 4084856b 40359390 40127576 4078517c 40968820 3f52b1f5 40a5fe8c 405a6609 4039e02f 40b8a4fe 40c34a8c 40859fe5 3fd4d138 401e9277 40b2328f 3fde4a13 3f202cda 3e9a7543 40177f11 40510a6b 4075c5ef 403dc33c 40aaae70 408e58e8 40c1e8a7 40c4c103"),
        Triple("SilverLab synthetic RMS48 wire vector 1","8497d78c928852508a40d4e2e5ce52852f4b132c1791bde06209adcad5a9346a","40646f2f 40bfeafe 40a1482b 407026b7 3f9eb107 40906171 40b2e622 408559cb 40b5c824 3d5961c8 3ed53f68 4058dd69 406db826 40251bb3 40b7918e 3f53d8a0 40956f90 40c0bd7c 40912373 3e165be0 3f552d13 405b54bc 40b1be47 40932c2a 3f97a493 400d93b4 40051a51 405073c0 4082a011 409b77e3 408bcdcf 404d7906"),
        Triple("SilverLab synthetic RMS48 wire vector 2","370da59e975fe346608dfd47493051391455fa979a78d4b333463a4414e1fa26","4053695d 407d13fb 40428619 4002f877 407a29b3 3e92d3af 3fb4a222 4067beff 40a69e7d 4017b005 3fe089fe 3d61919d 404657e9 3f6208ad 40a86a4b 4062bca5 400df852 3fb23074 3eb653eb 40a85548 40a7e2fb 3f54e122 3fb6db2b 3f6394d6 40864e6a 409687da 403d5aa1 40a253d9 40930c34 4034efe5 401f541f 3e4284fe"),
        Triple("SilverLab synthetic RMS48 wire vector 3","23db471fa2602ffbeb46bbef6ca2bfe70b05b9d83fa6d4331602848290869246","408d76ae 408de0f6 3ef50d7b 40214fba 40b37511 3fc38a94 3f211f3f 40af98d5 3f896775 40b4dafa 3fe3fc7f 406b9b84 400cca18 40c37939 4081e7a4 40c65d43 4097db7e 4056b9e5 3f378a33 3f669743 3e9082f4 3f5fc4b5 40b25276 403712bf 4001b713 401c6a74 3fa821af 40c5cb85 3fed1b08 4098aeba 40827de8 4054a421"),
        Triple("SilverLab synthetic RMS48 wire vector 4","a952b3ece9ff9916f7f4983f700e519c1a772f1d55ee4fdf208e4aaed09b6ebd","40c42579 3eb7594f 40b8af80 3ea1f328 40a39536 40077e1f 3ef6eb0e 407b4811 40c086c2 3f9f57b1 40b11359 40afd838 40ab13c1 3fb87b3b 3db1f505 4080a15e 3fdfcaaf 3fb613aa 4082eaa9 3d7fc70a 402c5b7e 404a7b83 40bd5980 40986159 4047b688 3fa425a0 40741721 3fd59e5b 407f5550 409bfc35 4045c784 3f99058d")

    )

    private fun bits(phase:Rms48Phases):List<String> =
        phase.words.map { it.toRawBits().toUInt().toString(16).padStart(8,'0') }

    @Test fun independentPythonAgreement() {
        for ((name,sha,expected) in vectors) {
            val bytes=name.toByteArray(Charsets.US_ASCII)
            val digest=MessageDigest.getInstance("SHA-256").digest(bytes)
            assertEquals(sha,digest.joinToString("") { (it.toInt() and 255).toString(16).padStart(2,'0') })
            val phases=Rms48Phases.fromOriginalContainer(bytes)!!
            assertEquals(expected.split(" "),bits(phases))
            assertEquals(bits(phases),bits(Rms48Phases.fromDigest(digest)))
        }
    }

    @Test fun renameRepeatsBytesNotNamesAndUnprovenStaysOptional() {
        val a=vectors[0].first.toByteArray(Charsets.US_ASCII)
        val renamingDoesNotTouchBytes=a.copyOf()
        val b=vectors[1].first.toByteArray(Charsets.US_ASCII)
        assertEquals(bits(Rms48Phases.fromOriginalContainer(a)!!),bits(Rms48Phases.fromOriginalContainer(renamingDoesNotTouchBytes)!!))
        assertNotEquals(bits(Rms48Phases.fromOriginalContainer(a)!!),bits(Rms48Phases.fromOriginalContainer(b)!!))
        assertNull(Rms48Phases.fromOriginalContainer(byteArrayOf()))
        try {
            Rms48Phases.fromDigest(ByteArray(31))
            fail("31-byte digest accepted")
        } catch (_:IllegalArgumentException) {}
    }
}
