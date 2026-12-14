package com.xnotes.storage.lite

import com.xnotes.core.FakeImageCodec
import com.xnotes.core.FakeTextMeasurer
import com.xnotes.core.model.PageCargo
import com.xnotes.edit.PageOps
import com.xnotes.kio.KFiles
import com.xnotes.kio.Uuids
import com.xnotes.storage.library.Library
import com.xnotes.storage.library.LibraryResult
import okio.*
import kotlin.test.*

class WorkspaceTransferTest {
    private val fs = KFiles.system
    private val root = KFiles.tempDirectory() / Uuids.random()
    private val docs = (root / "docs").also(fs::createDirectories)
    private val other = (root / "other").also(fs::createDirectories)
    private val privateDir = root / "Private"
    private val text = FakeTextMeasurer()
    private fun store(dir: Path = docs, files: FileSystem = fs) =
        LiteStore(files, dir, privateDir, FakeImageCodec(), text, legacyDocuments = docs)

    private fun create(store: LiteStore, dir: Path) =
        assertIs<LiteOpen.Opened>(store.create(dir, "Book", LiteKind.NOTE)).session

    @AfterTest fun cleanup() = fs.deleteRecursively(root)

    @Test fun sameRelativePathsNeverShareOrDiscardEachOthersRecovery() {
        val a = store()
        val b = store(other)
        create(a, docs).use { it.markEdited(); assertTrue(it.writeRecovery()) }
        val first = a.pendingRecoveries().single()
        assertTrue(b.pendingRecoveries().isEmpty())
        assertFalse(Library(fs, other, b).hasPendingRecovery(listOf(other / first.original.name)))
        create(b, other).use { it.markEdited(); assertTrue(it.writeRecovery()) }
        val second = b.pendingRecoveries().single()
        assertEquals(first.original.name, second.original.name)
        assertNotEquals(first.documentId, second.documentId)
        assertIs<LiteOpen.Refused>(b.restore(first))
        assertFails { b.discard(first) }
        assertEquals(listOf(first), store().pendingRecoveries())
        assertEquals(listOf(second), store(other).pendingRecoveries())
        b.discard(second)
        assertIs<LiteOpen.Opened>(a.restore(first)).session.use { assertEquals(first.documentId, it.documentId) }
        // A pre-workspace v2 record belongs only to Documents.
        val stamp = requireNotNull(fileStamp(first.original))
        fs.write(first.record) {
            writeUtf8("XNotesLite\n").writeInt(2)
            for (value in listOf(first.original.name, first.documentId)) writeInt(value.length).writeUtf8(value)
            writeLong(stamp.identity.device).writeLong(stamp.identity.inode)
            writeLong(stamp.size).writeLong(stamp.modifiedNanos)
        }
        assertEquals(listOf(first), store().pendingRecoveries())
        assertTrue(b.pendingRecoveries().isEmpty())
    }

    private inner class External : ForwardingFileSystem(fs), LiteLinks {
        var links = 0
        var moves = 0
        var corrupt: Path? = null
        var allowLocalRename = true
        override fun link(source: Path, target: Path): Boolean {
            links++
            throw IOException("EXDEV")
        }
        override fun atomicMove(source: Path, target: Path) {
            if (allowLocalRename && source.name.endsWith(".tmp")) return super.atomicMove(source, target)
            moves++
            throw IOException("EXDEV")
        }
        override fun source(file: Path): Source {
            if (file == corrupt) return Buffer().writeUtf8("wrong bytes")
            return super.source(file)
        }
    }

    @Test fun noHardLinksOrRenameStillCreatesImportsExtractsMergesAndMoves() {
        val external = External()
        val storage = store(docs, external)
        val library = Library(external, docs, storage)
        val first = create(storage, docs).use { session ->
            assertTrue(session.sourceIsCurrent())
            session.markEdited()
            assertEquals(LiteSave.Saved, session.save())
            val renamed = assertIs<LibraryResult.Success>(library.rename(session, "Next")).path
            assertEquals(renamed, session.path)
            assertTrue(session.sourceIsCurrent())
            session.markEdited()
            assertEquals(LiteSave.Saved, session.save())
            renamed
        }
        val original = fs.read(first) { readByteArray() }
        val second = assertNotNull(storage.importBundle(docs, first))
        val extracted = assertIs<LiteOpen.Opened>(storage.open(first)).session.use {
            val doc = it.note!!
            val page = PageCargo.pack(doc, listOf(0), text).extract(doc, null, text, 12L)
            it.writeExtract(first, "Extracted", page) {}
        }
        val paths = listOf(first, second)
        val merged = storage.NoteSources(paths) {}.use { sources ->
            val docs = sources.read { error("no PDFs") }
            val note = PageOps.merge(docs, text, 12L, {}) { _, _, _ -> error("no PDFs") }
            assertNotNull(library.publishMerge(paths, "Merged", note, {}) { assertTrue(sources.current()) })
        }
        for ((path, count) in listOf(extracted to 1, merged to 2, second to 1)) {
            assertIs<LiteOpen.Opened>(storage.open(path)).session.use { assertEquals(count, it.note!!.pages.size) }
        }
        val folder = (docs / "Folder").also(fs::createDirectory)
        val moved = assertIs<LibraryResult.Success>(library.moveInto(listOf(first), folder).single()).path
        assertContentEquals(original, fs.read(moved) { readByteArray() })
        assertIs<LibraryResult.Success>(library.trash(listOf(folder)).single())
        assertIs<LibraryResult.Success>(library.restore(library.listTrash().single()))
        assertContentEquals(original, fs.read(moved) { readByteArray() })
        assertFalse(fs.exists(first))
        assertTrue(external.links >= 4 && external.moves >= 4)
    }

    @Test fun providerWithoutAnyRenameCanCreateTrashAndRestoreButCannotClobberAnExistingDocument() {
        val external = External().apply { allowLocalRename = false }
        val storage = store(docs, external)
        val library = Library(external, docs, storage)
        val first = create(storage, docs).use { it.path }
        val bytes = fs.read(first) { readByteArray() }
        assertIs<LibraryResult.Success>(library.trash(listOf(first)).single())
        assertIs<LibraryResult.Success>(library.restore(library.listTrash().single()))
        assertContentEquals(bytes, fs.read(first) { readByteArray() })
        assertFails { writeLiteFile(external, first) { it.writeUtf8("replacement") } }
        assertContentEquals(bytes, fs.read(first) { readByteArray() })
    }

    @Test fun failedVerificationKeepsOriginalAndRemovesOnlyTheFailedCopy() {
        val external = External()
        val storage = store(docs, external)
        val library = Library(external, docs, storage)
        val first = create(storage, docs).use { it.path }
        val bytes = fs.read(first) { readByteArray() }
        val target = docs / "Changed.xnote"
        external.corrupt = target
        assertIs<LibraryResult.Failure>(library.rename(first, "Changed"))
        assertFalse(fs.exists(target))
        assertContentEquals(bytes, fs.read(first) { readByteArray() })
        fs.write(target) { writeUtf8("someone else") }
        assertFalse(external.linkOrCopy(first, target))
        assertEquals("someone else", fs.read(target) { readUtf8() })
    }
}
