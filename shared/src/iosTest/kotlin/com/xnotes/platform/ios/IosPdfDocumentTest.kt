package com.xnotes.platform.ios

import com.xnotes.core.pdf.PageLinks
import com.xnotes.format.MiniPdf
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import kotlin.test.*

class IosPdfDocumentTest {
    private fun pdf() = MiniPdf.Writer().run {
        put("%PDF-1.7\n")
        obj(1, "<< /Type /Catalog /Pages 2 0 R /Outlines 7 0 R >>")
        obj(2, "<< /Type /Pages /Count 2 /Kids [3 0 R 4 0 R] >>")
        obj(3, "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 220 140] /Rotate 180 " +
            "/Resources << /Font << /F 5 0 R >> >> /Contents 6 0 R /Annots [11 0 R] >>")
        obj(4, "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 200] >>")
        obj(5, "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>")
        stream(6, "", ("BT /F 12 Tf 20 110 Td 15 TL (https://example.org/path) Tj T* " +
            "(well-) Tj T* (known) Tj ET").encodeToByteArray())
        obj(7, "<< /Type /Outlines /First 8 0 R /Last 8 0 R >>")
        obj(8, "<< /Title (Chapter) /Parent 7 0 R /First 9 0 R /Last 10 0 R >>")
        obj(9, "<< /Title (First) /Parent 8 0 R /Next 10 0 R /Dest [3 0 R /Fit] >>")
        obj(10, "<< /Title (Second) /Parent 8 0 R /Prev 9 0 R /Dest [4 0 R /Fit] >>")
        obj(11, "<< /Type /Annot /Subtype /Link /Rect [10 10 20 20] /Dest [4 0 R /Fit] >>")
        val xref = table(12)
        put("trailer\n<< /Size 12 /Root 1 0 R >>\n")
        end(xref)
        out.toByteArray()
    }

    @Test fun searchableTextAndInlineLinksMatchTheDisplayedText() {
        assertNotNull(IosPdfDocument.open(pdf())).use { doc ->
            assertEquals(2, doc.pageCount)
            assertEquals(220.0 to 140.0, doc.pageSize(0))
            val text = assertNotNull(doc.pageText(0))
            assertEquals("https://example.org/path\nwell-\nknown", text.text())
            assertEquals(text.text(), doc.searchPageText(0))
            val link = PageLinks.find(text).single()
            assertEquals("https://example.org/path", link.uri)
            assertEquals(link.uri, text.text(link.start, link.end))
            assertEquals(1, doc.pageLinks(0).single().destPage)
            assertEquals("", doc.searchPageText(1))
            assertNull(doc.searchPageText(2))
        }
    }

    @Test fun fileBackedOutlineRetainsHeadingsAndMapsToFirstSurvivingOccurrence() {
        val path = KFiles.tempDirectory() / "${Uuids.random()}.pdf"
        KFiles.system.write(path) { write(pdf()) }
        try {
            assertNotNull(IosPdfDocument.open(path)).use { doc ->
                val root = doc.outline().single()
                assertEquals(PdfBookmark("Chapter", -1), root.value)
                assertEquals(listOf(PdfBookmark("First", 0), PdfBookmark("Second", 1)), root.kids.map { it.value })
                val mapped = doc.outlineForNote(listOf(null, 1, null, 1)).single()
                assertEquals(root.value, mapped.value)
                assertEquals(listOf(PdfBookmark("First", -1), PdfBookmark("Second", 1)), mapped.kids.map { it.value })
                assertTrue(doc.outlineForNote(emptyList(), 1).single().kids.isEmpty())
            }
        } finally {
            KFiles.system.delete(path)
        }
    }
}
