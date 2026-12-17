package com.silverlab.film.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

enum class Evidence { MANUFACTURER, MEASURED, DERIVED, ESTIMATED, UNVERIFIED }

data class EvidenceRecord(val kind: Evidence, val units: String, val conditions: String,
                          val source: String, val sha256: String)

class PhysicalTable(val rows: Int, val columns: Int, private val values: FloatArray) {
    operator fun get(row: Int, column: Int): Float {
        require(row in 0 until rows && column in 0 until columns)
        return values[row*columns+column]
    }
    fun copyValues() = values.copyOf()
}

data class PhysicalProfile(val records: Map<String,EvidenceRecord>, val tables: Map<String,PhysicalTable>) {
    val spectrum by lazy { SpectralModel.from(tables) }
}

/** SLFP2 little-endian TLV container. CORE is exactly one legacy record, never another container. */
internal object PhysicalProfileCodec {
    private val tagPattern = Regex("[A-Z][A-Z0-9]{3}")
    private val hashPattern = Regex("[a-f0-9]{64}")
    private fun ByteArray.buffer() = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)
    private fun ByteArray.text() = Charsets.UTF_8.newDecoder().decode(buffer()).toString()
    private val known = setOf("PCAL","E407","P238","BASI","ILLU","SENS","DYES","BASE","CMFS","HREF","MTFR","RMS4","ACF1","NPSR","SCAN")

    fun decode(bytes: ByteArray): FilmProfileData {
        require(bytes.size in 48..1048576)
        val end = bytes.size - 32
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(bytes,0,end)
        require(MessageDigest.isEqual(digest.digest(),bytes.copyOfRange(end,bytes.size))) { "SLFP2 checksum mismatch" }
        val buf = bytes.buffer()
        buf.limit(end)
        buf.position(8) // magic and version checked by FilmProfileCodec
        val count = buf.int
        require(count in 3..64 && buf.int == buf.remaining())
        val parts = linkedMapOf<String,ByteArray>()
        repeat(count) {
            require(buf.remaining() >= 8)
            val tag = String(ByteArray(4).also { buf.get(it) }, Charsets.US_ASCII)
            val size = buf.int
            require(tag.matches(tagPattern) && tag !in parts && size in 1..buf.remaining())
            parts[tag] = ByteArray(size).also { buf.get(it) }
        }
        require(!buf.hasRemaining() && parts.keys.containsAll(listOf("META","PROV","CORE")))
        val id = parts.getValue("META").text()
        require(id.matches(Regex("[a-z0-9_]{1,64}")))
        val records = mutableMapOf<String,EvidenceRecord>()
        for (line in parts.getValue("PROV").text().lines()) {
            val f = line.split('\t')
            require(f.size == 6 && f.none { it.isBlank() } && f[0] !in records)
            require(f[4].startsWith("https://") && f[5].matches(hashPattern))
            records[f[0]] = EvidenceRecord(Evidence.valueOf(f[1]),f[2],f[3],f[4],f[5])
        }
        require(records.keys == parts.keys - setOf("META","PROV"))
        val core = parts.getValue("CORE")
        require(core.size >= 20 && core.buffer().getInt(4) == 1)
        val legacy = FilmProfileCodec.decode(id,core)
        val tables = parts.filterKeys { it in known }.mapValues { (tag,data) ->
            val t = data.buffer()
            require(t.remaining() >= 8)
            val n = t.int
            val m = t.int
            require(n in 1..4096 && m in 1..8 && t.remaining() == n*m*4)
            val values = FloatArray(n*m) { t.float.also { require(it.isFinite()) } }
            val table = PhysicalTable(n,m,values)
            if (tag != "SCAN" && tag != "PCAL") require((1 until n).all { table[it,0] > table[it-1,0] })
            require(when(tag) {
                "SCAN" -> n==3 && m==3 && values.all { it in -8f..8f }
                "PCAL" -> id=="portra400" && n==3 && m==3 && values.all { it in 0f..1f } &&
                    (0..2).all { kotlin.math.abs(table[it,0]+table[it,1]+table[it,2]-1f)<1e-5f }
                "E407","P238","BASI","ILLU","SENS","DYES","BASE","CMFS" ->
                    n == 81 && m == (if (tag == "BASE" || tag == "ILLU") 2 else 4) &&
                    (0 until n).all { i -> table[i,0] == 380f + 5f*i &&
                        (1 until m).all { c -> table[i,c] in when(tag) {
                            "DYES" -> -2f..10f
                            "E407","P238","ILLU" -> 0f..1000f
                            else -> 0f..10f
                        } }
                    }
                "RMS4" -> n==1 && m==1 && values[0] in 0.1f..100f
                "ACF1" -> m==4 && (0 until n).all { table[it,1]>=0 && table[it,2] in -1f..1f && table[it,3] in -1f..1f }
                "NPSR" -> m==3 && table[0,0]>0 && table[n-1,0]<=0.5f
                "MTFR" -> n>=2 && (m==2 || m==4) && table[0,0]>0 && values.all { it>=0 }
                "HREF" -> n>=2 && (m==2 || m==4) && (0 until n).all { r -> (1 until m).all { table[r,it] in 0f..10f } }
                else -> false
            }) { "Invalid SLFP2 table $tag" }
            table
        }
        return legacy.copy(physical=PhysicalProfile(records.toMap(),tables))
    }
}
