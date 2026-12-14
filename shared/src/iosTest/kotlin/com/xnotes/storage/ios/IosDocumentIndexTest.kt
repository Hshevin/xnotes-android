package com.xnotes.storage.ios

import com.xnotes.core.FakeImageCodec
import com.xnotes.core.FakeTextMeasurer
import com.xnotes.format.*
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.map.SourceKind
import com.xnotes.map.SourceRef
import com.xnotes.map.source.*
import com.xnotes.storage.lite.LiteStore
import okio.*
import kotlin.test.*

class IosDocumentIndexTest {
    private val root = KFiles.tempDirectory() / Uuids.random()
    private val docs = root / "Documents"
    private val fs = KFiles.system
    private val cache = root / "index.json"
    private val file = docs / "Book.xnote"
    private val id = BundleIdentity()
    private val ink = """{"samples":[[0.00001000, 3,0.75],[2,4,1.00000]]}"""
    private val manifest = """{"format":"xnote","version":1,"pages":[{"items":[$ink]},{"items":[]}]}"""
    private val pdf = byteArrayOf(0, 1, -1, 7)

    @BeforeTest fun create() {
        fs.createDirectories(docs)
        writeBook()
    }
    private fun writeBook(identity: BundleIdentity = id) {
        bundleWriter(fs.sink(file)).use {
            it.putDeflated(BundleIdentity.ENTRY, encodeIdentity(identity))
            it.putDeflated("manifest.json", manifest.encodeToByteArray())
            it.putDeflated(BundlePdf.ENTRY, pdf)
        }
    }
    @AfterTest fun clean() = fs.deleteRecursively(root)

    @Test fun duplicatesExcludeSelfRemovedUnreadableAndRekeyedFiles() {
        val index = IosDocumentIndex(fs, docs, cache)
        val copy = docs / "Other" / "Book.xnote"
        fs.createDirectories(copy.parent!!)
        fs.copy(file, copy)
        val third = docs / "Third.xnote"
        fs.copy(file, third)
        assertEquals(listOf(copy, third), index.duplicates(file))
        fs.write(third) { writeUtf8("not a bundle") }
        assertEquals(listOf(copy), index.duplicates(file))
        fs.delete(third)
        assertEquals(listOf(file), index.duplicates(copy))
        val store = LiteStore(fs, docs, root / "private", FakeImageCodec(), FakeTextMeasurer())
        assertTrue(store.makeIndependent(copy))
        assertTrue(index.duplicates(file).isEmpty())
        assertTrue(index.duplicates(copy).isEmpty())
        fs.delete(file)
        assertTrue(index.duplicates(file).isEmpty())
    }

    @Test fun cacheSurvivesReopenAndTracksMovesTrashAndIdentityChanges() {
        var opens = 0
        val counting = object : ForwardingFileSystem(fs) {
            override fun openReadOnly(file: Path): FileHandle {
                opens++
                return super.openReadOnly(file)
            }
        }
        fun index() = IosDocumentIndex(counting, docs, cache)
        fs.write(cache) { writeUtf8("broken cache") }
        assertEquals(file, index().pathFor(id.documentId))
        assertTrue(opens > 0)
        opens = 0
        val current = index()
        assertEquals(listOf(file.toString()), current.locations(id.documentId))
        assertEquals(file, current.pathFor(id.documentId))
        assertEquals(0, opens)
        val folder = docs / "Library"
        fs.createDirectory(folder)
        val moved = folder / "Renamed.xnote"
        fs.atomicMove(file, moved)
        fs.createSymlink(docs / "link.xnote", moved)
        fs.createSymlink(docs / "shortcut", folder)
        assertEquals(listOf(moved.toString()), current.locations(id.documentId))
        assertEquals(moved, current.pathFor(id.documentId))
        assertNull(current.read((docs / "shortcut" / moved.name).toString()))
        val trash = docs / ".xnote" / "trash"
        fs.createDirectories(trash)
        fs.atomicMove(moved, trash / moved.name)
        assertTrue(current.locations(id.documentId).isEmpty())
        assertNull(current.pathFor(id.documentId))
        assertNull(current.read((trash / moved.name).toString()))
        writeBook()
        assertEquals(file, current.pathFor(id.documentId))
        val replacement = BundleIdentity()
        writeBook(replacement)
        assertNull(current.pathFor(id.documentId))
        assertEquals(file, current.pathFor(replacement.documentId))
    }

    @Test fun upgradeRefusesDamagedPdfWithoutReplacingOriginal() {
        val zip = fs.read(file) { readByteArray() }
        // Corrupt the PDF's expected CRC in the central directory, leaving the manifest readable.
        val entry = com.xnotes.kio.openRead(file).use { handle ->
            requireNotNull(ZipTail.read(handle)).entries.single { it.name == BundlePdf.ENTRY }
        }
        val record = (0..zip.size - entry.record.size).single { at ->
            entry.record.indices.all { zip[at + it] == entry.record[it] }
        }
        zip[record + 16] = (zip[record + 16].toInt() xor 1).toByte()
        fs.write(file) { write(zip) }
        val store = LiteStore(fs, docs, root / "private", FakeImageCodec(), FakeTextMeasurer())
        assertFalse(store.enablePageIds(file))
        assertContentEquals(zip, fs.read(file) { readByteArray() })
    }

    @Test fun coordinatedUpgradeRetainsPayloadAndResolvesPermanentPages() {
        val store = LiteStore(fs, docs, root / "private", FakeImageCodec(), FakeTextMeasurer())
        val index = IosDocumentIndex(fs, docs, cache)
        assertNull(assertNotNull(index.read(file.toString())).pageIds)
        assertTrue(store.enablePageIds(file))
        val pages = assertNotNull(index.read(file.toString())?.pageIds)
        assertEquals(2, pages.size)
        bundleDirectory(file).use { zip ->
            assertContentEquals(pdf, zip.open(BundlePdf.ENTRY).buffer().use { it.readByteArray() })
            val upgraded = zip.open("manifest.json").buffer().use { it.readUtf8() }
            assertEquals(manifest, pages.fold(upgraded) { text, page -> text.replace(",\"reference_id\":\"$page\"", "") })
        }
        val resolver = SourceResolver(index)
        val ref = SourceRef("r", SourceKind.NOTE_PAGE, id.documentId, pages.last(), "")
        assertEquals(SourceStatus.Ready(file.toString(), "Book", 2), resolver.resolve(ref))
        assertEquals(SourceStatus.PageDeleted(file.toString(), "Book"), resolver.resolve(ref.copy(pageId = Uuids.random())))
        assertEquals(SourceStatus.WrongKind, resolver.resolve(ref.copy(kind = SourceKind.CANVAS)))
        val before = fs.read(file) { readByteArray() }
        assertTrue(store.enablePageIds(file))
        assertContentEquals(before, fs.read(file) { readByteArray() })
        fs.write(file) { writeUtf8("damaged") }
        assertEquals(SourceStatus.Unavailable, resolver.resolve(ref))
        assertNull(index.pathFor(id.documentId))
        assertFalse(store.enablePageIds(file))
        assertEquals("damaged", fs.read(file) { readUtf8() })
    }
}
