package com.xnotes.iosapp.home

import com.xnotes.format.ZipTail
import com.xnotes.iosapp.store
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.kio.openRead
import com.xnotes.storage.ios.IosStorageLocations
import com.xnotes.storage.lite.LiteKind
import com.xnotes.storage.lite.LiteOpen
import kotlinx.coroutines.runBlocking
import okio.Path
import okio.buffer
import kotlin.test.*

class PdfBatchTest {
    private val fs = KFiles.system
    private val folder = (IosStorageLocations.documents / "batch-${Uuids.random()}").also(fs::createDirectories)
    private val outputs = mutableListOf<Path>()

    @AfterTest fun clean() {
        fs.deleteRecursively(folder)
        outputs.forEach { fs.deleteRecursively(it) }
    }

    private fun create(name: String, inDir: Path = folder, kind: LiteKind = LiteKind.NOTE): Path {
        fs.createDirectories(inDir)
        return assertIs<LiteOpen.Opened>(store.create(inDir, name, kind)).session.use { it.path }
    }

    private fun output(result: PdfBatch.Result, written: Int, found: Int): Path {
        val file = assertNotNull(result.file)
        val directory = assertNotNull(file.parent)
        assertEquals(KFiles.tempDirectory(), directory.parent)
        outputs.add(directory)
        assertEquals(listOf(file), fs.list(directory))
        assertEquals(written, result.written)
        assertEquals(found, result.found)
        assertFalse(result.cancelled)
        return file
    }

    private fun paths(file: Path): List<String> = openRead(file).use { input ->
        assertTrue(file.name.endsWith(".zip"))
        assertNotNull(ZipTail.read(input)).entries.map { entry ->
            if (!entry.name.endsWith('/')) {
                assertEquals(0, entry.method)
                assertEquals("%PDF-", ZipTail.readEntry(input, entry) { it.buffer().readUtf8(5) })
            }
            entry.name
        }
    }

    private fun scratch() = fs.list(KFiles.tempDirectory()).filter { it.name.startsWith("pdf-batch-") }

    @Test fun oneDocumentIsAPlainPdf() = runBlocking {
        val original = create("课堂")
        val progress = mutableListOf<Int>()
        val result = PdfBatch.export(listOf(original), false, { done, total, name ->
            assertEquals(original.name, name)
            assertEquals(1, total)
            progress.add(done)
        }, { false })
        val file = output(result, 1, 1)
        assertEquals("课堂.pdf", file.name)
        assertEquals("%PDF-", fs.read(file) { readUtf8(5) })
        assertEquals(listOf(0, 1), progress)
    }

    @Test fun recursiveSelectionUsesAndroidNamesAndExportsEachSourceOnce() = runBlocking {
        val dir = folder / "Class"
        val child = create("Read", dir)
        create("Read", dir, LiteKind.CANVAS)
        create("Book", dir / "Topic")
        val other = create("Read")
        fs.createDirectory(dir / "Empty")
        fs.write(dir / "other.pdf") { writeUtf8("ignored") }
        fs.write(dir / ".hidden.xnote") { writeUtf8("ignored") }
        fs.createSymlink(dir / "loop", dir)
        val result = PdfBatch.export(listOf(child, other, dir, dir), false, { _, _, _ -> }, { false })
        assertEquals(listOf("Class/", "Class/Empty/", "Class/Topic/", "Class/Topic/Book.pdf",
            "Class/Read.pdf", "Class/Read (2).pdf", "Read.pdf"), paths(output(result, 4, 4)))
    }

    @Test fun oneBadDocumentDoesNotBreakTheOtherPdfs() = runBlocking {
        val bad = folder / "Bad.xnote"
        fs.write(bad) { writeUtf8("broken") }
        val a = create("A")
        val c = create("C", kind = LiteKind.CANVAS)
        val result = PdfBatch.export(listOf(a, bad, c), false, { _, _, _ -> }, { false })
        assertEquals(listOf("A.pdf", "C.pdf"), paths(output(result, 2, 3)))
        val before = scratch()
        val failed = PdfBatch.export(listOf(bad), false, { _, _, _ -> }, { false })
        assertNull(failed.file)
        assertEquals(0, failed.written)
        assertEquals(1, failed.found)
        assertFalse(failed.cancelled)
        assertEquals(before, scratch())
    }

    @Test fun cancelAfterOnePdfDiscardsEvenAnAlreadyStartedArchive() = runBlocking {
        val picked = listOf(create("A"), create("B"))
        val before = scratch()
        var stop = false
        val result = PdfBatch.export(picked, false, { done, _, _ -> if (done == 1) stop = true }, { stop })
        assertTrue(result.cancelled)
        assertEquals(2, result.found)
        assertEquals(0, result.written)
        assertNull(result.file)
        assertEquals(before, scratch())
        assertTrue(PdfBatch.export(picked, false, { _, _, _ -> }, { true }).cancelled)
        assertEquals(before, scratch())
    }
}
