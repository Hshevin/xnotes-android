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

    @Test fun mixedBatchKeepsSuccessesNamesFailuresAndStopsBeforeNextItem() {
        assertTrue(Docx.convert(source.toString(), pdf.toString()))
        val broken = root / "broken.docx"
        fs.write(broken) { writeUtf8("not a document") }
        val result = runBlocking {
            library.importBatch(docs, listOf(source, broken, pdf, source)) { index, _ -> index < 3 }
        }
        assertEquals(ImportResult(2, listOf("broken.docx"), 1), result)
        assertEquals(setOf("双语.xnote", "双语 (2).xnote"), fs.list(docs).map { it.name }.toSet())
        assertNull(library.importFixedPage(docs, "Bad", broken, cache))
        assertNull(library.importFixedPage(root / "missing", "Bad", source, cache))
        assertTrue(fs.list(cache).isEmpty())
        assertEquals("not a document", fs.read(broken) { readUtf8() })
    }
}
