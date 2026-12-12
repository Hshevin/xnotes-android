package com.xnotes.core.pal

/** The same family id names the imported file and the face in a note on both platforms. */
object FontFamilyName {
    /** Path-hostile characters stripped; null when nothing usable remains. */
    fun sanitize(raw: String?): String? {
        val cleaned = raw.orEmpty()
            .replace(Regex("[/\\\\\\x00-\\x1f]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return cleaned.take(64).trim().ifEmpty { null }
    }

    /**
     * The typographic (id 16) or plain (id 1) family name from an sfnt name
     * table; TTF, OTF and the first face of a TTC all work. Null on anything
     * unparsable, then the file name is used instead.
     */
    fun parse(bytes: ByteArray): String? = runCatching {
        fun byte(at: Int) = bytes[at].toInt() and 255
        fun short(at: Int) = (byte(at) shl 8) or byte(at + 1)
        fun int(at: Int) = (short(at) shl 16) or short(at + 2)
        var base = 0
        if (int(0) == 0x74746366) base = int(12) // 'ttcf': first face
        val numTables = short(base + 4)
        var nameTable = -1
        for (i in 0 until numTables) {
            val rec = base + 12 + i * 16
            if (int(rec) == 0x6E616D65) { // 'name'
                nameTable = int(rec + 8)
                break
            }
        }
        if (nameTable < 0) return@runCatching null
        val count = short(nameTable + 2)
        val strings = nameTable + short(nameTable + 4)
        var best: String? = null
        var bestScore = -1
        for (i in 0 until count) {
            val rec = nameTable + 6 + i * 12
            val platform = short(rec)
            val nameId = short(rec + 6)
            if (nameId != 16 && nameId != 1) continue
            val len = short(rec + 8)
            val off = strings + short(rec + 10)
            if (off < 0 || off > bytes.size - len || len == 0) continue
            // Prefer the typographic name, and Windows/Unicode entries within each id.
            val score = (if (nameId == 16) 2 else 0) + (if (platform == 3) 1 else 0)
            if (score <= bestScore) continue
            val value = when (platform) {
                0, 3 -> buildString {
                    for (at in off until off + len - 1 step 2) append(short(at).toChar())
                    if (len % 2 != 0) append('\uFFFD')
                }
                1 -> buildString { for (at in off until off + len) append(byte(at).toChar()) }
                else -> continue
            }
            if (value.isNotBlank()) {
                best = value
                bestScore = score
            }
        }
        best
    }.getOrNull()
}
