package com.silverlab.film.raw

/**
 * Pure 10/12/14/16-bit Lossless JPEG (ITU-T T.81 Annex H, SOF3 0xFFC3) decoder for Adobe DNG tiles & strips.
 * Supports:
 *  - Custom & multiple DHT Huffman tables up to 16-bit codewords (with fast 9-bit LUT acceleration)
 *  - All 7 DPCM spatial predictors (Selection Values 1..7) + boundary rules + DRI restart markers
 *  - 1, 2, 3, and 4 interleaved components (covering Qualcomm/Sony/Adobe Bayer RG/GB tiles & 3-ch LinearRaw)
 */
object LosslessJpegDecoder {

    class DecodedTile(
        val sofWidth: Int,
        val sofHeight: Int,
        val numComponents: Int,
        val precision: Int,
        val samples: ShortArray // length = sofWidth * sofHeight * numComponents
    )

    private class HuffTable(
        val bits: IntArray,   // counts for lengths 1..16 (1-indexed)
        val huffVal: IntArray // symbol values
    ) {
        // Fast 9-bit lookup: entry = (codeLen shl 8) or symbol, or -1 if > 9 bits
        val fastLut = IntArray(512) { -1 }
        val maxCode = IntArray(18) { -1 }
        val valOffset = IntArray(18)

        init {
            var code = 0
            var k = 0
            for (len in 1..16) {
                val count = bits[len]
                if (count == 0) {
                    maxCode[len] = -1
                } else {
                    valOffset[len] = k - code
                    for (i in 0 until count) {
                        val sym = huffVal[k]
                        if (len <= 9) {
                            val shift = 9 - len
                            val prefix = code shl shift
                            val fillCount = 1 shl shift
                            val packed = (len shl 8) or (sym and 0xFF)
                            for (f in 0 until fillCount) {
                                if (prefix + f < 512) {
                                    fastLut[prefix + f] = packed
                                }
                            }
                        }
                        code++
                        k++
                    }
                    maxCode[len] = code - 1
                }
                code = code shl 1
            }
        }
    }

    /**
     * @param tables optional JPEGTables payload (DNG tag 347) containing DHT segments that are shared
     * by all tiles/strips; they are installed before the tile's own markers are parsed.
     */
    fun decode(data: ByteArray, offset: Int, length: Int, tables: ByteArray? = null): DecodedTile {
        val end = (offset + length).coerceAtMost(data.size)
        var pos = offset

        if (offset < 0 || length <= 0 || pos + 4 > end ||
            (data[pos].toInt() and 0xFF) != 0xFF || (data[pos + 1].toInt() and 0xFF) != 0xD8
        ) {
            throw IllegalArgumentException("Missing SOI marker in Lossless JPEG stream")
        }
        pos += 2

        val huffTables = arrayOfNulls<HuffTable>(4)
        var precision = 16
        var sofHeight = 0
        var sofWidth = 0
        var numComponents = 0
        val compIds = IntArray(4)
        var restartInterval = 0

        var scanPredictor = 1
        var pointTransform = 0
        val compTableSelector = IntArray(4)
        var sosFound = false

        // Install shared Huffman tables (DNG JPEGTables tag) first; local DHT segments override them.
        if (tables != null && tables.isNotEmpty()) {
            parseDhtMarkers(tables, huffTables)
        }

        while (pos < end && !sosFound) {
            // Advance to next 0xFF marker
            while (pos < end && (data[pos].toInt() and 0xFF) != 0xFF) pos++
            while (pos < end && (data[pos].toInt() and 0xFF) == 0xFF) pos++
            if (pos >= end) break

            val marker = data[pos].toInt() and 0xFF
            pos++

            if (marker == 0xD9) break // EOI
            if (marker == 0x00 || (marker in 0xD0..0xD7)) continue

            if (pos + 2 > end) break
            val segLen = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
            if (segLen < 2) break
            val segEnd = (pos + segLen).coerceAtMost(end)
            var p = pos + 2

            when (marker) {
                0xC4 -> { // DHT (may define 1 or more Huffman tables)
                    readDhtSegment(data, p, segEnd, huffTables)
                }
                0xC3 -> { // SOF3 (Lossless Sequential Huffman)
                    if (p + 6 > segEnd) throw IllegalStateException("Truncated SOF3 segment")
                    precision = data[p].toInt() and 0xFF
                    sofHeight = ((data[p + 1].toInt() and 0xFF) shl 8) or (data[p + 2].toInt() and 0xFF)
                    sofWidth = ((data[p + 3].toInt() and 0xFF) shl 8) or (data[p + 4].toInt() and 0xFF)
                    numComponents = (data[p + 5].toInt() and 0xFF).coerceIn(1, 4)
                    var cp = p + 6
                    for (c in 0 until numComponents) {
                        if (cp + 3 > segEnd) throw IllegalStateException("Truncated SOF3 component list")
                        compIds[c] = data[cp].toInt() and 0xFF
                        cp += 3
                    }
                    if (precision !in 2..16) throw IllegalStateException("Unsupported Lossless JPEG precision $precision")
                }
                0xDD -> { // DRI
                    if (p + 2 > segEnd) throw IllegalStateException("Truncated DRI segment")
                    restartInterval = ((data[p].toInt() and 0xFF) shl 8) or (data[p + 1].toInt() and 0xFF)
                }
                0xDA -> { // SOS (Start of Scan)
                    if (p + 1 > segEnd) throw IllegalStateException("Truncated SOS segment")
                    val ns = (data[p++].toInt() and 0xFF).coerceIn(1, 4)
                    if (p + ns * 2 + 3 > segEnd) throw IllegalStateException("Truncated SOS header")
                    for (c in 0 until ns) {
                        val cs = data[p++].toInt() and 0xFF
                        val tdTa = data[p++].toInt() and 0xFF
                        val td = (tdTa ushr 4) and 0x03
                        // Map scan component ID to SOF component slot
                        val compIdx = (0 until numComponents).firstOrNull { compIds[it] == cs } ?: c
                        if (compIdx in 0 until 4) compTableSelector[compIdx] = td
                    }
                    scanPredictor = data[p++].toInt() and 0xFF
                    p++ // Se (unused in lossless)
                    val ahAl = data[p].toInt() and 0xFF
                    pointTransform = ahAl and 0x0F
                    pos = segEnd
                    sosFound = true
                }
            }
            if (!sosFound) pos = segEnd
        }

        if (!sosFound || sofWidth <= 0 || sofHeight <= 0 || numComponents <= 0) {
            throw IllegalStateException("Invalid SOF3 / SOS in DNG Lossless JPEG tile")
        }
        if (pointTransform >= precision) pointTransform = 0

        val tablesForComp = Array(numComponents) { c ->
            huffTables[compTableSelector[c]] ?: huffTables.firstOrNull { it != null }
                ?: throw IllegalStateException("Missing DHT Huffman table")
        }

        val out = ShortArray(sofWidth * sofHeight * numComponents)
        val stride = sofWidth * numComponents
        val initPred = 1 shl (precision - pointTransform - 1).coerceAtLeast(0)
        // Sample values wrap modulo 2^P (P = precision - pointTransform), not modulo 2^16 (B-05).
        val sampleMask = (1 shl (precision - pointTransform).coerceIn(1, 16)) - 1

        // Bitstream reader state with byte-stuffing handling
        var bitBuf = 0L
        var bitCount = 0
        var bytePos = pos
        var restartTriggered = false

        fun fillBits() {
            while (bitCount <= 32 && bytePos < end && !restartTriggered) {
                val b = data[bytePos++].toInt() and 0xFF
                if (b == 0xFF) {
                    if (bytePos >= end) break
                    val next = data[bytePos++].toInt() and 0xFF
                    if (next == 0x00) {
                        // Stuffed 0xFF literal byte
                        bitBuf = (bitBuf shl 8) or 0xFFL
                        bitCount += 8
                    } else if (next in 0xD0..0xD7) {
                        // Restart marker reached
                        restartTriggered = true
                        break
                    } else if (next == 0xD9) {
                        // EOI: pad remaining with zeros
                        bytePos = end
                        break
                    } else {
                        // Other marker
                        while (next == 0xFF && bytePos < end) {
                            bytePos++
                        }
                    }
                } else {
                    bitBuf = (bitBuf shl 8) or b.toLong()
                    bitCount += 8
                }
            }
        }

        fun decodeDifference(ht: HuffTable): Int {
            if (bitCount < 24) fillBits()
            val peek9 = if (bitCount >= 9) {
                ((bitBuf ushr (bitCount - 9)).toInt()) and 0x1FF
            } else {
                (((bitBuf shl (9 - bitCount)).toInt())) and 0x1FF
            }

            var ssss: Int
            val fast = ht.fastLut[peek9]
            if (fast >= 0) {
                val codeLen = fast ushr 8
                ssss = fast and 0xFF
                bitCount -= codeLen
            } else {
                // Slow path for 10..16 bit Huffman codes
                var len = 10
                var code = if (bitCount >= 10) {
                    ((bitBuf ushr (bitCount - 10)).toInt()) and 0x3FF
                } else {
                    ((bitBuf shl (10 - bitCount)).toInt()) and 0x3FF
                }
                while (len <= 16 && code > ht.maxCode[len]) {
                    len++
                    val nextBit = if (bitCount >= len) {
                        ((bitBuf ushr (bitCount - len)).toInt()) and 1
                    } else 0
                    code = (code shl 1) or nextBit
                }
                if (len > 16) {
                    bitCount = (bitCount - 1).coerceAtLeast(0)
                    return 0
                }
                bitCount -= len
                val idx = code + ht.valOffset[len]
                ssss = if (idx in ht.huffVal.indices) ht.huffVal[idx] else 0
            }

            if (ssss == 0) return 0
            if (ssss == 16) return 32768

            if (bitCount < ssss) fillBits()
            val v = if (bitCount >= ssss) {
                val res = ((bitBuf ushr (bitCount - ssss)).toInt()) and ((1 shl ssss) - 1)
                bitCount -= ssss
                res
            } else {
                val res = ((bitBuf shl (ssss - bitCount)).toInt()) and ((1 shl ssss) - 1)
                bitCount = 0
                res
            }

            val half = 1 shl (ssss - 1)
            return if (v < half) v - ((1 shl ssss) - 1) else v
        }

        var mcuSinceRestart = 0
        var justRestarted = true

        for (y in 0 until sofHeight) {
            val rowOffset = y * stride
            for (x in 0 until sofWidth) {
                if (restartInterval > 0 && mcuSinceRestart == restartInterval) {
                    // Consume remaining bits up to byte boundary and clear restart marker if not yet hit
                    bitCount = 0
                    bitBuf = 0L
                    if (!restartTriggered && bytePos + 1 < end) {
                        if ((data[bytePos].toInt() and 0xFF) == 0xFF && (data[bytePos + 1].toInt() and 0xFF) in 0xD0..0xD7) {
                            bytePos += 2
                        }
                    }
                    restartTriggered = false
                    mcuSinceRestart = 0
                    justRestarted = true
                }

                val pixOffset = rowOffset + x * numComponents
                for (c in 0 until numComponents) {
                    val diff = decodeDifference(tablesForComp[c])
                    val pred = when {
                        justRestarted -> initPred
                        y == 0 -> out[pixOffset - numComponents + c].toInt() and 0xFFFF // Ra
                        x == 0 -> out[pixOffset - stride + c].toInt() and 0xFFFF        // Rb
                        else -> {
                            val ra = out[pixOffset - numComponents + c].toInt() and 0xFFFF
                            val rb = out[pixOffset - stride + c].toInt() and 0xFFFF
                            val rc = out[pixOffset - stride - numComponents + c].toInt() and 0xFFFF
                            when (scanPredictor) {
                                1 -> ra
                                2 -> rb
                                3 -> rc
                                4 -> ra + rb - rc
                                5 -> ra + ((rb - rc) shr 1)
                                6 -> rb + ((ra - rc) shr 1)
                                7 -> (ra + rb) shr 1
                                else -> ra
                            }
                        }
                    }
                    val sample = (((pred + diff) and sampleMask) shl pointTransform) and 0xFFFF
                    out[pixOffset + c] = sample.toShort()
                }
                justRestarted = false
                mcuSinceRestart++
            }
        }

        return DecodedTile(
            sofWidth = sofWidth,
            sofHeight = sofHeight,
            numComponents = numComponents,
            precision = precision,
            samples = out
        )
    }

    private fun readDhtSegment(data: ByteArray, start: Int, end: Int, huffTables: Array<HuffTable?>) {
        var p = start
        while (p < end) {
            val tcTh = data[p++].toInt() and 0xFF
            val th = tcTh and 0x0F
            val bits = IntArray(17)
            var totalSyms = 0
            for (len in 1..16) {
                if (p >= end) return
                val c = data[p++].toInt() and 0xFF
                bits[len] = c
                totalSyms += c
            }
            if (totalSyms <= 0 || totalSyms > 256 || p + totalSyms > end) return
            val vals = IntArray(totalSyms)
            for (s in 0 until totalSyms) {
                vals[s] = data[p++].toInt() and 0xFF
            }
            if (th in 0..3) {
                huffTables[th] = HuffTable(bits, vals)
            }
        }
    }

    /** Walks a JPEGTables byte blob and installs every DHT (0xC4) table found inside it. */
    private fun parseDhtMarkers(tables: ByteArray, huffTables: Array<HuffTable?>) {
        var p = 0
        val n = tables.size
        while (p + 4 <= n) {
            if ((tables[p].toInt() and 0xFF) != 0xFF) { p++; continue }
            val marker = tables[p + 1].toInt() and 0xFF
            if (marker == 0xFF || marker == 0x00 || marker == 0xD8 || marker == 0xD9) { p++; continue }
            val segLen = ((tables[p + 2].toInt() and 0xFF) shl 8) or (tables[p + 3].toInt() and 0xFF)
            if (segLen < 2) { p += 2; continue }
            val segEnd = (p + 2 + segLen).coerceAtMost(n)
            if (marker == 0xC4) {
                readDhtSegment(tables, p + 4, segEnd, huffTables)
            }
            p += 2 + segLen
        }
    }
}
