package com.xnotes.nativelibs

import kotlin.test.*

class PdfiumTextOutlineTest {
    /** The first page has an offset crop, explicit glyph mappings and two quads for one URI. */
    private fun book(rotation: Int = 180): ByteArray {
        fun stream(text: String) = "<< /Length ${text.length} >>\nstream\n$text\nendstream"
        val cmap = """
            /CIDInit /ProcSet findresource begin
            12 dict begin begincmap
            /CMapName /TestUnicode def /CMapType 2 def
            1 begincodespacerange <00> <FF> endcodespacerange
            5 beginbfchar
            <41> <0041> <42> <4E2D> <43> <3042> <44> <D55C> <45> <D83DDE42>
            endbfchar endcmap CMapName currentdict /CMap defineresource pop end end
        """.trimIndent()
        val objects = mutableListOf(
            "<< /Type /Catalog /Pages 2 0 R /Outlines 10 0 R >>",
            "<< /Type /Pages /Kids [3 0 R 14 0 R 15 0 R 16 0 R 17 0 R 18 0 R] /Count 6 >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 210 120] /CropBox [10 20 210 120] /Rotate $rotation " +
                "/Contents 4 0 R /Resources << /Font << /F 5 0 R >> >> /Annots [7 0 R 8 0 R 9 0 R] >>",
            stream("BT /F 12 Tf 24 93 Td (ABCDE) Tj ET"),
            "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /ToUnicode 6 0 R >>",
            stream(cmap),
            "<< /Type /Annot /Subtype /Link /Rect [20 40 50 50] /Dest [14 0 R /Fit] >>",
            "<< /Type /Annot /Subtype /Link /Rect [20 30 60 50] /QuadPoints [20 50 50 50 20 40 50 40 40 40 60 40 40 30 60 30] " +
                "/A << /S /URI /URI (https://example.org/) >> >>",
            "<< /Type /Annot /Subtype /Link /Rect [20 60 40 70] /A << /S /GoTo /D [15 0 R /Fit] >> >>",
            "<< /Type /Outlines /First 11 0 R /Last 13 0 R >>",
            "<< /Title <FEFF76EE5F55D83DDE42> /Parent 10 0 R /First 12 0 R /Last 12 0 R /Next 13 0 R >>",
            "<< /Title (Inside) /Parent 11 0 R /A << /S /GoTo /D [14 0 R /Fit] >> >>",
            "<< /Title (End) /Parent 10 0 R /Prev 11 0 R /Next 11 0 R /Dest [15 0 R /Fit] >>",
        )
        repeat(5) {
            objects += "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 100] /Rotate 90 /Contents 19 0 R >>"
        }
        objects += stream("1 0 0 rg 13 21 133 27 re f 0 0 1 rg 102 4 17 82 re f")
        return encodePdf(objects)
    }

    private fun encodePdf(objects: List<String>): ByteArray = buildString {
        append("%PDF-1.7\n")
        val offsets = objects.mapIndexed { i, obj -> length.also { append("${i + 1} 0 obj\n$obj\nendobj\n") } }
        val xref = length
        append("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n")
        offsets.forEach { append("${it.toString().padStart(10, '0')} 00000 n \n") }
        append("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$xref\n%%EOF")
    }.encodeToByteArray()

    private fun turnBox(box: List<Float>, turn: Int): List<Float> {
        val (l, t, r, b) = box
        return when (turn) {
            0 -> box
            1 -> listOf(100 - b, l, 100 - t, r)
            2 -> listOf(200 - r, 100 - b, 200 - l, 100 - t)
            else -> listOf(t, 200 - r, b, 200 - l)
        }
    }

    @Test fun glyphOrderFlagsAndGeometryIncludeSourceAndViewerRotation() {
        val reference = assertNotNull(Pdfium.open(book(0))).use { assertNotNull(it.pageText(0)) }
        val expected = intArrayOf(65, 0x4e2d, 0x3042, 0xd55c, 0x1f642, 0)
        assertContentEquals(expected, reference.codepoints)
        assertNull(reference.angles)
        assertNotNull(Pdfium.open(book())).use { pdf ->
            val (codes, flags) = assertNotNull(pdf.pageChars(0))
            assertContentEquals(expected, codes)
            for (turn in 0..3) {
                val text = assertNotNull(pdf.pageText(0, turn))
                assertContentEquals(codes, text.codepoints)
                assertContentEquals(flags, text.flags)
                val totalTurn = (2 + turn) % 4
                for (i in codes.indices.filter { codes[it] != 0 }) {
                    val start = 4 * i
                    val box = text.boxes.slice(start until start + 4)
                    assertTrue(box[0] < box[2] && box[1] < box[3])
                    val rotated = turnBox(reference.boxes.slice(start until start + 4), totalTurn)
                    for (j in box.indices) assertEquals(rotated[j], box[j], 0.001f)
                    assertEquals(totalTurn * 90f, text.angles?.get(i) ?: 0f)
                }
                val links = pdf.pageLinks(0, turn)
                assertEquals(listOf(1, -1, -1, 2), links.map { it.destPage })
                assertEquals(listOf(null, "https://example.org/", "https://example.org/", null), links.map { it.uri })
                val rects = listOf(listOf(10f, 70f, 40f, 80f), listOf(10f, 70f, 40f, 80f),
                    listOf(30f, 80f, 50f, 90f), listOf(10f, 50f, 30f, 60f))
                links.forEachIndexed { i, l ->
                    assertEquals(turnBox(rects[i], totalTurn), listOf(l.left, l.top, l.right, l.bottom))
                }
            }
        }
    }

    @Test fun wholeBookSearchLeavesVisiblePagesAndTheirRecencyAlone() {
        assertNotNull(Pdfium.open(book())).use { pdf ->
            for (i in 0..3) pdf.pageLinks(i)
            pdf.render(0, 10, 10)
            for (i in 0 until pdf.pageCount) assertNotNull(pdf.pageChars(i))
            assertEquals((0..3).toList(), (0 until pdf.pageCount).filter(pdf::isPageCached))
            assertNotNull(pdf.pageText(5))
            assertEquals(listOf(0, 2, 3, 5), (0 until pdf.pageCount).filter(pdf::isPageCached))
        }
    }

    @Test fun rotatedTilesMatchEveryPixelOfTheOriginalRaster() {
        assertNotNull(Pdfium.open(book())).use { pdf ->
            var expected = pdf.render(1, 100, 200)
            assertTrue(expected.toSet().size >= 3)
            var w = 100
            var h = 200
            for (turn in 0..3) {
                val assembled = IntArray(w * h)
                for (top in 0 until h step 57) for (left in 0 until w step 39) {
                    val tw = minOf(39, w - left)
                    val th = minOf(57, h - top)
                    val tile = pdf.renderRegion(1, turn, w, h, left, top, tw, th)
                    for (y in 0 until th) tile.copyInto(assembled, (top + y) * w + left, y * tw, (y + 1) * tw)
                }
                assertContentEquals(expected, assembled)
                expected = IntArray(w * h) { expected[(h - 1 - it % h) * w + it / h] }
                val previousWidth = w
                w = h
                h = previousWidth
            }
            assertFailsWith<IllegalArgumentException> { pdf.renderRegion(0, 0, 10, 20, Int.MAX_VALUE, 0, 1, 1) }
            assertFailsWith<IllegalArgumentException> { pdf.renderRegion(6, 0, 10, 20, 0, 0, 1, 1) }
            assertFailsWith<IllegalArgumentException> { pdf.renderRegion(0, 0, 10, 20, 0, 0, 0, 1) }
        }
    }

    @Test fun deeplyNestedHeadingsStopAtLevel64() {
        val objects = mutableListOf(
            "<< /Type /Catalog /Pages 2 0 R /Outlines 4 0 R >>",
            "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 100] >>",
            "<< /Type /Outlines /First 5 0 R /Last 5 0 R >>",
        )
        for (level in 0..70) {
            val id = 5 + level
            val children = if (level == 70) "" else "/First ${id + 1} 0 R /Last ${id + 1} 0 R"
            objects += "<< /Title (Level $level) /Parent ${id - 1} 0 R $children >>"
        }
        assertNotNull(Pdfium.open(encodePdf(objects))).use { pdf ->
            assertEquals((0..64).toList(), pdf.outline().map { it.level })
        }
    }

    @Test fun outlineStopsAtCyclesAndHonoursTheEntryLimit() {
        assertNotNull(Pdfium.open(book())).use { pdf ->
            val expected = listOf(PdfiumBookmark("目录🙂", -1, 0), PdfiumBookmark("Inside", 1, 1), PdfiumBookmark("End", 2, 0))
            assertEquals(expected, pdf.outline())
            assertEquals(expected.take(2), pdf.outline(2))
            assertTrue(pdf.outline(0).isEmpty())
            assertTrue(pdf.outline(-5).isEmpty())
        }
    }
}
