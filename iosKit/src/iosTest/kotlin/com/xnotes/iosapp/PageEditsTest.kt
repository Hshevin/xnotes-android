@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.xnotes.iosapp

import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.*
import com.xnotes.core.stroke.Sample
import com.xnotes.core.template.TemplateCatalog
import com.xnotes.core.tools.Tool
import com.xnotes.core.tools.ToolDefaults
import com.xnotes.iosapp.PageEdits.Refusal
import com.xnotes.iosapp.PageEdits.Result
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.platform.ios.*
import com.xnotes.storage.lite.*
import kotlinx.coroutines.*
import okio.Path
import platform.Foundation.NSURL
import platform.PDFKit.*
import kotlin.test.*

class PageEditsTest {
    private val fs = KFiles.system
    private val root = KFiles.tempDirectory() / Uuids.random()
    private val docs = (root / "Documents").also(fs::createDirectories)
    private val folder = (docs / "Folder").also(fs::createDirectories)
    private val store = LiteStore(fs, docs, root / "Private", CgImageCodec, CgTextMeasurer)

    @AfterTest fun clean() {
        PageClip.put(null)
        fs.deleteRecursively(root)
    }

    private fun note(name: String, pdf: Path? = null): LiteSession =
        assertIs<LiteOpen.Opened>(if (pdf == null) store.create(folder, name, LiteKind.NOTE)
            else store.importPdf(folder, name, pdf)).session

    private fun open(path: Path) = assertIs<LiteOpen.Opened>(store.open(path)).session
    private fun editor(session: LiteSession) = InkEditor(session, SaveWorker.Inline) {}
    private fun ink() = Stroke(Tool.PEN, ToolDefaults.configFor(Tool.PEN), listOf(
        Sample(13.0, 10.0, 0.6), Sample(35.0, 32.0, 0.4)))

    private fun pdf(name: String, width: Int = 216) = testPagePdf(root, name, width)

    @Test fun selectionOrderOperationsAndLastPage() {
        note("Steps").use { session ->
            val editor = editor(session)
            val edits = editor.panels.pages
            val doc = session.note!!
            val a = doc.pages.single()
            assertFalse(edits.cut(listOf(a)))
            assertEquals(Refusal.KEEP_ONE_PAGE, edits.refusal)
            assertFalse(edits.delete(listOf(a)))
            assertFalse(edits.canPaste)
            assertFalse(editor.canUndo)
            repeat(2) { editor.panels.add() }
            val (_, b, c) = doc.pages
            edits.toggle(c); edits.toggle(a)
            assertTrue(edits.selecting)
            assertEquals(listOf(a, c), edits.picked)
            assertTrue(edits.move(edits.picked, 3))
            assertEquals(listOf(b, a, c), doc.pages)
            editor.replay(true); assertEquals(listOf(a, b, c), doc.pages)
            editor.replay(false); assertSame(b, doc.pages.first())
            assertTrue(edits.duplicate(listOf(c, a, c)))
            val cloned = doc.pages.takeLast(2)
            assertFalse(edits.selecting)
            assertEquals(5, doc.pages.mapNotNull { it.referenceIdentity.id }.distinct().size)
            edits.pickAll()
            editor.replay(true); assertEquals(listOf(b, a, c), edits.picked)
            editor.replay(false); assertEquals(cloned, doc.pages.takeLast(2))
            assertEquals(listOf(b, a, c), edits.picked)
            assertTrue(edits.delete(edits.picked)); assertEquals(cloned, doc.pages)
            editor.replay(true); assertEquals(listOf(b, a, c) + cloned, doc.pages)
            editor.replay(false); assertEquals(cloned, doc.pages)
            edits.clear()
            assertFalse(edits.selecting)
        }
    }

    @Test fun turnResizeEraseAndCoversAreIndependentUndoSteps() {
        note("Styles").use { session ->
            val editor = editor(session)
            val edits = editor.panels.pages
            val doc = session.note!!
            editor.panels.add()
            val (a, b) = doc.pages
            val width = a.width
            val height = a.height
            a.items += ink(); b.items += ink()
            assertTrue(edits.turn(doc.pages, -1))
            assertEquals(listOf(height, height), doc.pages.map { it.width })
            editor.replay(true); assertEquals(width, a.width)
            editor.replay(false); assertEquals(width, b.height)
            val choice = PageSizeChoice(PageSize.A5)
            assertTrue(edits.canResize(a))
            assertTrue(edits.resize(doc.pages, choice))
            assertEquals(choice, edits.sizeOf(b))
            editor.replay(true); assertEquals(height, b.width)
            editor.replay(false); assertEquals(choice, edits.sizeOf(a))
            assertTrue(edits.erase(doc.pages)); assertTrue(doc.pages.all { it.items.isEmpty() })
            assertFalse(edits.erase(doc.pages)); assertEquals(Refusal.ALREADY_EMPTY, edits.refusal)
            editor.replay(true); assertTrue(doc.pages.all { it.items.size == 1 })
            editor.replay(false); assertTrue(doc.pages.all { it.items.isEmpty() })
            val style = PageStyle(pageColor = Rgba(15, 15, 15))
            val catalog = TemplateCatalog(emptyList())
            assertTrue(edits.setCover(style, catalog))
            val cover = doc.pages.first()
            assertTrue(cover.cover)
            assertEquals(a.width, cover.width)
            assertFalse(edits.move(listOf(cover), 3))
            editor.replay(true); assertNull(edits.cover)
            editor.replay(false); assertSame(cover, doc.pages.first())
            assertTrue(edits.setCover(PageStyle(), catalog))
            editor.replay(true); assertEquals(style, edits.cover)
            editor.replay(false); assertEquals(PageStyle(), edits.cover)
            assertTrue(edits.removeCover()); assertSame(a, doc.pages.first())
            editor.replay(true); assertSame(cover, doc.pages.first())
            editor.replay(false); assertNull(edits.cover)
        }
    }

    @Test fun cutAndCopyBringDifferentBookmarksAtHome() = runBlocking {
        note("Clip").use { session ->
            val editor = editor(session)
            val edits = editor.panels.pages
            val doc = session.note!!
            editor.panels.add()
            val (a, b) = doc.pages
            doc.bookmarks += Bookmark(0, "A")
            assertTrue(edits.copy(listOf(a)))
            assertIs<Result.Done>(edits.paste(b))
            assertEquals(1, doc.bookmarks.size)
            editor.replay(true); assertEquals(listOf(a, b), doc.pages)
            assertTrue(edits.cut(listOf(a)))
            assertTrue(doc.bookmarks.isEmpty())
            editor.replay(true); assertEquals(Bookmark(0, "A"), doc.bookmarks.single())
            editor.replay(false); assertSame(b, doc.pages.single())
            assertIs<Result.Done>(edits.paste(b))
            assertEquals(Bookmark(1, "A"), doc.bookmarks.single())
            editor.replay(true); assertTrue(doc.bookmarks.isEmpty())
            editor.replay(false); assertEquals(Bookmark(1, "A"), doc.bookmarks.single())
        }
    }

    @Test fun clipboardAssetsSurviveClosingTheSourceAndOverwritingTheClipboard() = runBlocking {
        val box = Rect(2.0, 2.0, 7.0, 5.0)
        note("From").use { source ->
            val editor = editor(source)
            val page = source.note!!.pages.single()
            val audio = source.pageAssets / "test.m4a"
            fs.write(audio) { writeUtf8("recording") }
            val image = source.pageAssets / "test.png"
            val png = editor.panels.pages.export(listOf(page), true, { _, _ -> }, { false })!!.single()
            fs.copy(png, image)
            fs.deleteRecursively(png.parent!!)
            page.items += ImageItem(ImageData(image, 10, 10), box).apply { sync = SyncMark(7, 2) }
            page.items += AudioItem(AudioData(audio, "m4a", 300, byteArrayOf()), box, "A", 7, CgTextMeasurer)
            source.note!!.bookmarks += Bookmark(0, "start")
            assertTrue(editor.panels.pages.copy(listOf(page)))
        }
        note("To").use { to ->
            val editor = editor(to)
            val edits = editor.panels.pages
            val doc = to.note!!
            assertTrue(edits.canPaste)
            assertIs<Result.Done>(edits.paste(doc.pages.single()))
            val page = doc.pages.last()
            assertEquals(Bookmark(1, "start"), doc.bookmarks.single())
            assertTrue(edits.copy(listOf(doc.pages.first())))
            editor.replay(true); assertEquals(1, doc.pages.size)
            editor.replay(false); assertSame(page, doc.pages.last())
            assertEquals(LiteSave.Saved, to.save())
            open(to.path).use { saved ->
                val items = saved.note!!.pages.last().items
                assertEquals(SyncMark(7, 2), items.first().sync)
                assertTrue(fs.exists((items.first() as ImageItem).image.file))
                assertEquals("recording", fs.read((items.last() as AudioItem).audio.file) { readUtf8() })
            }
        }
    }

    @Test fun insertionKeepsPdfContentOrderThroughHistorySaveRecoveryAndPaste() = runBlocking {
        note("Annotated", pdf("Original")).use { session ->
            val doc = session.note!!
            val editor = editor(session)
            val edits = editor.panels.pages
            val first = doc.pages.single()
            editor.panels.add()
            val blank = doc.pages.last()
            val writing = assertNotNull(session.beginSave())
            PageImages(doc, false).use { painter ->
                assertContains(assertNotNull(painter.pageText(0)).text(), "Original")
                painter.page(0, 160)
                assertIs<Result.Done>(edits.insertPdf(first, pdf("Next", 300)))
                assertEquals(listOf(0, 1, null), doc.pages.map { it.pdfPage })
                assertSame(blank, doc.pages.last())
                assertContains(assertNotNull(painter.pageText(0)).text(), "Original")
                assertContains(assertNotNull(painter.pageText(1)).text(), "Next")
                painter.page(1, 160)
                assertFalse(edits.canResize(first))
                val second = doc.pages[1]
                editor.replay(true); assertEquals(listOf(first, blank), doc.pages)
                editor.replay(false); assertSame(second, doc.pages[1])
                assertContains(assertNotNull(painter.pageText(1)).text(), "Next")
            }
            assertEquals(LiteSave.Saved, writing.run())
            assertTrue(session.dirty)
            open(session.path).use { assertEquals(listOf(0, null), it.note!!.pages.map { p -> p.pdfPage }) }
            assertTrue(session.writeRecovery())
            assertIs<LiteOpen.Opened>(store.restore(store.pendingRecoveries().single())).session.use {
                assertEquals(listOf(0, 1, null), it.note!!.pages.map { p -> p.pdfPage })
            }
            assertEquals(LiteSave.Saved, session.save())
            open(session.path).use { reopened ->
                assertNotNull(IosPdfDocument.open(reopened.note!!.pdfFile!!)).use { pdf ->
                    assertEquals(listOf(PdfBookmark("Original", 0), PdfBookmark("Next", 1)), pdf.outline().map { it.value })
                    assertContains(assertNotNull(pdf.searchPageText(0)), "Original")
                    assertContains(assertNotNull(pdf.searchPageText(1)), "Next")
                    assertEquals(1, pdf.pageLinks(1).single().destPage)
                }
            }
            assertTrue(edits.copy(listOf(doc.pages[1])))
        }
        note("Target", pdf("Other")).use { session ->
            val editor = editor(session)
            val doc = session.note!!
            assertIs<Result.Done>(editor.panels.pages.paste(doc.pages.single()))
            assertEquals(listOf(0, 1), doc.pages.map { it.pdfPage })
            editor.replay(true); assertEquals(1, doc.pages.size)
            editor.replay(false); assertEquals(1, doc.pages.last().pdfPage)
            assertNotNull(IosPdfDocument.open(doc.pdfFile!!)).use { pdf ->
                assertContains(assertNotNull(pdf.searchPageText(0)), "Other")
                assertContains(assertNotNull(pdf.searchPageText(1)), "Next")
                assertEquals(1, pdf.pageLinks(1).single().destPage)
                assertEquals(listOf(PdfBookmark("Other", 0), PdfBookmark("Next", 1)), pdf.outline().map { it.value })
            }
        }
    }

    @Test fun extractPublishesAnIndependentSiblingBeforeRemovingAndExportUsesOriginalNumbers() = runBlocking {
        note("Source", pdf("Paper")).use { session ->
            val editor = editor(session)
            val doc = session.note!!
            val edits = editor.panels.pages
            val first = doc.pages.single()
            repeat(2) { editor.panels.add() }
            val last = doc.pages.last()
            doc.bookmarks += Bookmark(2, "last")
            val pages = listOf(last, first)
            val before = doc.pages.toList()
            val progress = mutableListOf<Pair<Int, Int>>()
            val pdf = assertNotNull(edits.export(pages, false, { n, total -> progress.add(n to total) }, { false })).single()
            try {
                assertEquals("Source.pdf", pdf.name)
                assertNotNull(IosPdfDocument.open(pdf)).use {
                    assertEquals(2, it.pageCount)
                    assertEquals(PdfBookmark("Paper", 0), it.outline().single().value)
                }
                assertEquals(listOf(0 to 2, 1 to 2, 2 to 2), progress)
            } finally { fs.deleteRecursively(pdf.parent!!) }
            val png = assertNotNull(edits.export(pages, true, { _, _ -> }, { false }))
            try {
                assertEquals(listOf("Source-p01.png", "Source-p03.png"), png.map { it.name })
                assertTrue(png.all { fs.read(it) { readInt() } == 0x89504e47.toInt() })
            } finally { fs.deleteRecursively(png.first().parent!!) }
            assertEquals(Result.Refused(Refusal.KEEP_ONE_PAGE), edits.extract(before, "All", true))
            assertEquals(Result.Refused(Refusal.EXTRACT_FAILED), edits.extract(pages, "../invalid", true))
            assertEquals(before, doc.pages)
            val copy = assertIs<Result.Done>(edits.extract(pages, "Source.XNOTE", false))
            assertEquals(folder / "Source_1.xnote", copy.path)
            assertEquals(before, doc.pages)
            val made = assertIs<Result.Done>(edits.extract(pages, "Source", true))
            assertEquals(folder / "Source_2.xnote", made.path)
            open(assertNotNull(made.path)).use { result ->
                val note = result.note!!
                assertNotEquals(session.documentId, result.documentId)
                assertEquals(listOf(0, null), note.pages.map { it.pdfPage })
                assertEquals(Bookmark(1, "last"), note.bookmarks.single())
                assertNotEquals(first.referenceIdentity.id, note.pages.first().referenceIdentity.id)
                assertNotNull(IosPdfDocument.open(note.pdfFile!!)).use {
                    assertEquals(PdfBookmark("Paper", 0), it.outline().single().value)
                }
            }
            assertEquals(1, doc.pages.size)
            editor.replay(true); assertEquals(before, doc.pages)
            editor.replay(false); assertEquals(1, doc.pages.size)
        }
    }

    @Test fun refusedAndCancelledWorkPreservesTheSourceAndAnEditDuringIoWins() = runBlocking {
        note("Untouched").use { session ->
            val editor = editor(session)
            val doc = session.note!!
            val edits = editor.panels.pages
            val first = doc.pages.single()
            val file = pdf("Incoming")
            val broken = root / "broken.pdf"
            fs.write(broken) { writeUtf8("broken") }
            val encrypted = root / "encrypted.pdf"
            val pdf = PDFDocument(NSURL.fileURLWithPath(file.toString()))
            assertTrue(pdf.writeToURL(NSURL.fileURLWithPath(encrypted.toString()), withOptions = mapOf(
                PDFDocumentOwnerPasswordOption to "owner", PDFDocumentUserPasswordOption to "secret",
            )))
            assertEquals(Result.Refused(Refusal.PDF_PASSWORD), edits.insertPdf(first, encrypted))
            assertEquals(Result.Refused(Refusal.PDF_FAILED), edits.insertPdf(first, broken))
            var cancel = false
            assertEquals(Result.Cancelled, edits.insertPdf(first, file, { n, _ -> cancel = n > 0 }, { cancel }))
            for (image in listOf(false, true)) {
                cancel = false
                assertNull(edits.export(listOf(first), image, { n, _ -> cancel = n > 0 }, { cancel }))
            }
            assertFalse(session.dirty)
            assertFalse(editor.canUndo)
            assertNull(doc.pdfFile)
            val reader = InkEditor(session, SaveWorker.Inline, readOnly = true) {}.panels.pages
            assertFalse(reader.duplicate(listOf(first)))
            assertEquals(Refusal.READ_ONLY, reader.refusal)
            assertEquals(Result.Refused(Refusal.READ_ONLY), reader.insertPdf(first, file))
            val pending = async(start = CoroutineStart.UNDISPATCHED) { edits.insertPdf(first, file) }
            editor.panels.add()
            assertEquals(Result.Refused(Refusal.CHANGED), pending.await())
            assertNull(doc.pdfFile)
            assertEquals(2, doc.pages.size)
            assertTrue(fs.list(session.pageAssets).isEmpty())
            assertIs<Result.Done>(edits.insertPdf(first, file))
            fs.delete(file)
            assertTrue(editor.hasPdf)
            editor.replay(true); assertFalse(editor.hasPdf)
            editor.replay(false); assertTrue(editor.hasPdf)
            assertTrue(fs.exists(assertNotNull(doc.pdfFile)))
        }
    }

    @Test fun changedSourceKeepsItsPagesAndTheCompletedExtraction() = runBlocking {
        note("Changing", pdf("Before")).use { session ->
            val editor = editor(session)
            val edits = editor.panels.pages
            val doc = session.note!!
            editor.panels.add()
            val first = doc.pages.first()
            val pending = async(start = CoroutineStart.UNDISPATCHED) { edits.extract(listOf(first), "Copy", true) }
            editor.panels.toggleBookmark(first)
            assertEquals(Result.Refused(Refusal.CHANGED), pending.await())
            assertSame(first, doc.pages.first())
            assertEquals(2, doc.pages.size)
            assertEquals(0, doc.bookmarks.single().page)
            open(folder / "Copy.xnote").use { copy ->
                assertEquals(1, copy.note!!.pages.size)
                assertTrue(copy.note!!.bookmarks.isEmpty())
            }
        }
    }

    @Test fun closingAWriterDuringPasteReleasesOnlyItsOwnFilesAndLeavesTheReferenceAlone() = runBlocking {
        note("Source", pdf("Selection")).use { session ->
            assertTrue(editor(session).panels.pages.copy(session.note!!.pages))
        }
        val writer = note("Writer", pdf("Base"))
        val editor = editor(writer)
        open(writer.path).use { reference ->
            val pending = async(start = CoroutineStart.UNDISPATCHED) {
                editor.panels.pages.paste(writer.note!!.pages.single())
            }
            PageClip.put(null)
            editor.releaseOwner()
            assertEquals(Result.Refused(Refusal.CHANGED), pending.await())
            assertFalse(fs.exists(writer.pageAssets))
            assertEquals(1, reference.note!!.pages.size)
            assertNotNull(IosPdfDocument.open(reference.note!!.pdfFile!!)).use { pdf ->
                assertContains(assertNotNull(pdf.searchPageText(0)), "Base")
            }
            assertTrue(reference.sourceIsCurrent())
        }
    }
}

internal fun testPagePdf(root: Path, name: String, width: Int = 216): Path {
    val stream = "BT /F1 12 Tf 15 75 Td ($name) Tj ET"
    val objects = listOf(
        "<< /Type /Catalog /Pages 2 0 R /Outlines 6 0 R >>",
        "<< /Type /Pages /Count 1 /Kids [3 0 R] >>",
        "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 $width 144] /Contents 4 0 R /Annots [8 0 R] /Resources << /Font << /F1 5 0 R >> >> >>",
        "<< /Length ${stream.length} >>\nstream\n$stream\nendstream",
        "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
        "<< /Type /Outlines /First 7 0 R /Last 7 0 R /Count 1 >>",
        "<< /Title ($name) /Parent 6 0 R /Dest [3 0 R /XYZ 0 144 0] >>",
        "<< /Type /Annot /Subtype /Link /Rect [10 10 50 20] /A << /S /GoTo /D [3 0 R /Fit] >> >>",
    )
    val body = buildString {
        append("%PDF-1.4\n")
        val offsets = objects.mapIndexed { i, obj -> length.also { append("${i + 1} 0 obj\n$obj\nendobj\n") } }
        val start = length
        append("xref\n0 9\n0000000000 65535 f \n")
        offsets.forEach { append("${it.toString().padStart(10, '0')} 00000 n \n") }
        append("trailer\n<< /Size 9 /Root 1 0 R >>\nstartxref\n$start\n%%EOF\n")
    }
    return (root / "$name.pdf").also { KFiles.system.write(it) { writeUtf8(body) } }
}
