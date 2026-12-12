package com.xnotes.edit

import com.xnotes.core.FakeTextMeasurer
import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.*
import com.xnotes.core.pal.asAssetFile
import com.xnotes.core.stroke.Sample
import com.xnotes.core.tools.Tool
import com.xnotes.core.tools.ToolDefaults
import com.xnotes.core.util.DocumentKind
import okio.Path.Companion.toPath
import kotlin.test.*

class PageBatchTest {
    private val text = FakeTextMeasurer()
    private val file = "audio.m4a".toPath().asAssetFile()

    private fun ink() = Stroke(Tool.PEN, ToolDefaults.configFor(Tool.PEN),
        listOf(Sample(1.0, 1.0, 0.5), Sample(3.0, 4.0, 0.6))).apply { group = 2 }

    @Test fun copiesHaveNewIdsGroupsAndRecordingTiesEvenAcrossPages() {
        val doc = Document.blank(3).also { it.enableReferenceAnchors() }
        doc.pages.first().apply {
            cover = true
            items += AudioItem(AudioData(file, "m4a", 400, byteArrayOf()), Rect(1.0, 1.0, 2.0, 1.0), "audio", 1, text)
        }
        doc.pages.last().items.addAll(listOf(ink().apply { sync = SyncMark(1, 12) }, ink()))
        val original = doc.pages.toList()
        val command = PageOps.duplicate(doc, listOf(2, 0, 2), text)
        val copy = doc.pages.drop(3)
        assertEquals(2, copy.size)
        assertFalse(copy.first().cover)
        val rid = (copy.first().items.single() as AudioItem).rid
        assertNotEquals(1, rid)
        assertEquals(SyncMark(rid, 12), copy.last().items.first().sync)
        assertEquals(listOf(3, 3), copy.last().items.map { it.group })
        assertEquals(5, doc.pages.mapNotNull { it.referenceIdentity.id }.distinct().size)
        command.undo()
        assertEquals(original, doc.pages)
        command.redo()
        assertEquals(original + copy, doc.pages)
    }

    @Test fun orderDeletionAndBookmarksFollowTheSamePagesAcrossUndo() {
        val doc = Document.blank(5).also { it.enableReferenceAnchors() }
        val (a, b, c, d, e) = doc.pages.toList()
        a.cover = true
        doc.bookmarks += Bookmark(3, "D")
        assertNull(PageOps.move(doc, listOf(a), 5))
        assertEquals(listOf(1, 3), PageOps.indices(doc, listOf(d, b, d)))
        val move = assertNotNull(PageOps.move(doc, listOf(a, e, d), 0))
        assertEquals(listOf(a, d, e, b, c), doc.pages)
        assertEquals(1, doc.bookmarks.single().page)
        val delete = PageOps.delete(doc, listOf(3, 1, 1))
        assertEquals(listOf(a, e, c), doc.pages)
        assertTrue(doc.bookmarks.isEmpty())
        delete.undo()
        move.undo()
        assertEquals(listOf(a, b, c, d, e), doc.pages)
        assertEquals(Bookmark(3, "D"), doc.bookmarks.single())
        assertFails { PageOps.delete(doc, doc.pages.indices.toList()) }
        assertEquals(5, doc.pages.size)
    }

    @Test fun resizingLeavesPdfAloneAndErasingLeavesBackgroundAndGeometry() {
        val doc = Document.blank(2)
        val (first, second) = doc.pages
        second.pdfPage = 3
        first.rooms = listOf(Room(40.0, 15.0))
        first.items.add(ink())
        val old = first.width
        val resize = assertNotNull(PageOps.resize(doc, doc.pages, PageSizeChoice(PageSize.A5)))
        assertTrue(first.rooms.isEmpty())
        assertNotEquals(old, first.width)
        assertEquals(old, second.width)
        resize.undo()
        assertEquals(15.0, first.rooms.single().size)
        val turn = PageOps.turn(doc, doc.pages, -1)
        assertEquals(3, second.pdfTurn)
        turn.undo()
        assertEquals(0, second.pdfTurn)
        val erase = assertNotNull(PageOps.erase(doc.pages))
        assertNull(PageOps.erase(doc.pages))
        assertEquals(3, second.pdfPage)
        erase.undo()
        assertEquals(1.0, (first.items.single() as Stroke).xAt(0))
    }

    @Test fun extractionKeepsAppearanceButGetsNewIdentitiesAndNoFlow() {
        val doc = Document.blank(2)
        val style = PageStyle(pageColor = Rgba(4, 4, 4))
        doc.pages.add(0, PageOps.cover(doc, style))
        doc.enableReferenceAnchors()
        doc.bookmarks += Bookmark(2, "end")
        doc.flow.paragraphs += com.xnotes.core.text.Paragraph(headingLevel = 2)
        doc.pages[2].pdfPage = 9
        val cargo = PageCargo.pack(doc, listOf(2, 0), text)
        assertFails { cargo.extract(doc, null, text, 1L) }
        val extracted = cargo.extract(doc, file, text, 1L)
        assertTrue(extracted.pages.first().cover)
        assertEquals(style.pageColor, extracted.pages.first().style.pageColor)
        assertEquals(0, extracted.pages.last().pdfPage)
        assertTrue(extracted.flow.isEmpty)
        assertNotEquals(doc.identity.documentId, extracted.identity.documentId)
        assertTrue(extracted.pages.none { p -> doc.pages.any { it.referenceIdentity.id == p.referenceIdentity.id } })
        assertEquals(Bookmark(1, "end"), extracted.bookmarks.single())
    }

    @Test fun pdfFallbackAndAndroidSiblingNames() {
        val pages = PageOps.pdfPages(listOf(null, 72.0 to 144.0, 0.5 to 0.5), 4, 120, Page(3.0, 5.0))
        assertEquals(listOf(null, 5, null), pages.map { it.pdfPage })
        assertEquals(listOf(3.0, 120.0, 120.0), pages.map { it.width })
        val taken = setOf("test.xnote", "test_1.xnote")
        assertEquals("Test_2.xnote", PageOps.uniqueName(" Test.XNOTE ", DocumentKind.NOTE, taken) { fail() })
        assertEquals("Test_2.xnote", PageOps.uniqueName(" ", DocumentKind.NOTE, taken) { "Test" })
        fun describe(vararg indices: Int) = PageOps.extractName(indices.toList(),
            page = { "p$it" }, range = { a, b -> "$a-$b" }, count = { "n$it" })
        assertEquals("p2", describe(1, 1))
        assertEquals("2-4", describe(2, 1, 3))
        assertEquals("n2", describe(1, 3))
    }
}
