package com.xnotes.iosapp

import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.nativelibs.Docx
import com.xnotes.nativelibs.Pdfium
import com.xnotes.platform.ios.CgImageCodec
import com.xnotes.platform.ios.CgTextMeasurer
import com.xnotes.storage.lite.LiteOpen
import com.xnotes.storage.lite.LiteStore
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toPath
import okio.use
import platform.Foundation.NSBundle
import kotlin.test.*

class FixedPageImportTest {
    private val fs = KFiles.system
    private val root = KFiles.tempDirectory() / Uuids.random()
    private val docs = root / "Documents"
    private val cache = root / "Cache"
    private val source = root / "双语.DOCX"
    private val pdf = root / "双语.pdf"
    private val fixture get() = checkNotNull(NSBundle.mainBundle.pathForResource("imports", ofType = null)).toPath() / "mixed.docx"
    private lateinit var library: LiteStore

    @BeforeTest fun setup() {
        fs.createDirectories(docs)
        fs.createDirectories(cache)
        fs.copy(fixture, source)
        library = LiteStore(fs, docs, root / "Private", CgImageCodec, CgTextMeasurer)
    }

    @AfterTest fun clean() = fs.deleteRecursively(root)

    @Test fun renderedPagesRetainSearchableMultilingualTextAndInput() {
        assertTrue(Docx.convert(source.toString(), pdf.toString()))
        assertFalse(Docx.convert(source.toString(), pdf.toString()))
        assertNotNull(Pdfium.openFile(pdf.toString())).use { doc ->
            assertEquals(2, doc.pageCount)
            fun text(page: Int) = assertNotNull(doc.pageText(page)).codepoints.joinToString("") { it.toChar().toString() }
            assertContains(text(0), "中文排版测试")
            assertContains(text(0), "Missing")
            assertContains(text(1), "第二页")
        }
        assertContentEquals(fs.read(fixture) { readByteArray() }, fs.read(source) { readByteArray() })
    }

    @Test fun noteSurvivesRemovalOfOriginalAndConversionScratch() {
        val opened = assertNotNull(library.importFixedPage(docs, "Renamed", source, cache))
        val path = opened.session.path
        val id = opened.session.documentId
        opened.session.close()
        assertEquals(docs / "Renamed.xnote", path)
        assertTrue(fs.list(cache).isEmpty())
        fs.delete(source)
        assertIs<LiteOpen.Opened>(library.open(path)).session.use { reopened ->
            assertEquals(id, reopened.documentId)
            assertEquals(listOf(0, 1), reopened.note!!.pages.map { it.pdfPage })
            assertTrue(reopened.note!!.hasPdf)
        }
    }

    @Test fun cleansNamesAndRecreatesAPurgedCacheDirectory() {
        assertEquals("draft", (root / " .draft.docx").importStem())
        assertEquals("a_b", (root / "a\tb.pdf").importStem())
        assertEquals(text("untitled"), (root / "..docx").importStem())
        fs.deleteRecursively(cache)
        assertNotNull(library.importFixedPage(docs, "Recovered", source, cache)).session.close()
        assertTrue(fs.list(cache).isEmpty())
    }

    @Test fun incomingFilesInsideAndOutsideDocumentsProduceIndependentNotes() {
        val hidden = docs / ".draft.docx"
        fs.copy(source, hidden)
        fun receive(path: okio.Path) = SceneUrlOpener.resolveIncomingUrl(
            platform.Foundation.NSURL.fileURLWithPath(path.toString()), docs, docs, library)
        assertNotNull(receive(hidden).second).session.use { assertEquals(docs / "draft.xnote", it.path) }
        assertNotNull(receive(source).second).session.use { assertEquals(docs / "双语.xnote", it.path) }
        assertContentEquals(fs.read(source) { readByteArray() }, fs.read(hidden) { readByteArray() })
        val broken = root / "broken.docx"
        fs.write(broken) { writeUtf8("invalid") }
        assertNull(receive(broken).first)
        assertEquals("invalid", fs.read(broken) { readUtf8() })
    }

    @Test fun sharedPdfWithTemporaryNameRequiresValidContent() {
        val shared = root / "微信 资料.tmp"
        fun receive() = SceneUrlOpener.resolveIncomingUrl(
            platform.Foundation.NSURL.fileURLWithPath(shared.toString()), docs, docs, library)
        fs.write(shared) { writeUtf8("unrelated") }
        assertNull(receive().first)
        assertTrue(fs.list(docs).isEmpty())
        assertTrue(Docx.convert(source.toString(), pdf.toString()))
        fs.copy(pdf, shared)
        assertNotNull(receive().second).session.use {
            assertEquals(docs / "微信 资料.xnote", it.path)
            assertTrue(it.note!!.hasPdf)
        }
        assertContentEquals(fs.read(pdf) { readByteArray() }, fs.read(shared) { readByteArray() })
    }

    @Test fun oversizedAndSymbolicInputsAreRefusedWithoutOutput() {
        val large = root / "large.docx"
        fs.openReadWrite(large).use { it.resize(128L * 1024 * 1024 + 1) }
        assertFalse(Docx.convert(large.toString(), pdf.toString()))
        val link = root / "link.docx"
        fs.createSymlink(link, source)
        assertFalse(Docx.convert(link.toString(), pdf.toString()))
        assertFalse(fs.exists(pdf))
        assertTrue(fs.exists(source))
    }

    @Test fun mixedBatchKeepsSuccessesNamesFailuresAndStopsBeforeNextItem() {
        assertTrue(Docx.convert(source.toString(), pdf.toString()))
        val broken = root / "broken.docx"
        fs.write(broken) { writeUtf8("not a document") }
        val result = runBlocking {
            library.importBatch(docs, listOf(source, broken, pdf, source), cache) { index, _ -> index < 3 }
        }
        assertEquals(ImportResult(2, listOf("broken.docx"), 1), result)
        assertEquals(setOf("双语.xnote", "双语 (2).xnote"), fs.list(docs).map { it.name }.toSet())
        assertNull(library.importFixedPage(docs, "Bad", broken, cache))
        assertNull(library.importFixedPage(root / "missing", "Bad", source, cache))
        assertTrue(fs.list(cache).isEmpty())
        assertEquals("not a document", fs.read(broken) { readUtf8() })
    }
}
