@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.xnotes.iosapp.home

import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.*
import com.xnotes.core.pdf.TextQuad
import com.xnotes.core.stroke.Sample
import com.xnotes.core.text.FlowTable
import com.xnotes.core.text.Paragraph
import com.xnotes.core.text.Run
import com.xnotes.core.tools.Tool
import com.xnotes.core.tools.ToolDefaults
import com.xnotes.format.BundleIdentity
import com.xnotes.format.BundleMigration
import com.xnotes.format.DocumentCodec
import com.xnotes.iosapp.ActiveDocuments
import com.xnotes.iosapp.PagePdf
import com.xnotes.iosapp.home.NoteMerge.Reason
import com.xnotes.iosapp.home.NoteMerge.Result
import com.xnotes.iosapp.store
import com.xnotes.iosapp.testPagePdf
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.platform.ios.*
import com.xnotes.storage.ios.IosStorageLocations
import com.xnotes.storage.lite.LiteOpen
import kotlinx.coroutines.*
import okio.Path
import platform.Foundation.NSURL
import platform.Foundation.writeToFile
import platform.PDFKit.*
import platform.UIKit.UIImagePNGRepresentation
import kotlin.test.*

class NoteMergeTest {
    private val fs = KFiles.system
    private val folder = (IosStorageLocations.documents / "merge-${Uuids.random()}").also(fs::createDirectories)
    private val codec = DocumentCodec(CgImageCodec, CgTextMeasurer)

    @AfterTest fun clean() { fs.deleteRecursively(folder) }

    private fun save(name: String, doc: Document = Document.blank()): Path {
        val file = folder / "$name.xnote"
        fs.createDirectories(file.parent!!)
        doc.enableReferenceAnchors()
        fs.write(file) { codec.write(doc, this, embedPdf = !doc.identity.externalPdf) }
        return file
    }

    private fun open(path: Path) = assertIs<LiteOpen.Opened>(store.open(path)).session

    private fun scratch() = fs.list(IosStorageLocations.`private`).filter {
        it.name.startsWith("assets-") || it.name.startsWith("extract-") || it.name.endsWith(".tmp")
    }

    private suspend fun merge(paths: List<Path>, name: String = "joined", cancel: () -> Boolean = { false }): Result {
        val files = paths.distinct().associateWith { BundleMigration.hash(it) }
        val before = scratch()
        val result = NoteMerge.merge(paths, name, cancel)
        for ((source, hash) in files) assertEquals(hash, BundleMigration.hash(source))
        assertEquals(before, scratch())
        return result
    }

    private fun paragraph(text: String) = Paragraph(mutableListOf(Run(text)))

    @Test fun firstNoteKeepsItsSettingsAndOtherPagesKeepTheirPaperAndFlow() = runBlocking {
        val first = Document.blankPixels(width = 400.0, height = 600.0).apply {
            style = PageStyle(pageColor = Rgba(50, 50, 50), template = "grid", spacing = 50.0)
            margins = PageMargins(left = 0.25)
            newPageSize = PageSizeChoice(PageSize.A5)
            created = 1000
            flow.defaultSizePt = 14.0
            flow.paragraphs += paragraph("one")
            bookmarks += Bookmark(0, "top")
        }
        val next = Document.blankPixels(count = 3, width = 900.0, height = 500.0).apply {
            pages.first().cover = true
            pages.first().style = PageStyle(pageColor = Rgba(122, 122, 122))
            style = PageStyle(template = "paper", patternColor = Rgba(32, 32, 32))
            templates = mapOf("paper" to """{"xtemplate":1,"name":"Paper","items":[]}""")
            margins = PageMargins(right = 0.125)
            flow.defaultSizePt = 20.0
            flow.paragraphs += paragraph("two")
            flow.paragraphs += paragraph("cell").apply { table = FlowTable(listOf(1.0)); cellStart = true }
            flow.paragraphs += paragraph("end").apply { breakBefore = true; breakToPage = 2 }
            bookmarks += Bookmark(2, "last")
        }
        val a = save("Folder/Book", first)
        val b = save("Other", next)
        val made = assertIs<Result.Made>(merge(listOf(a, b), " Book.XNOTE ")).path
        assertEquals(folder / "Folder/Book_1.xnote", made)
        open(made).use { session ->
            val doc = session.note!!
            assertTrue(session.documentId !in listOf(first, next).map { it.identity.documentId })
            assertTrue(assertNotNull(doc.created) > 1000)
            assertEquals(first.style, doc.style)
            assertEquals(first.margins, doc.margins)
            assertEquals(first.newPageSize, doc.newPageSize)
            assertEquals(14.0, doc.flow.defaultSizePt)
            assertEquals(listOf(400.0, 900.0, 900.0, 900.0), doc.pages.map { it.width })
            assertEquals(listOf(600.0, 500.0, 500.0, 500.0), doc.pages.map { it.height })
            assertEquals(next.templates, doc.templates)
            assertFalse(doc.pages[1].cover)
            assertEquals(next.pages[0].style.pageColor, doc.pages[1].resolvedPageColor(doc, null))
            assertEquals(Rgba(255, 255, 255), doc.pages[2].resolvedPageColor(doc, null))
            assertEquals("paper", doc.pages[2].resolvedTemplate(doc))
            assertEquals(next.style.patternColor, doc.pages[2].resolvedPatternColor(doc))
            assertEquals(0.0, doc.pages[2].insets(doc).left)
            assertEquals(112.5, doc.pages[2].insets(doc).right)
            assertEquals(listOf(Bookmark(0, "top"), Bookmark(3, "last")), doc.bookmarks)
            val paragraphs = doc.flow.paragraphs
            assertEquals(listOf("one", "two", "cell", "end"), paragraphs.map { it.plainText() })
            assertEquals(2, paragraphs[1].breakToPage)
            assertEquals(20.0, paragraphs[1].runs.single().style.sizePt)
            assertEquals(1, paragraphs[2].table?.cols)
            assertEquals(3, paragraphs[3].breakToPage)
            assertNull(doc.pdfFile)
        }
    }

    @Test fun repeatedNoteBringsItsOwnRecordingStrokeImageLayersAndPageIds() = runBlocking {
        val audio = folder / "take.m4a"
        fs.write(audio) { writeUtf8("audio") }
        val image = folder / "picture.png"
        val surface = CgSurfaceFactory.create(12, 8)
        try {
            surface.fill(Rgba(250, 250, 250))
            assertTrue(UIImagePNGRepresentation(surface.image())!!.writeToFile(image.toString(), atomically = true))
        } finally { surface.recycle() }
        val doc = Document.blank(2)
        val box = Rect(2.0, 2.0, 300.0, 50.0)
        doc.pages.first().items += AudioItem(AudioData(audio, "m4a", 300, byteArrayOf()), box, "take", 7, CgTextMeasurer)
        val samples = listOf(Sample(1.0, 2.0, 0.5), Sample(3.0, 9.0, 0.75))
        doc.pages.last().apply {
            val layer = layers.create("ink")
            items += Stroke(Tool.PEN, ToolDefaults.configFor(Tool.PEN), samples).apply { sync = SyncMark(7, 40) }
            items += ImageItem(ImageData(image, 12, 8), box)
            layers.update(layer.id) { it.copy(locked = true, visible = false) }
        }
        val path = save("Take", doc)
        val made = assertIs<Result.Made>(merge(listOf(path, path))).path
        open(made).use { session ->
            val result = session.note!!
            val pages = result.pages
            assertTrue(result.hasReferenceAnchors)
            assertEquals(4, pages.mapNotNull { it.referenceIdentity.id }.distinct().size)
            assertTrue(pages.none { p -> doc.pages.any { it.referenceIdentity.id == p.referenceIdentity.id } })
            for ((index, rid) in listOf(7, 8).withIndex()) {
                val pill = assertIs<AudioItem>(pages[index * 2].items.single())
                assertEquals(rid, pill.rid)
                assertEquals("audio", fs.read(pill.audio.file) { readUtf8() })
                val page = pages[index * 2 + 1]
                assertEquals(doc.pages.last().layers.entries, page.layers.entries)
                assertEquals(doc.pages.last().layers.activeId, page.layers.activeId)
                val ink = assertIs<Stroke>(page.items.first())
                assertEquals(SyncMark(rid, 40), ink.sync)
                assertEquals(samples, ink.samples)
                assertEquals(page.layers.activeId, ink.layerId)
                val picture = assertIs<ImageItem>(page.items.last())
                assertEquals(BundleMigration.hash(image), BundleMigration.hash(picture.image.file))
            }
        }
    }

    private fun annotated(name: String, pdf: Path) = Document.blank().apply {
        pdfFile = pdf
        pages.single().pdfPage = 0
        pages.single().markups = listOf(TextMarkup(TextMarkup.newId(), MarkupType.HIGHLIGHT, Rgba(200, 200, 0),
            0.5, listOf(TextQuad(15f, 55f, 52f, 69f, 0)), name, "note-$name", 1000, 1000))
    }

    @Test fun pdfOrderMarkupsLinksAndOutlinesAcrossPlainAndAnnotatedNotes() = runBlocking {
        val a = save("Alpha", annotated("Alpha", testPagePdf(folder, "Alpha")))
        val b = save("Beta", annotated("Beta", testPagePdf(folder, "Beta", 300)))
        val blank = save("Plain")
        val names = mapOf(a to "Alpha", b to "Beta")
        for (sources in listOf(listOf(a, blank), listOf(blank, b), listOf(a, b), listOf(b, blank, a), listOf(a, a))) {
            val made = assertIs<Result.Made>(merge(sources)).path
            open(made).use { session ->
                val doc = session.note!!
                val order = sources.mapNotNull { names[it] }
                assertNotNull(IosPdfDocument.open(assertNotNull(doc.pdfFile))).use { pdf ->
                    assertEquals(order.size, pdf.pageCount)
                    assertEquals(order.mapIndexed { i, text -> PdfBookmark(text, i) }, pdf.outline().map { it.value })
                    for ((i, text) in order.withIndex()) {
                        assertContains(assertNotNull(pdf.searchPageText(i)), text)
                        assertEquals(i, pdf.pageLinks(i).single().destPage)
                    }
                }
                assertEquals(sources.size, doc.pages.size)
                var index = 0
                for ((i, source) in sources.withIndex()) {
                    val text = names[source]
                    assertEquals(if (text == null) null else index++, doc.pages[i].pdfPage)
                    assertEquals(text?.let { "note-$it" }, doc.pages[i].markups.singleOrNull()?.note)
                }
            }
        }
    }

    @Test fun threePdfsRespectReorderedAndRepeatedBackgroundPages() = runBlocking {
        val first = save("First", annotated("first", testPagePdf(folder, "First")))
        val two = PagePdf.join(testPagePdf(folder, "A"), testPagePdf(folder, "B"), null, folder / "AB.pdf", {})
        val middle = save("Middle", annotated("middle", two.file).apply {
            pages.single().pdfPage = 1
            pages += Page(400.0, 600.0, pdfPage = 0)
            pages += Page(600.0, 400.0, pdfPage = 1, pdfTurn = 1)
        })
        val last = save("Last", annotated("last", testPagePdf(folder, "Last")))
        val paths = listOf(first, middle, last)
        val before = fs.list(folder)
        assertSame(Result.Cancelled, merge(paths) {
            scratch().filter { it.name.startsWith("assets-") }.any { dir ->
                fs.list(dir).any { it.name.endsWith(".pdf") && Uuids.isValid(it.name.removeSuffix(".pdf")) }
            }
        })
        assertEquals(before, fs.list(folder))
        open(assertIs<Result.Made>(merge(paths)).path).use { session ->
            val doc = session.note!!
            assertEquals(listOf(0, 1, 2, 1, 3), doc.pages.map { it.pdfPage })
            assertEquals(1, doc.pages[3].pdfTurn)
            assertNotNull(IosPdfDocument.open(doc.pdfFile!!)).use { pdf ->
                assertEquals(4, pdf.pageCount)
                for ((i, name) in listOf("First", "B", "A", "Last").withIndex()) {
                    assertEquals(name, pdf.searchPageText(i)?.trim())
                    assertEquals(i, pdf.pageLinks(i).single().destPage)
                }
            }
        }
    }

    @Test fun externalPdfOnlyUsesMatchingBytesAndResultIsSelfContained() = runBlocking {
        val file = testPagePdf(folder, "External")
        val hash = BundleMigration.hash(file)
        val ref = save("Reference", annotated("ref", file).apply {
            identity = BundleIdentity(pdfResource = hash, externalPdf = true)
        })
        val plain = save("Plain")
        val portable = save("Portable", annotated("portable", file))
        assertEquals(Reason.UNREADABLE, assertIs<Result.Failed>(merge(listOf(ref, plain))).reason)
        val made = assertIs<Result.Made>(merge(listOf(ref, portable))).path
        open(made).use {
            assertFalse(it.note!!.identity.externalPdf)
            assertNotNull(IosPdfDocument.open(it.note!!.pdfFile!!)).use { pdf -> assertEquals(2, pdf.pageCount) }
        }
        val managed = originalPdf(hash)
        val parent = managed.parent!!
        val existed = fs.exists(parent)
        fs.createDirectories(parent)
        fs.sink(managed, mustCreate = true).close()
        val single = try {
            fs.copy(testPagePdf(folder, "Wrong"), managed)
            assertEquals(Reason.UNREADABLE, assertIs<Result.Failed>(merge(listOf(ref, plain))).reason)
            fs.copy(file, managed)
            assertEquals(1, PageStrip.load(ref, 2, 100).size)
            val path = assertIs<Result.Made>(merge(listOf(ref, plain))).path
            assertEquals(hash, BundleMigration.hash(managed))
            path
        } finally {
            fs.delete(managed)
            if (!existed && fs.list(parent).isEmpty()) fs.delete(parent)
        }
        open(single).use { assertEquals(hash, BundleMigration.hash(it.note!!.pdfFile!!)) }
    }

    @Test fun cancellationCorruptionPasswordAndWriteFailureLeaveNoOutput() = runBlocking {
        val path = save("Plain")
        val pdf = testPagePdf(folder, "Locked")
        val locked = folder / "encrypted.pdf"
        assertTrue(PDFDocument(NSURL.fileURLWithPath(pdf.toString())).writeToURL(NSURL.fileURLWithPath(locked.toString()),
            withOptions = mapOf(PDFDocumentOwnerPasswordOption to "owner", PDFDocumentUserPasswordOption to "secret")))
        val encrypted = save("Secret", annotated("locked", locked))
        val broken = folder / "corrupt.xnote"
        fs.write(broken) { writeUtf8("broken") }
        val before = fs.list(folder)
        val paths = listOf(path, path)
        assertFailsWith<IllegalArgumentException> { NoteMerge.merge(listOf(path), "x") { false } }
        assertSame(Result.Cancelled, merge(paths) { true })
        assertSame(Result.Cancelled, merge(paths) { scratch().any { it.name.startsWith("extract-") } })
        assertEquals(Reason.WRITE, assertIs<Result.Failed>(merge(paths, "../escape")).reason)
        for (bad in listOf(encrypted, broken)) {
            assertEquals(Reason.UNREADABLE, assertIs<Result.Failed>(merge(listOf(path, bad))).reason)
            assertEquals(Reason.UNREADABLE, assertIs<Result.Failed>(merge(listOf(bad, path))).reason)
        }
        assertEquals(before, fs.list(folder))
    }

    @Test fun busyAndPendingRecoveryBlockEitherSource() = runBlocking {
        val a = save("A")
        val b = save("B")
        ActiveDocuments.acquire("test", b).use {
            assertEquals(Reason.BUSY, assertIs<Result.Failed>(merge(listOf(a, b))).reason)
        }
        open(a).use { session ->
            session.markEdited()
            assertTrue(session.writeRecovery())
            val recovery = store.pendingRecoveries().single { it.original == a }
            try {
                assertEquals(Reason.PENDING_RECOVERY, assertIs<Result.Failed>(merge(listOf(b, a))).reason)
                assertTrue(fs.exists(recovery.record))
            } finally { store.discard(recovery) }
        }
        assertEquals(setOf(a, b), fs.list(folder).toSet())
    }

    @Test fun stripRespectsPaperCropOrderLimitAndCancellation() = runBlocking {
        val paper = Rgba(100, 130, 160)
        val doc = Document.blankPixels(width = 250.0, height = 500.0).apply {
            style = PageStyle(pageColor = paper)
            pages += Page(400.0, 200.0, margins = PageMargins(right = 0.25))
            pages += Page(200.0, 200.0)
        }
        val path = save("Strip", doc)
        val before = scratch()
        val hash = BundleMigration.hash(path)
        val images = PageStrip.load(path, 2, 100)
        assertEquals(listOf(50, 250), images.map { it.width })
        assertEquals(listOf(100, 100), images.map { it.height })
        val pixels = IntArray(50 * 100)
        images.first().readPixels(pixels)
        assertTrue(pixels.all { it == paper.toArgb() })
        assertEquals(3, PageStrip.load(path, 10, 40).size)
        assertTrue(PageStrip.load(path, 0, 100).isEmpty())
        val broken = folder / "broken.xnote"
        fs.write(broken) { writeUtf8("broken") }
        assertTrue(PageStrip.load(broken, 3, 100).isEmpty())
        HomeThumbs.reader.lock()
        try {
            val job = async(start = CoroutineStart.UNDISPATCHED) { PageStrip.load(path, 3, 100) }
            job.cancelAndJoin()
            assertTrue(job.isCancelled)
        } finally { HomeThumbs.reader.unlock() }
        assertEquals(hash, BundleMigration.hash(path))
        assertEquals(before, scratch())
    }
}
