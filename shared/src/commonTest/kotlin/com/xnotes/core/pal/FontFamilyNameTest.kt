package com.xnotes.core.pal

import okio.Buffer
import kotlin.test.*

class FontFamilyNameTest {
    /** A minimal name table, with offsets relative to the beginning of the whole file. */
    private fun sfnt(ttc: Boolean, vararg names: Triple<Int, Int, String>): ByteArray {
        val file = Buffer()
        if (ttc) file.writeUtf8("ttcf").writeInt(0x10000).writeInt(1).writeInt(16)
        val table = file.size.toInt() + 28
        file.writeUtf8("OTTO").writeShort(1).write(ByteArray(6))
        file.writeUtf8("name").writeInt(0).writeInt(table).writeInt(0)
        file.writeShort(0).writeShort(names.size).writeShort(6 + 12 * names.size)
        val strings = Buffer()
        for ((platform, id, text) in names) {
            val start = strings.size.toInt()
            for (ch in text) if (platform == 1) strings.writeByte(ch.code) else strings.writeShort(ch.code)
            file.writeShort(platform).writeInt(0).writeShort(id).writeShort(strings.size.toInt() - start).writeShort(start)
        }
        file.writeAll(strings)
        return file.readByteArray()
    }

    @Test fun prefersTypographicThenWindowsThenFirst() {
        val names = arrayOf(Triple(3, 1, "Basic"), Triple(0, 16, "Unicode"), Triple(3, 16, "字族"), Triple(3, 16, "Second"))
        assertEquals("字族", FontFamilyName.parse(sfnt(true, *names)))
        assertEquals("Unicode", FontFamilyName.parse(sfnt(false, names[0], names[1])))
        assertEquals("Café", FontFamilyName.parse(sfnt(false, Triple(1, 1, "Café"))))
        assertNull(FontFamilyName.parse(sfnt(false, names[0]).dropLast(1).toByteArray()))
    }

    @Test fun namesAreSingleShortPathSegments() {
        assertEquals("a b c", FontFamilyName.sanitize("  a/ \\b\u0000\tc   "))
        assertEquals(64, FontFamilyName.sanitize("a".repeat(80))?.length)
        assertNull(FontFamilyName.sanitize("/ \t \\"))
        assertNull(FontFamilyName.parse(byteArrayOf(0, 1, 2)))
    }
}
